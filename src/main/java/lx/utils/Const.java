package lx.utils;

import java.util.List;

import com.google.common.collect.Lists;

public interface Const {

    String ZDM_DOMAIN = "faxian.smzdm.com";

    //什么值得买排行榜数据接口地址
    List<String> ZDM_URL = Lists.newArrayList("https://faxian.smzdm.com/json_more?filter=h2s0t0f0c3&page=",
            "https://faxian.smzdm.com/json_more?filter=h3s0t0f0c3&page=");

    //关键词搜索接口: 与 RSSHub /smzdm/keyword 路由同源的 app 接口, 不走搜索页 WAF, 无需 cookie
    String KEYWORD_API = "https://api.smzdm.com/v1/list?type=good_price&order=time&offset=0&limit=20&keyword=";

    //需要单独盯的关键词, 标题命中白名单后仍会经过黑白词与比价过滤; 该来源无平台角标, 不参与标签门槛
    List<String> KEYWORD_SEARCH = Lists.newArrayList("机械键盘", "牛奶");

    //WxPusher极简推送模式的链接
    String WXPUSHER_URL = "https://wxpusher.zjiecode.com/api/send/message/simple-push";

    //接口调用最大重试次数
    Integer MAX_RETRY = 3;

    List<String> USER_AGENTS = Lists.newArrayList(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Safari/605.1.15",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1",
            "Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:126.0) Gecko/20100101 Firefox/126.0"
    );
}
