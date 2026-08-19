package org.example.binance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 调用币安带单订单历史接口。
 * <p>
 * 这是站内未公开接口，没有 SLA，路径与字段可能随时变动，仅适合小流量只读监控。
 * HttpClient 作为单例复用连接池，由 Spring 管理销毁。
 */
@Component
public class LeadOrderClient {

    /** 凭证失效（Cookie 过期、被踢下线），需要人工重新登录后更新环境变量。 */
    public static class AuthExpiredException extends Exception {
        public AuthExpiredException(String message) {
            super(message);
        }
    }

    /** 被 WAF / 风控拦截，通常是轮询过快或 aws-waf-token 过期。 */
    public static class BlockedException extends Exception {
        public BlockedException(String message) {
            super(message);
        }
    }

    /** 网络不可达（DNS 污染、无代理、代理没起来），需要检查网络而不是重试。 */
    public static class UnreachableException extends Exception {
        public UnreachableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final MonitorProperties props;
    private final CloseableHttpClient httpClient;
    /** portfolioId → 昵称，昵称基本不变，进程内查一次即可 */
    private final Map<String, String> nicknames = new ConcurrentHashMap<String, String>();

    public LeadOrderClient(MonitorProperties props) {
        this.props = props;

        RequestConfig.Builder rc = RequestConfig.custom()
                .setConnectTimeout(10_000)
                .setSocketTimeout(15_000)
                .setConnectionRequestTimeout(10_000);

        HttpClientBuilder builder = HttpClients.custom();

        if (props.hasProxy()) {
            HttpHost proxy = new HttpHost(props.getProxyHost(), props.getProxyPort());
            rc.setProxy(proxy);
            // 走 HTTP CONNECT 隧道，域名交给代理端解析，可绕过本地 DNS 污染
            builder.setProxy(proxy);
            if (props.hasProxyAuth()) {
                CredentialsProvider cp = new BasicCredentialsProvider();
                cp.setCredentials(new AuthScope(props.getProxyHost(), props.getProxyPort()),
                        new UsernamePasswordCredentials(props.getProxyUsername(), props.getProxyPassword()));
                builder.setDefaultCredentialsProvider(cp);
            }
            System.out.println("[INFO] 已启用代理 " + props.getProxyHost() + ":" + props.getProxyPort());
        } else {
            System.out.println("[WARN] 未配置代理，直连 www.binance.com。"
                    + "国内网络该域名 DNS 被污染，很可能连不上，建议设置 bn.proxy-host");
        }

        this.httpClient = builder.setDefaultRequestConfig(rc.build()).build();
    }

    /**
     * 取带单员昵称。
     * <p>
     * 优先用配置里手工指定的名字，其次调接口取 nickname，取不到就退回 ID。
     * 昵称基本不变，缓存在内存里，进程生命周期内只查一次。
     * <p>
     * 注意该接口是 GET + query 参数，用 POST 传 body 会被判「参数非法」。
     */
    public String nicknameOf(String portfolioId) {
        String manual = props.labelOf(portfolioId);
        if (manual != null) {
            return manual;
        }
        String cached = nicknames.get(portfolioId);
        if (cached != null) {
            return cached;
        }

        String name = portfolioId;
        try {
            HttpGet get = new HttpGet(props.portfolioDetailUrl(portfolioId));
            get.setHeader("accept", "*/*");
            get.setHeader("clienttype", "web");
            get.setHeader("lang", "zh-CN");
            CloseableHttpResponse response = httpClient.execute(get);
            try {
                String text = response.getEntity() == null ? ""
                        : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                JSONObject data = JSON.parseObject(text).getJSONObject("data");
                String nickname = data == null ? null : data.getString("nickname");
                if (nickname != null && !nickname.trim().isEmpty()) {
                    name = nickname.trim();
                }
            } finally {
                response.close();
            }
        } catch (Exception e) {
            // 昵称只影响展示，取不到就用 ID，不该让监控失败
            System.out.println("[WARN] 获取带单员 " + portfolioId + " 昵称失败，先用 ID 代替："
                    + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        nicknames.put(portfolioId, name);
        return name;
    }

    /**
     * 拉取某个带单员回溯窗口内的订单，按时间升序返回。
     *
     * @param portfolioId 带单员 ID，同时用于请求体与 referer 头
     */
    public List<LeadOrder> fetchRecent(String portfolioId)
            throws IOException, AuthExpiredException, BlockedException, UnreachableException {
        long now = System.currentTimeMillis();
        long start = now - props.getLookbackHours() * 3600_000L;

        Map<String, Object> body = new HashMap<String, Object>();
        body.put("portfolioId", portfolioId);
        body.put("startTime", start);
        body.put("endTime", now);
        body.put("pageSize", props.getPageSize());

        String responseBody;
        try {
            responseBody = post(props.orderHistoryUrl(), JSON.toJSONString(body), portfolioId);
        } catch (IOException e) {
            // 连通性故障重试无意义，转成带排查建议的异常；其余 IO 异常原样抛出
            if (isConnectivityFailure(e)) {
                throw new UnreachableException(buildUnreachableHint(e), e);
            }
            throw e;
        }

        if (props.isDumpRaw()) {
            System.out.println("[RAW] " + portfolioId + " " + responseBody);
        }

        return parse(responseBody, portfolioId, nicknameOf(portfolioId));
    }

    private String post(String url, String json, String portfolioId)
            throws IOException, AuthExpiredException, BlockedException {
        HttpPost post = new HttpPost(url);
        StringEntity entity = new StringEntity(json, StandardCharsets.UTF_8);
        entity.setContentType("application/json");
        post.setEntity(entity);

        // 这些头是币安前端必带的，缺失会被判为非法请求
        post.setHeader("accept", "*/*");
        post.setHeader("content-type", "application/json");
        post.setHeader("clienttype", "web");
        post.setHeader("lang", "zh-CN");
        post.setHeader("origin", "https://www.binance.com");
        post.setHeader("referer",
                "https://www.binance.com/zh-CN/copy-trading/lead-details/" + portfolioId);
        post.setHeader("user-agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/150.0.0.0 Safari/537.36");
        // 仅在配置了才带，空值 header 反而可能被判为异常请求
        if (props.getCsrfToken() != null && !props.getCsrfToken().trim().isEmpty()) {
            post.setHeader("csrftoken", props.getCsrfToken());
        }
        if (props.getCookie() != null && !props.getCookie().trim().isEmpty()) {
            post.setHeader("cookie", props.getCookie());
        }

        CloseableHttpResponse response = httpClient.execute(post);
        try {
            int status = response.getStatusLine().getStatusCode();
            String text = response.getEntity() == null
                    ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);

            if (status == 401 || status == 403) {
                // 403 既可能是 WAF 也可能是登录态失效，靠响应体特征区分
                if (text.contains("aws-waf") || text.contains("challenge") || text.contains("captcha")) {
                    throw new BlockedException("HTTP " + status
                            + " 被 WAF 拦截，需要在浏览器里过一次人机校验并更新 BN_COOKIE");
                }
                throw new AuthExpiredException("HTTP " + status
                        + " 凭证已失效，请重新登录并更新 BN_COOKIE / BN_CSRF_TOKEN");
            }
            if (status == 429) {
                throw new BlockedException("HTTP 429 请求过于频繁，请调大 bn.interval-ms");
            }
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + " 响应异常：" + brief(text));
            }
            return text;
        } finally {
            response.close();
        }
    }

    /**
     * 解析币安 bapi 标准信封：{"code":"000000","success":true,"data":...}
     * data 可能是 {"total":n,"list":[...]} 也可能直接是数组，两种都兼容。
     */
    private List<LeadOrder> parse(String responseBody, String portfolioId, String nickname)
            throws AuthExpiredException, IOException {
        JSONObject root;
        try {
            root = JSON.parseObject(responseBody);
        } catch (Exception e) {
            throw new IOException("响应不是合法 JSON，可能被风控页面替换：" + brief(responseBody));
        }
        if (root == null) {
            throw new IOException("响应为空");
        }

        String code = root.getString("code");
        Boolean success = root.getBoolean("success");
        if (code != null && !"000000".equals(code)) {
            String msg = root.getString("message");
            // 常见的登录态失效业务码
            if ("100001001".equals(code) || "000002".equals(code)
                    || (msg != null && msg.toLowerCase().contains("login"))) {
                throw new AuthExpiredException("业务码 " + code + " 提示登录态失效：" + msg);
            }
            throw new IOException("接口返回失败 code=" + code + " message=" + msg);
        }
        if (success != null && !success) {
            throw new IOException("接口 success=false：" + brief(responseBody));
        }

        JSONArray list = extractList(root);
        if (list == null) {
            System.out.println("[WARN] 未能从响应中定位订单数组，请把 bn.dump-raw 设为 true 查看原始结构。响应片段："
                    + brief(responseBody));
            return Collections.emptyList();
        }

        List<LeadOrder> orders = new ArrayList<LeadOrder>();
        for (int i = 0; i < list.size(); i++) {
            JSONObject item = list.getJSONObject(i);
            if (item != null) {
                orders.add(LeadOrder.from(item, portfolioId, nickname));
            }
        }
        // 时间升序，保证通知里按发生顺序展示
        Collections.sort(orders, new Comparator<LeadOrder>() {
            @Override
            public int compare(LeadOrder a, LeadOrder b) {
                return Long.compare(a.getTime(), b.getTime());
            }
        });
        return orders;
    }

    private JSONArray extractList(JSONObject root) {
        Object data = root.get("data");
        if (data instanceof JSONArray) {
            return (JSONArray) data;
        }
        if (data instanceof JSONObject) {
            JSONObject d = (JSONObject) data;
            for (String key : new String[]{"list", "records", "rows", "orders", "data", "content"}) {
                Object v = d.get(key);
                if (v instanceof JSONArray) {
                    return (JSONArray) v;
                }
            }
        }
        // 少数接口把数组直接挂在顶层
        for (String key : new String[]{"list", "records", "rows"}) {
            Object v = root.get(key);
            if (v instanceof JSONArray) {
                return (JSONArray) v;
            }
        }
        return null;
    }

    /**
     * 判断是否属于「根本没连上」这一类故障。
     * <p>
     * 注意 NoRouteToHostException 与 ConnectException 是 SocketException 的兄弟类，
     * HttpClient 只会把 ConnectException 包装成 HttpHostConnectException，
     * 所以两种形态都可能出现，这里统一按 SocketException 兜底。
     */
    private static boolean isConnectivityFailure(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnknownHostException
                    || t instanceof SocketException
                    || t instanceof ConnectTimeoutException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * 针对「连不上」给出可操作的排查建议，区分有没有配代理两种情况。
     */
    private String buildUnreachableHint(Exception cause) {
        StringBuilder sb = new StringBuilder();
        sb.append("无法连接 ").append(props.getBaseUrl()).append("：").append(cause.getMessage());
        if (props.hasProxy()) {
            sb.append("\n已配代理 ").append(props.getProxyHost()).append(":").append(props.getProxyPort())
                    .append("，请确认：代理软件在运行、端口正确、且该代理能访问币安。")
                    .append("\n自测命令：curl -x http://")
                    .append(props.getProxyHost()).append(":").append(props.getProxyPort())
                    .append(" -s -o /dev/null -w '%{http_code}\\n' https://www.binance.com/bapi/composite/v1/public/promo/campaign/enable");
        } else {
            sb.append("\n当前为直连模式。国内网络 www.binance.com 的 DNS 被污染")
                    .append("（会解析到无关 IP），必须配置代理：")
                    .append("\n在 config/application.yml 里设置 bn.proxy-host 与 bn.proxy-port")
                    .append("，例如 Clash 默认 127.0.0.1:7890");
        }
        return sb.toString();
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    @PreDestroy
    public void close() {
        try {
            httpClient.close();
        } catch (IOException ignore) {
            // 关闭失败无需处理
        }
    }
}
