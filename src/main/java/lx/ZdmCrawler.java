package lx;

import java.net.HttpCookie;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.mail.Authenticator;
import javax.mail.Message;
import javax.mail.PasswordAuthentication;
import javax.mail.Session;
import javax.mail.Transport;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeMessage;

import org.apache.commons.lang3.StringUtils;
import org.openqa.selenium.Cookie;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONException;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.io.IORuntimeException;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.http.ContentType;
import cn.hutool.http.Header;
import cn.hutool.http.HttpException;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.http.HttpUtil;
import lx.mapper.PriceRecordMapper;
import lx.mapper.ZdmMapper;
import lx.model.PriceRecord;
import lx.model.Zdm;
import lx.utils.StreamUtils;
import lx.utils.Utils;

import static lx.utils.Const.*;

public class ZdmCrawler {

    /**
     * 翻页的基础间隔(毫秒), 每翻一页再额外增加 PAGE_INTERVAL_STEP_MS, 用随机化的小间隔代替原来1秒起步的等待
     */
    private static final int PAGE_INTERVAL_MS = intEnv("pageIntervalMs", 500);
    private static final int PAGE_INTERVAL_STEP_MS = intEnv("pageIntervalStepMs", 150);
    /**
     * 重试的基础等待秒数, 第n次重试等待 RETRY_DELAY_SECONDS * 2^(n-1) 秒(10s/20s/40s...), 避免一次抖动就干等好几分钟
     */
    private static final int RETRY_DELAY_SECONDS = intEnv("retryDelaySeconds", 10);
    /**
     * 等待风控cookie(w_tsfp)出现的最长时间(秒)
     */
    private static final int COOKIE_WAIT_SECONDS = intEnv("cookieWaitSeconds", 15);

    private static Collection<HttpCookie> cookies = new ArrayList<>();
    private static Date expiredDate = null;
    private static WebDriver driver = null;

    public static void main(String[] args) {
        //突然发现定环境变量名的时候一下子大写下划线,一下子小写驼峰. 考虑到之前已经有在用的用户了, 暂时不做修改
        Map<String, String> envMap = System.getenv();
        String emailHost = System.getenv("emailHost"), emailAccount = System.getenv("emailAccount"),
                emailPassword = System.getenv("emailPassword"), emailPort = envMap.getOrDefault("emailPort", "465"),
                spt = System.getenv("spt");
        int maxPageSize = Integer.parseInt(envMap.getOrDefault("maxPageSize", "10")),
                minVoted = Integer.parseInt(envMap.getOrDefault("minVoted", "0")),
                minComments = Integer.parseInt(envMap.getOrDefault("minComments", "0")),
                minPushSize = Integer.parseInt(envMap.getOrDefault("MIN_PUSH_SIZE", "0")),
                priceHistoryDays = intEnv("priceHistoryDays", 90);
        boolean detail = "true".equals(envMap.getOrDefault("detail", "false"));

        //获取待推送的优惠信息
        Collection<Zdm> zdms = obtainUnpushedArticles(maxPageSize);

        //根据各项规则执行过滤逻辑
        zdms = processFilter(zdms, minVoted, minComments, detail);
        System.out.println("过滤后剩余数据条数" + zdms.size());

        //标签 + 比价：标签门槛(新低/白菜价等)与历史最低比价叠加, 具体模式由 tagFilterMode 控制
        zdms = applyTagAndPriceFilter(zdms, priceHistoryDays, detail);
        System.out.println("标签/比价过滤后剩余数据条数" + zdms.size());

        //在推送之前先入库数据,pushed字段默认为0(未推送)
        ZdmMapper.saveOrUpdateBatch(zdms);

        //未达到推送的数量阈值,则等待下次运行
        if (zdms.size() < minPushSize)
            return;

        //部分推送方式存在内容长度限制, 这里加了单次推送的条数限制, 超出则分批推送
        Lists.partition(new ArrayList<>(zdms), 100).forEach(part -> {
            //生成推送消息的正文内容(html格式)
            String text = Utils.buildMessage(part);
            //通过邮箱推送
            boolean pushToEmail = pushToEmail(text, emailHost, emailPort, emailAccount, emailPassword);
            //通过WxPusher推送
            boolean pushToWx = pushToWx(text, spt);
            if (!pushToEmail && !pushToWx)
                throw new RuntimeException("未匹配到推送方式,请检查配置");

            //推送完成后,pushed字段置为已推送
            part.forEach(o -> o.setPushed(true));
            ZdmMapper.saveOrUpdateBatch(part);
        });
    }

    /**
     * 标签 + 比价过滤。
     *
     * 标签部分：读 ./tag_words.txt, 命中任意一个词(子串匹配)即视为“带目标角标”(新低/史低/白菜价等)。
     * 比价部分：解析价格后与近 days 天内同款历史最低比较；首次出现只记基线不推，后续跌破历史最低才推。
     * tagFilterMode:
     * - and(默认)：标签命中且达到历史最低才推
     * - only：只要标签命中就推(不再看自建历史最低)
     *
     * 无论是否推送，只要价格能解析，本次观测都会写入价格历史表，保证历史库尽量完整。
     */
    private static List<Zdm> applyTagAndPriceFilter(Collection<Zdm> zdms, int days, boolean detail) {
        HashSet<String> tagWords = Utils.readFileQuietly("./tag_words.txt");
        String tagMode = System.getenv().getOrDefault("tagFilterMode", "and").trim().toLowerCase();
        boolean tagOnly = "only".equals(tagMode);

        //兜底：如果配了词表但抓回来的数据全都没有标签字段, 说明接口未返回角标, 则本次关闭标签过滤, 避免全部被误丢
        if (!tagWords.isEmpty()) {
            long withTag = zdms.stream().filter(z -> z.getTags() != null && !z.getTags().trim().isEmpty()).count();
            if (withTag == 0) {
                System.out.println("警告: 已配置 tag_words.txt, 但本次抓取的数据均未带标签, 跳过标签过滤(降级为仅比价)");
                tagWords.clear();
            }
        }
        System.out.println(tagWords.isEmpty()
                ? "标签过滤: 关闭"
                : "标签过滤: 开启(" + (tagOnly ? "only" : "and") + "), 词表=" + String.join(",", tagWords));

        List<Zdm> keep = new ArrayList<>();
        for (Zdm z : zdms) {
            String tagText = z.getTags() == null ? "" : z.getTags();
            //关键词源接口不带角标, 跳过标签门槛; 发现频道仍按词表判定
            boolean fromKeyword = "keyword".equals(z.getSource());
            boolean tagHit = tagWords.isEmpty() || fromKeyword
                    || StreamUtils.findFirst(tagWords, w -> tagText.contains(w)) != null;

            Double priceValue = Utils.parsePrice(z.getPrice());
            if (priceValue == null) {
                System.out.println("价格无法解析,跳过: " + z.getTitle() + " | price=" + z.getPrice());
                continue;
            }

            String key = Utils.matchKey(z.getArticleMall(), z.getTitle());
            Double historyMin = PriceRecordMapper.minPriceSince(key, days);

            //先查历史再写入本次观测,避免本次价格被计入历史最低
            PriceRecord record = new PriceRecord();
            record.setId(z.getArticleId());
            record.setMatchKey(key);
            record.setPriceValue(priceValue);
            record.setArticleId(z.getArticleId());
            record.setTitle(z.getTitle());
            record.setMall(z.getArticleMall());
            record.setUrl(z.getUrl());
            record.setObservedAt(LocalDateTime.now().toString());
            PriceRecordMapper.save(record);

            //基线不推: 历史为空说明是首次出现, 只把本次价格记入历史库, 不推送; 只有后续跌破历史最低才推
            boolean priceKeep = historyMin != null && priceValue <= historyMin;
            //用标签做门槛时, and模式下如果连标签都没有就不必再打印比价结论
            boolean push = tagWords.isEmpty() ? priceKeep : (tagOnly ? tagHit : (tagHit && priceKeep));

            if (push) {
                String sourceTag = fromKeyword ? "关键词源" : "发现频道";
                String reason = tagOnly
                        ? sourceTag + " 命中标签[" + tagText + "]"
                        : sourceTag + " 达到/跌破历史最低(" + historyMin + "),标签[" + tagText + "]";
                System.out.println("推送: " + reason + " | " + z.getTitle() + " | price=" + z.getPrice());
                keep.add(z);
            } else if (detail) {
                if (historyMin == null) {
                    System.out.println("首次出现(仅记基线,不推): [" + tagText + "] | " + z.getTitle());
                } else if (!tagHit) {
                    System.out.println("无目标标签,不推: [" + tagText + "] | " + z.getTitle());
                } else {
                    System.out.println("有标签但高于历史最低(" + historyMin + "),不推: [" + tagText + "] | " + z.getTitle());
                }
            }
        }
        return keep;
    }

    private static Collection<Zdm> obtainUnpushedArticles(int maxPageSize) {
        //GitHub Actions部署的服务器一般在海外,调整为东八区的时区
        ZoneId zoneId = ZoneId.of("GMT+8");
        TimeZone.setDefault(TimeZone.getTimeZone(zoneId));

        //上次执行后未推送的优惠信息
        List<Zdm> unPush = ZdmMapper.unPush();

        //关键词搜索接口的商品(橄榄油/牛奶等), 与发现频道合并后一起参与过滤
        List<Zdm> keywordItems = obtainKeywordArticles(zoneId);

        //从网页上获取的优惠信息
        Stream<Zdm> crawled = Stream.concat(ZDM_URL.stream().flatMap(url -> {
            List<Zdm> zdmPage = new ArrayList<>();
            int interval = PAGE_INTERVAL_MS;
            for (int i = 1; i <= maxPageSize; i++) {
                List<Zdm> zdmPart = processCrawl(url + i, MAX_RETRY);
                zdmPart.forEach(zdm -> {
                    //评论和点值数量的值后面会跟着'k','w'这种字符,将它们转换一下方便后面过滤和排序
                    zdm.setComments(Utils.strNumberFormat(zdm.getComments()));
                    zdm.setVoted(Utils.strNumberFormat(zdm.getVoted()));
                    //抽取平台角标标签(新低/白菜价等), 供标签过滤与邮件展示使用
                    zdm.setTags(Utils.joinTagNames(zdm.getArticleTags(), zdm.getTeseTags()));

                    //转化为毫秒级时间戳
                    String timestampStr = zdm.getTimesort() + "000";
                    zdm.setArticle_time(Instant.ofEpochMilli(Long.parseLong(timestampStr))
                            .atZone(zoneId)
                            .toLocalDateTime().toString());
                });
                zdmPage.addAll(zdmPart);

                System.out.println("第" + i + "页数据获取成功, 当前页数据条数" + zdmPart.size());
                //翻页的间隔时间(毫秒),页数越多间隔时间越长; 最后一页不再等待
                if (i < maxPageSize) {
                    ThreadUtil.sleep(ThreadLocalRandom.current().nextInt(interval, interval + 300));
                    interval += PAGE_INTERVAL_STEP_MS;
                }
            }
            return zdmPage.stream();
        }), keywordItems.stream());

        return Stream.concat(crawled, unPush.stream())  //两个stream合并,一起参与排序和去重操作
                .sorted(Comparator.comparing(Zdm::getComments, Comparator.comparingInt(Integer::parseInt)).reversed())    //评论数量倒序,用LinkedHashSet保证有序
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 关键词搜索接口取数。与 RSSHub /smzdm/keyword 同源, 走 app 接口, 无 WAF、无需 cookie。
     * 该来源返回的商品不带平台角标, source 标记为 keyword, 过滤时跳过标签门槛, 仍走黑白词与比价。
     */
    private static List<Zdm> obtainKeywordArticles(ZoneId zoneId) {
        List<Zdm> out = new ArrayList<>();
        for (String keyword : KEYWORD_SEARCH) {
            try {
                String url = KEYWORD_API + URLEncoder.encode(keyword, StandardCharsets.UTF_8);
                HttpResponse response = HttpUtil.createGet(url)
                        .header(Header.USER_AGENT, Utils.userAgent())
                        .header(Header.ACCEPT, "application/json")
                        .header(Header.REFERER, "https://search.smzdm.com/")
                        .execute();
                String body = response.body();
                if (body == null || !body.trim().startsWith("{")) {
                    System.out.println("关键词[" + keyword + "]接口返回异常, status=" + response.getStatus() + ", 跳过");
                    continue;
                }
                JSONObject root = JSONObject.parseObject(body);
                JSONObject data = root.getJSONObject("data");
                JSONArray rows = data == null ? null : data.getJSONArray("rows");
                List<Zdm> list = new ArrayList<>();
                if (rows != null) {
                    //逐字段手动映射: 关键词接口里有字符串数组(article_tag_arr), 不能整体反序列化成 Zdm
                    for (int i = 0; i < rows.size(); i++) {
                        JSONObject row = rows.getJSONObject(i);
                        if (row == null || row.getString("article_url") == null || row.getString("article_title") == null) {
                            continue;
                        }
                        Zdm zdm = new Zdm();
                        zdm.setArticleId(row.getString("article_id"));
                        zdm.setTitle(row.getString("article_title"));
                        zdm.setUrl(row.getString("article_url"));
                        zdm.setPicUrl(row.getString("article_pic"));
                        zdm.setPrice(row.getString("article_price"));
                        zdm.setVoted(row.getString("article_love_count"));
                        zdm.setComments(row.getString("article_comment"));
                        zdm.setArticleMall(row.getString("article_mall"));
                        zdm.setTimesort(row.getString("publish_date_lt"));
                        list.add(zdm);
                    }
                }

                list.forEach(zdm -> {
                    zdm.setSource("keyword");
                    zdm.setComments(Utils.strNumberFormat(zdm.getComments()));
                    zdm.setVoted(Utils.strNumberFormat(zdm.getVoted()));
                    zdm.setTags("");

                    String timestamp = zdm.getTimesort();
                    if (timestamp == null || timestamp.trim().isEmpty()) {
                        timestamp = String.valueOf(System.currentTimeMillis() / 1000);
                    }
                    zdm.setArticle_time(Instant.ofEpochMilli(Long.parseLong(timestamp.trim() + "000"))
                            .atZone(zoneId)
                            .toLocalDateTime().toString());
                });
                out.addAll(list);
                System.out.println("关键词[" + keyword + "]获取成功, 条数" + list.size());
                ThreadUtil.sleep(ThreadLocalRandom.current().nextInt(300, 800));
            } catch (Exception e) {
                System.out.println("关键词[" + keyword + "]获取失败, 跳过该关键词: " + e.getMessage());
            }
        }
        return out;
    }

    private static List<Zdm> processCrawl(String url, int retry) {
        /**
         * 什么值得买的cookie在未登录的状态下是由'__ckguid','x-waf-captcha-referer','w_tsfp'三段组成的
         * __ckguid是响应头的set-cookie里取下来的, x-waf-captcha-referer固定为空, w_tsfp是靠访问probe.js动态生成
         * 这里从selenium模拟浏览器行为自动获取cookie
         */
        try {
            HttpRequest request = HttpUtil.createGet(url)
                    .cookie(buildCookies())
                    .header(Header.USER_AGENT, Utils.userAgent())
                    .header(Header.REFERER, url)
                    .header(Header.ACCEPT, "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
                    .header(Header.ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9,en;q=0.8")
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header(Header.CONNECTION, "keep-alive");

            HttpResponse response = request.execute();
            String s = response.body();
            //风控拦截时会返回202+一段验证页HTML, 直接按JSON解析会抛异常, 这里打印状态码方便排查
            if (s == null || !s.trim().startsWith("[")) {
                System.out.println("接口返回内容异常, status=" + response.getStatus()
                        + ", 内容前缀:" + StringUtils.abbreviate(s, 200));
                throw new JSONException("接口返回的不是JSON数组");
            }
            return JSONObject.parseArray(s, Zdm.class);
        } catch (IORuntimeException | HttpException | JSONException | TimeoutException |
                 org.openqa.selenium.TimeoutException e) {
            //尝试重新获取cookie并重试接口, 重试次数耗尽则结束任务
            if (retry > 0) {
                //一般是接口调用太频繁跳验证码, 或者什么值得买的服务器重启宕机 等问题会引发重试
                //间隔按 10s/20s/40s 递增(可通过 retryDelaySeconds 调整), 足够覆盖风控抖动, 又不会像分钟级等待那样拖慢整次运行
                int attempt = MAX_RETRY - retry + 1;
                long delayMs = RETRY_DELAY_SECONDS * 1000L * (1L << (attempt - 1));
                delayMs += ThreadLocalRandom.current().nextLong(0, 1000);
                System.out.println("接口调用失败(" + e.getClass().getSimpleName() + "), " + (delayMs / 1000)
                        + "秒后重试,剩余重试次数:" + retry);
                ThreadUtil.sleep(delayMs);
                clearCookie();
                return processCrawl(url, retry - 1);
            }
            e.printStackTrace();
            throw new RuntimeException("接口调用失败,程序终止");
        }
    }

    private static List<Zdm> processFilter(Collection<Zdm> zdms, int minVoted, int minComments, boolean detail) {
        //黑词过滤
        HashSet<String> blackWords = Utils.readFile("black_words.txt");
        blackWords.removeIf(StringUtils::isBlank);

        //白词过滤内容
        HashSet<String> whiteWords = Utils.readFile("white_words.txt");
        whiteWords.removeIf(StringUtils::isBlank);

        //统一的黑词判定: 标题命中任意一个黑词即排除。两种模式下都生效
        java.util.function.Predicate<Zdm> notBlack = z -> StringUtils.isBlank(
                StreamUtils.findFirst(blackWords, w -> z.getTitle().contains(w)));

        if (whiteWords.isEmpty()) {
            //如果白词文件为空，则使用原来的黑词模式
            if (detail)
                System.out.println("whiteWords is empty, running in blackWords mode. blackWords list:\n" + String.join(",", blackWords));
            zdms = StreamUtils.filter(zdms, notBlack);
        } else {
            //如果白词文件不为空，则启用新的白词模式：仅保留标题命中白词的商品，同时仍然应用黑词排除
            if (detail)
                System.out.println("whiteWords is not empty, running in whiteWords mode. whiteWords list:\n"
                        + String.join(",", whiteWords) + "\nblackWords list:\n" + String.join(",", blackWords));
            zdms = StreamUtils.filter(zdms, z -> !StringUtils.isBlank(
                    StreamUtils.findFirst(whiteWords, w -> z.getTitle().contains(w))) && notBlack.test(z));
        }

        //从数据库中取出已推送的优惠信息id
        Collection<String> pushedIds = ZdmMapper.pushedIds();

        //执行其他过滤规则：不再按点赞数/评论数设门槛，零赞零评也保留；只排除“前xxx名”抢购和已推送过的
        List<Zdm> filtered = StreamUtils.filter(zdms, z ->
                !z.getPrice().contains("前") //不是前xxx名的耍猴抢购
                        && !pushedIds.contains(z.getArticleId()) //不是已经推送过的
        );

        filtered.forEach(o -> o.setPushed(false));
        if (detail) {
            System.out.println("待推送的优惠信息:");
            filtered.forEach(z -> System.out.println(z.getArticleId() + " | " + z.getTitle()));
        }
        return filtered;
    }

    private static boolean pushToEmail(String text, String emailHost, String emailPort, String emailAccount, String emailPassword) {
        if (StringUtils.isBlank(emailHost) || StringUtils.isBlank(emailPort)
                || StringUtils.isBlank(emailAccount) || StringUtils.isBlank(emailPassword)) {
            System.out.println("邮箱推送配置不完整,将尝试其他推送方式");
            return false;
        }

        Properties props = new Properties();
        props.setProperty("mail.smtp.host", emailHost);
        props.setProperty("mail.smtp.port", emailPort);
        props.setProperty("mail.smtp.auth", "true");
        props.setProperty("mail.smtp.ssl.enable", "true");
        try {
            Session session = Session.getDefaultInstance(props, new Authenticator() {
                @Override
                public PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(emailAccount, emailPassword);
                }
            });

            MimeMessage message = new MimeMessage(session);
            message.setFrom(emailAccount);
            message.addRecipient(Message.RecipientType.TO, new InternetAddress(emailAccount));
            message.setSubject("zdm优惠信息汇总" + DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now()));
            message.setContent(text, "text/html;charset=UTF-8");
            Transport.send(message);
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException("邮件发送失败");
        }
    }

    private static boolean pushToWx(String text, String spt) {
        if (StringUtils.isBlank(spt)) {
            System.out.println("WxPusher推送配置不完整,将尝试其他推送方式");
            return false;
        }

        HashMap<String, Object> body = new HashMap<>();
        //推送内容
        body.put("content", text);
        //消息摘要，显示在微信聊天页面或者模版消息卡片上，限制长度20(微信只能显示20)，可以不传，不传默认截取content前面的内容。
        body.put("summary", "zdm优惠信息汇总");
        //内容类型 1表示文字  2表示html 3表示markdown
        body.put("contentType", "2");
        body.put("spt", System.getenv("spt"));
        String response = HttpUtil.createPost(WXPUSHER_URL)
                .contentType(ContentType.JSON.getValue())
                .body(JSONObject.toJSONString(body))
                .execute().body();
        System.out.println("WxPusher response:" + response);
        JSONObject jsonObject = (JSONObject) JSONObject.parse(response);
        //状态码,非1000表示有异常
        String code = jsonObject.getString("code");
        if (!"1000".equals(code))
            throw new RuntimeException("WxPusher推送失败:" + jsonObject.getString("msg"));
        return true;
    }

    private static synchronized Collection<HttpCookie> buildCookies() throws TimeoutException {
        if (driver == null) {
            /**
             * GitActions运行时, 已通过工作流配置好了ChromeDriver的路径
             * 非GitActions运行时, 需要增加这段代码 System.setProperty("webdriver.chrome.driver", "xxxxxxx\\chromedriver.exe");
             */
            ChromeOptions options = new ChromeOptions();
            options.addArguments("--headless");          // 无头模式
            options.addArguments("--disable-gpu");      // 禁用 GPU 加速（Linux 必备）
            options.addArguments("--no-sandbox");       // 禁用沙盒（CI 环境必备）
            options.addArguments("--disable-dev-shm-usage"); // 避免 /dev/shm 不足
            options.addArguments("--disable-blink-features=AutomationControlled");
            options.addArguments("--disable-blink-features");
            options.addArguments("--disable-extensions");
            options.addArguments("--disable-plugins");
            options.addArguments("--disable-images");
            options.addArguments("--user-agent=" + Utils.userAgent());
            // 排除自动化收集
            options.setExperimentalOption("excludeSwitches", new String[]{"enable-automation", "load-extension"});
            options.setExperimentalOption("useAutomationExtension", false);
            options.setPageLoadTimeout(Duration.ofSeconds(20));
            driver = new ChromeDriver(options);
            // 移除webdriver属性
            ((JavascriptExecutor) driver).executeScript(
                    "Object.defineProperty(navigator, 'webdriver', {get: () => undefined})");
        }

        //判断cookie即将过期时进行重新获取
        Date date = Date.from(Instant.now().minusSeconds(30));
        if (expiredDate != null && expiredDate.before(date)) {
            clearCookie();
            return buildCookies();
        }

        if (!CollectionUtil.isEmpty(cookies))
            return cookies;

        Utils.netWorkTest(ZDM_DOMAIN, 443);
        long start = System.currentTimeMillis();
        driver.get(ZDM_URL.get(0) + "1");
        //WebDriver#get方法是异步的, 这里需要等待页面加载完毕
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(10));
        wait.until(ExpectedConditions.jsReturnsValue("return document.readyState === 'complete'"));

        //w_tsfp是页面上的probe.js动态写入的, 可能在readyState变为complete之后才出现.
        //原逻辑在这里直接读cookie, 经常读不到w_tsfp, 接口就会返回202验证页, 然后按分钟级重试, 单次运行白白多花好几分钟
        Cookie wTsfp = waitForCookie("w_tsfp", COOKIE_WAIT_SECONDS);
        if (wTsfp == null) {
            System.out.println("首次加载未拿到w_tsfp, 刷新页面后重试...");
            driver.navigate().refresh();
            wait.until(ExpectedConditions.jsReturnsValue("return document.readyState === 'complete'"));
            wTsfp = waitForCookie("w_tsfp", COOKIE_WAIT_SECONDS);
        }
        System.out.println("cookie获取完成, 耗时" + (System.currentTimeMillis() - start) + "ms, w_tsfp=" + (wTsfp != null));

        cookies = new ArrayList<>();
        cookies.add(new HttpCookie("x-waf-captcha-referer", ""));
        Cookie ckguid = driver.manage().getCookieNamed("__ckguid");
        if (ckguid != null)
            cookies.add(new HttpCookie("__ckguid", ckguid.getValue()));
        if (wTsfp != null) {
            cookies.add(new HttpCookie("w_tsfp", wTsfp.getValue()));
            expiredDate = wTsfp.getExpiry();
        }
        return cookies;
    }

    /**
     * 轮询等待指定cookie出现, 超时返回null
     */
    private static Cookie waitForCookie(String name, int timeoutSeconds) {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        while (true) {
            Cookie cookie = driver.manage().getCookieNamed(name);
            if (cookie != null)
                return cookie;
            if (System.currentTimeMillis() >= deadline)
                return null;
            ThreadUtil.sleep(200);
        }
    }

    private static int intEnv(String name, int defaultValue) {
        try {
            return Integer.parseInt(System.getenv().getOrDefault(name, String.valueOf(defaultValue)).trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static void clearCookie() {
        cookies = null;
        driver.manage().deleteAllCookies();
        expiredDate = null;
    }

}
