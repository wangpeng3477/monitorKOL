package org.example.binance;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;

/**
 * 各通知平台的独立配置，绑定 bn.notify.* 前缀。
 * <p>
 * 每个平台一套自己的地址与凭证，互不影响，可同时启用多个：
 * <pre>
 * bn:
 *   notify:
 *     via-proxy: false
 *     lark:
 *       url: "https://open.larksuite.com/open-apis/bot/v2/hook/xxx"
 *     dingtalk:
 *       url: "https://oapi.dingtalk.com/robot/send?access_token=xxx"
 *       secret: "SECxxx"
 *     qq:
 *       url: "http://127.0.0.1:3000/send_group_msg"
 *       group-id: "123456789"
 * </pre>
 * 判定是否启用：url 非空且 enabled 为 true（enabled 默认 true，填了地址即生效）。
 */
@Component
@ConfigurationProperties(prefix = "bn.notify")
public class NotifyProperties {

    /** 飞书 / Lark 自定义机器人 */
    private Lark lark = new Lark();
    /** 钉钉自定义机器人 */
    private Dingtalk dingtalk = new Dingtalk();
    /** QQ 群，走 OneBot 11 协议 */
    private Qq qq = new Qq();
    /** 通用 {"text":"..."} 格式，用于自建接收端 */
    private Raw raw = new Raw();

    /**
     * 通知是否走代理。飞书/钉钉一般能直连，本地 OneBot 必须直连，默认关闭。
     */
    private boolean viaProxy = false;

    @PostConstruct
    public void validate() {
        List<String> active = enabledNames();
        if (active.isEmpty()) {
            System.out.println("[INFO] 未启用任何通知渠道，新增记录只会打印到日志");
            return;
        }
        System.out.println("[INFO] 已启用通知渠道：" + String.join("、", active));

        if (qq.isActive()) {
            if (qq.getGroupId() == null || qq.getGroupId().trim().isEmpty()) {
                throw new IllegalStateException("启用了 bn.notify.qq 就必须设置 bn.notify.qq.group-id");
            }
            if (!qq.getGroupId().trim().matches("\\d+")) {
                throw new IllegalStateException("bn.notify.qq.group-id 应为纯数字群号，当前值："
                        + qq.getGroupId());
            }
            if (!qq.getUrl().contains("send_group_msg")) {
                System.out.println("[WARN] bn.notify.qq.url 通常应指向 OneBot 的 /send_group_msg，当前为："
                        + qq.getUrl());
            }
        }

        if (dingtalk.isActive()) {
            if (!dingtalk.getUrl().contains("dingtalk.com")) {
                System.out.println("[WARN] bn.notify.dingtalk.url 不像钉钉地址：" + dingtalk.getUrl());
            }
            if (dingtalk.hasSecret() && !dingtalk.getSecret().trim().startsWith("SEC")) {
                System.out.println("[WARN] bn.notify.dingtalk.secret 通常以 SEC 开头，请确认是否复制正确");
            }
            if (!dingtalk.hasSecret()) {
                System.out.println("[INFO] 钉钉未配 secret，机器人安全设置需用"
                        + "「自定义关键词」（建议设为：带单监控）或「IP 白名单」");
            }
        }

        if (lark.isActive() && !lark.getUrl().contains("/bot/v2/hook/")) {
            System.out.println("[WARN] bn.notify.lark.url 不像飞书机器人地址：" + lark.getUrl());
        }
    }

    /** 当前启用的渠道名，用于日志展示 */
    public List<String> enabledNames() {
        List<String> names = new ArrayList<String>();
        if (lark.isActive()) {
            names.add("lark");
        }
        if (dingtalk.isActive()) {
            names.add("dingtalk");
        }
        if (qq.isActive()) {
            names.add("qq");
        }
        if (raw.isActive()) {
            names.add("raw");
        }
        return names;
    }

    public boolean hasAnyEnabled() {
        return !enabledNames().isEmpty();
    }

    /** 渠道公共部分 */
    public abstract static class Base {
        /** 是否启用，默认 true，填了 url 即生效 */
        private boolean enabled = true;
        /** 推送地址，留空表示不启用该渠道 */
        private String url = "";

        public boolean isActive() {
            return enabled && url != null && !url.trim().isEmpty();
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getUrl() {
            return url == null ? "" : url.trim();
        }

        public void setUrl(String url) {
            this.url = url;
        }
    }

    public static class Lark extends Base {
    }

    public static class Raw extends Base {
    }

    public static class Dingtalk extends Base {
        /** 加签密钥，安全设置选「加签」时填 */
        private String secret = "";

        public boolean hasSecret() {
            return secret != null && !secret.trim().isEmpty();
        }

        public String getSecret() {
            return secret == null ? "" : secret.trim();
        }

        public void setSecret(String secret) {
            this.secret = secret;
        }
    }

    public static class Qq extends Base {
        /** QQ 群号 */
        private String groupId = "";
        /** OneBot access_token，未开鉴权则留空 */
        private String token = "";

        public boolean hasToken() {
            return token != null && !token.trim().isEmpty();
        }

        public String getGroupId() {
            return groupId == null ? "" : groupId.trim();
        }

        public void setGroupId(String groupId) {
            this.groupId = groupId;
        }

        public String getToken() {
            return token == null ? "" : token.trim();
        }

        public void setToken(String token) {
            this.token = token;
        }
    }

    public Lark getLark() {
        return lark;
    }

    public void setLark(Lark lark) {
        this.lark = lark;
    }

    public Dingtalk getDingtalk() {
        return dingtalk;
    }

    public void setDingtalk(Dingtalk dingtalk) {
        this.dingtalk = dingtalk;
    }

    public Qq getQq() {
        return qq;
    }

    public void setQq(Qq qq) {
        this.qq = qq;
    }

    public Raw getRaw() {
        return raw;
    }

    public void setRaw(Raw raw) {
        this.raw = raw;
    }

    public boolean isViaProxy() {
        return viaProxy;
    }

    public void setViaProxy(boolean viaProxy) {
        this.viaProxy = viaProxy;
    }
}
