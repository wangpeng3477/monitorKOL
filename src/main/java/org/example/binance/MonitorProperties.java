package org.example.binance;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 监控配置，绑定 application.yml 里的 bn.* 前缀。
 * <p>
 * 敏感项（cookie、csrfToken）在 yml 里用 ${BN_COOKIE} 形式引用环境变量，
 * 不写死在配置文件或代码里。Cookie 是账号会话凭证，泄露等同于账号被接管。
 */
@Component
@ConfigurationProperties(prefix = "bn")
public class MonitorProperties {

    private static final String ORDER_HISTORY_PATH =
            "/bapi/futures/v1/friendly/future/copy-trade/lead-portfolio/order-history";
    /** 带单员详情，用来取昵称。注意是 GET + query，POST 会被判参数非法 */
    private static final String PORTFOLIO_DETAIL_PATH =
            "/bapi/futures/v1/friendly/future/copy-trade/lead-portfolio/detail";

    /** 单个带单员 portfolioId。与 portfolioIds 二者取并集，只监控一个时用这个更省事 */
    private String portfolioId;
    /** 多个带单员 portfolioId */
    private List<String> portfolioIds = new ArrayList<String>();
    /** 带单员名字覆盖项，key 为 portfolioId。留空则用接口返回的昵称 */
    private Map<String, String> portfolioLabels = new LinkedHashMap<String, String>();
    /** 浏览器 Cookie 整串 */
    private String cookie;
    /** 请求头 csrftoken */
    private String csrfToken;
    /** 接口域名，可指向代理 */
    private String baseUrl = "https://www.binance.com";
    /** 每次拉取的回溯窗口（小时） */
    private int lookbackHours = 24;
    /** 单页条数 */
    private int pageSize = 50;
    /** 去重状态文件 */
    private String stateFile = "./binance-lead-monitor-state.json";
    /** 拉取统计快照文件，每轮覆盖写，运行中随时可查 */
    private String statsFile = "./binance-lead-monitor-stats.json";
    /** 统计汇总日志的间隔（毫秒），默认 1 小时 */
    private long statsIntervalMs = 3600_000L;
    /** 窗口内失败率超过该比例就推群告警，默认 0.5 */
    private double statsAlertRate = 0.5;
    /** 是否打印接口原始响应，用于首次核对字段名 */
    private boolean dumpRaw = false;
    /**
     * 每次启动是否输出一条自检日志（带最新一条操作），用于确认服务与接口正常。
     * <p>
     * 只打日志、不推群：重启是运维动作，推到群里既是噪音也容易被误读成有新操作。
     * <p>
     * 自检不影响去重：不会把这条记录标记成"已推送新增"，
     * 后续如果它确实是新增，仍会正常触发通知。
     */
    private boolean notifyOnStartup = true;
    /** 轮询间隔毫秒，供 @Scheduled 的 fixedDelayString 使用 */
    private long intervalMs = 300_000L;

    /**
     * HTTP 代理地址，留空表示直连。
     * <p>
     * 国内网络 www.binance.com 的 DNS 被污染，必须配代理。走 HTTP CONNECT 隧道时
     * 域名由代理端解析，可以同时绕过污染。Clash 默认 HTTP 端口 7890。
     */
    private String proxyHost = "";
    private int proxyPort = 7890;
    /** 代理认证用户名，通常本地代理不需要 */
    private String proxyUsername = "";
    private String proxyPassword = "";

    /**
     * 启动时校验必填项，缺失直接让容器启动失败，避免带着空配置空跑。
     */
    @PostConstruct
    public void validate() {
        List<String> ids = portfolioIds();
        if (ids.isEmpty()) {
            throw new IllegalStateException("至少要配一个带单员，"
                    + "填 bn.portfolio-id（单个）或 bn.portfolio-ids（多个）");
        }
        for (String id : ids) {
            if (!id.matches("\\d+")) {
                throw new IllegalStateException("portfolioId 应为纯数字，当前值：" + id);
            }
        }
        System.out.println("[INFO] 监控 " + ids.size() + " 个带单员：" + ids);

        // 实测该带单接口对公开带单员不校验登录态，cookie/csrf-token 可留空。
        // 万一币安后续加上鉴权，再补这两项即可。
        if (cookie == null || cookie.trim().isEmpty()) {
            System.out.println("[INFO] 未配置 bn.cookie，以匿名方式请求（公开带单数据通常无需登录态）");
        }

        if (intervalMs < 60_000L) {
            System.out.println("[WARN] bn.interval-ms=" + intervalMs
                    + " 低于 60000，容易触发币安 WAF 风控，建议调大");
        }

        validateProxyHost();
    }

    /**
     * 挡掉把配置项名字当成值填进来的情况（例如误填 "bn.proxy-host"），
     * 否则要等到第一次轮询才会以 UnknownHostException 的形式暴露。
     */
    private void validateProxyHost() {
        if (!hasProxy()) {
            return;
        }
        String h = proxyHost.trim();
        if (h.startsWith("bn.") || h.contains("proxy-host") || h.startsWith("${")) {
            throw new IllegalStateException("bn.proxy-host 的值填成了配置项名 \"" + h
                    + "\"，这里要填代理的主机地址，例如 127.0.0.1");
        }
        if (h.contains("://")) {
            throw new IllegalStateException("bn.proxy-host 只填主机名或 IP，不要带协议前缀，当前值：" + h);
        }
        if (h.contains(":")) {
            throw new IllegalStateException("bn.proxy-host 不要带端口，端口请用 bn.proxy-port，当前值：" + h);
        }
        if (proxyPort <= 0 || proxyPort > 65535) {
            throw new IllegalStateException("bn.proxy-port 不是合法端口：" + proxyPort);
        }
    }

    private static void requireText(String name, String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalStateException("缺少必填配置 " + name + "，请先设置环境变量后再启动");
        }
    }

    public String orderHistoryUrl() {
        return baseUrl + ORDER_HISTORY_PATH;
    }

    public String portfolioDetailUrl(String portfolioId) {
        return baseUrl + PORTFOLIO_DETAIL_PATH + "?portfolioId=" + portfolioId;
    }

    /**
     * 手工指定的带单员名字，优先级高于接口取回的昵称。
     * 接口不可用或想用自己的叫法时填这里。
     */
    public String labelOf(String portfolioId) {
        String v = portfolioLabels.get(portfolioId);
        return v == null || v.trim().isEmpty() ? null : v.trim();
    }

    /**
     * 待监控的全部 portfolioId，portfolio-id 与 portfolio-ids 的并集，去重且保持配置顺序。
     */
    public List<String> portfolioIds() {
        LinkedHashSet<String> merged = new LinkedHashSet<String>();
        if (portfolioId != null && !portfolioId.trim().isEmpty()) {
            merged.add(portfolioId.trim());
        }
        for (String id : portfolioIds) {
            if (id != null && !id.trim().isEmpty()) {
                merged.add(id.trim());
            }
        }
        return new ArrayList<String>(merged);
    }

    /** 是否启用代理 */
    public boolean hasProxy() {
        return proxyHost != null && !proxyHost.trim().isEmpty();
    }

    /** 代理是否需要认证 */
    public boolean hasProxyAuth() {
        return proxyUsername != null && !proxyUsername.trim().isEmpty();
    }

    /** 脱敏摘要，可安全打印 */
    public String summary() {
        return "portfolioIds=" + portfolioIds()
                + ", intervalMs=" + intervalMs
                + ", lookbackHours=" + lookbackHours
                + ", pageSize=" + pageSize
                + ", stateFile=" + stateFile
                + ", proxy=" + (hasProxy() ? proxyHost + ":" + proxyPort : "直连")
                + ", cookieLen=" + (cookie == null ? 0 : cookie.length())
                + ", csrfToken=***";
    }

    public String getPortfolioId() {
        return portfolioId;
    }

    public void setPortfolioId(String portfolioId) {
        this.portfolioId = portfolioId;
    }

    public List<String> getPortfolioIds() {
        return portfolioIds;
    }

    public void setPortfolioIds(List<String> portfolioIds) {
        this.portfolioIds = portfolioIds == null ? new ArrayList<String>() : portfolioIds;
    }

    public Map<String, String> getPortfolioLabels() {
        return portfolioLabels;
    }

    public void setPortfolioLabels(Map<String, String> portfolioLabels) {
        this.portfolioLabels = portfolioLabels == null
                ? new LinkedHashMap<String, String>() : portfolioLabels;
    }

    public String getCookie() {
        return cookie;
    }

    public void setCookie(String cookie) {
        this.cookie = cookie;
    }

    public String getCsrfToken() {
        return csrfToken;
    }

    public void setCsrfToken(String csrfToken) {
        this.csrfToken = csrfToken;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public int getLookbackHours() {
        return lookbackHours;
    }

    public void setLookbackHours(int lookbackHours) {
        this.lookbackHours = lookbackHours;
    }

    public int getPageSize() {
        return pageSize;
    }

    public void setPageSize(int pageSize) {
        this.pageSize = pageSize;
    }

    public String getStateFile() {
        return stateFile;
    }

    public void setStateFile(String stateFile) {
        this.stateFile = stateFile;
    }

    public String getStatsFile() {
        return statsFile;
    }

    public void setStatsFile(String statsFile) {
        this.statsFile = statsFile;
    }

    public long getStatsIntervalMs() {
        return statsIntervalMs;
    }

    public void setStatsIntervalMs(long statsIntervalMs) {
        this.statsIntervalMs = statsIntervalMs;
    }

    public double getStatsAlertRate() {
        return statsAlertRate;
    }

    public void setStatsAlertRate(double statsAlertRate) {
        this.statsAlertRate = statsAlertRate;
    }

    public boolean isDumpRaw() {
        return dumpRaw;
    }

    public void setDumpRaw(boolean dumpRaw) {
        this.dumpRaw = dumpRaw;
    }

    public boolean isNotifyOnStartup() {
        return notifyOnStartup;
    }

    public void setNotifyOnStartup(boolean notifyOnStartup) {
        this.notifyOnStartup = notifyOnStartup;
    }

    public long getIntervalMs() {
        return intervalMs;
    }

    public void setIntervalMs(long intervalMs) {
        this.intervalMs = intervalMs;
    }

    public String getProxyHost() {
        return proxyHost;
    }

    public void setProxyHost(String proxyHost) {
        this.proxyHost = proxyHost;
    }

    public int getProxyPort() {
        return proxyPort;
    }

    public void setProxyPort(int proxyPort) {
        this.proxyPort = proxyPort;
    }

    public String getProxyUsername() {
        return proxyUsername;
    }

    public void setProxyUsername(String proxyUsername) {
        this.proxyUsername = proxyUsername;
    }

    public String getProxyPassword() {
        return proxyPassword;
    }

    public void setProxyPassword(String proxyPassword) {
        this.proxyPassword = proxyPassword;
    }

}
