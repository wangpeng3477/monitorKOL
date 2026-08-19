package org.example.binance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.apache.http.HttpHost;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.example.htx.CopyTradeResult;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多渠道通知发送。
 * <p>
 * 每个平台独立配置，启用几个就并行推几个。单个渠道失败不影响其他渠道，
 * 也不会向上抛异常，避免因为推送问题中断调度任务。
 */
@Component
public class Notifier {

    private final MonitorProperties props;
    private final NotifyProperties notify;
    private final CloseableHttpClient httpClient;

    public Notifier(MonitorProperties props, NotifyProperties notify) {
        this.props = props;
        this.notify = notify;

        RequestConfig.Builder rc = RequestConfig.custom()
                .setConnectTimeout(8_000)
                .setSocketTimeout(10_000);
        // 默认直连：飞书/钉钉能直连，本地 OneBot 更不能走代理
        if (props.hasProxy() && notify.isViaProxy()) {
            rc.setProxy(new HttpHost(props.getProxyHost(), props.getProxyPort()));
            System.out.println("[INFO] 通知走代理 " + props.getProxyHost() + ":" + props.getProxyPort());
        }
        this.httpClient = HttpClients.custom().setDefaultRequestConfig(rc.build()).build();
    }

    /**
     * 推送新增订单，按时间倒序展示（最新的在最前）。
     */
    public void notifyNewOrders(List<LeadOrder> newOrders) {
        StringBuilder sb = new StringBuilder();
        sb.append("【带单监控】新增 ").append(newOrders.size()).append(" 条操作");

        // 按带单员分组，多人监控时一眼能看出是谁动的手
        Map<String, List<LeadOrder>> byPortfolio = groupByPortfolio(newOrders);
        for (Map.Entry<String, List<LeadOrder>> e : byPortfolio.entrySet()) {
            List<LeadOrder> group = e.getValue();
            sb.append("\n\n▍").append(group.get(0).getPortfolioName())
                    .append("（").append(group.size()).append(" 条）");
            for (LeadOrder o : sortDesc(group)) {
                sb.append("\n• ").append(o.summary());
            }
        }
        broadcast(sb.toString());
    }

    /**
     * 按带单员分组，组内与组间都保持「最新的在前」。
     */
    private static Map<String, List<LeadOrder>> groupByPortfolio(List<LeadOrder> orders) {
        Map<String, List<LeadOrder>> map = new LinkedHashMap<String, List<LeadOrder>>();
        for (LeadOrder o : sortDesc(orders)) {
            String key = o.getPortfolioId() == null ? "未知" : o.getPortfolioId();
            List<LeadOrder> bucket = map.get(key);
            if (bucket == null) {
                bucket = new ArrayList<LeadOrder>();
                map.put(key, bucket);
            }
            bucket.add(o);
        }
        return map;
    }

    /**
     * 启动自检：输出最新一条操作，用于确认服务与接口拉取正常。
     * <p>
     * 只写日志，不推送到群。重启是运维动作，频繁重启会把群刷成噪音，
     * 而且自检消息本身不代表有新操作发生，混在通知里容易误读。
     *
     * @param latest      最新一条记录，可能为 null（窗口内无记录）
     * @param windowTotal 本次拉取窗口内的记录总数
     * @param traders     带单员展示名，顺序与配置一致
     */
    public void notifyStartup(LeadOrder latest, int windowTotal, List<String> traders) {
        StringBuilder sb = new StringBuilder();
        sb.append("【带单监控】服务已启动，接口拉取正常\n");
        sb.append("带单员: ").append(String.join("、", traders)).append("\n");
        sb.append("轮询间隔: ").append(props.getIntervalMs() / 1000).append(" 秒");
        sb.append("　回溯窗口: ").append(props.getLookbackHours()).append(" 小时\n");
        if (latest == null) {
            sb.append("\n窗口内暂无操作记录");
        } else {
            sb.append("\n最新一条操作（窗口内共 ").append(windowTotal).append(" 条）：");
            sb.append("\n• ").append(latest.getPortfolioName())
                    .append("  ").append(latest.summary());
        }
        System.out.println(sb.toString());
    }

    /**
     * 按时间倒序排列，不改动传入的集合。
     */
    private static List<LeadOrder> sortDesc(List<LeadOrder> orders) {
        List<LeadOrder> copy = new ArrayList<LeadOrder>(orders);
        Collections.sort(copy, new Comparator<LeadOrder>() {
            @Override
            public int compare(LeadOrder a, LeadOrder b) {
                return Long.compare(b.getTime(), a.getTime());
            }
        });
        return copy;
    }

    /**
     * 推送 HTX 跟单结果。
     * <p>
     * 全部是"跳过"时不推送，只留在日志里：HTX 缺少对应合约、信号过期这类情况很常见，
     * 每条都推会把群刷成噪音。只要有一条真下单、演练或失败就推送。
     *
     * @param live 是否实盘模式，用于在标题上区分，避免把演练当成真成交
     */
    public void notifyCopyResults(List<CopyTradeResult> results, boolean live) {
        boolean noteworthy = false;
        for (CopyTradeResult r : results) {
            if (r.isNoteworthy()) {
                noteworthy = true;
                break;
            }
        }
        if (!noteworthy) {
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【带单监控 · HTX 跟单").append(live ? "" : "演练").append("】")
                .append(results.size()).append(" 条信号");
        for (CopyTradeResult r : results) {
            sb.append("\n").append(r.summary());
        }
        broadcast(sb.toString());
    }

    /**
     * 推送异常告警，例如凭证失效、网络不可达。
     */
    public void notifyAlert(String title, String detail) {
        broadcast("【带单监控 · 异常】" + title + "\n" + detail);
    }

    /**
     * 逐个渠道发送，互相隔离。
     */
    private void broadcast(String text) {
        System.out.println(text);
        if (!notify.hasAnyEnabled()) {
            return;
        }
        if (notify.getLark().isActive()) {
            sendOne("lark", notify.getLark().getUrl(), larkPayload(text), null);
        }
        if (notify.getDingtalk().isActive()) {
            sendDingtalk(text);
        }
        if (notify.getQq().isActive()) {
            NotifyProperties.Qq qq = notify.getQq();
            String auth = qq.hasToken() ? "Bearer " + qq.getToken() : null;
            sendOne("qq", qq.getUrl(), qqPayload(text, qq.getGroupId()), auth);
        }
        if (notify.getRaw().isActive()) {
            sendOne("raw", notify.getRaw().getUrl(), rawPayload(text), null);
        }
    }

    /**
     * 钉钉单独处理：加签模式要在 URL 上追加 timestamp 与 sign。
     */
    private void sendDingtalk(String text) {
        NotifyProperties.Dingtalk d = notify.getDingtalk();
        String url = d.getUrl();
        if (d.hasSecret()) {
            try {
                url = appendDingtalkSign(url, d.getSecret());
            } catch (Exception e) {
                System.out.println("[WARN] 钉钉加签计算失败，跳过本次推送：" + e.getMessage());
                return;
            }
        }
        sendOne("dingtalk", url, dingtalkPayload(text), null);
    }

    /**
     * 实际发送。任何异常都只记日志，不向上传播。
     */
    private void sendOne(String channel, String url, String payload, String authHeader) {
        try {
            HttpPost post = new HttpPost(url);
            StringEntity entity = new StringEntity(payload, StandardCharsets.UTF_8);
            entity.setContentType("application/json");
            post.setEntity(entity);
            post.setHeader("content-type", "application/json");
            if (authHeader != null) {
                post.setHeader("Authorization", authHeader);
            }

            CloseableHttpResponse response = httpClient.execute(post);
            try {
                int status = response.getStatusLine().getStatusCode();
                String body = response.getEntity() == null ? ""
                        : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                if (status < 200 || status >= 300) {
                    System.out.println("[WARN] [" + channel + "] HTTP " + status + "：" + brief(body));
                } else if (isBusinessFailure(body)) {
                    // HTTP 200 不代表成功，各平台都在响应体里带业务码
                    System.out.println("[WARN] [" + channel + "] 推送未成功：" + brief(body));
                }
            } finally {
                response.close();
            }
        } catch (Exception e) {
            System.out.println("[WARN] [" + channel + "] 推送异常（不影响监控）："
                    + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    // ---------- 各平台报文格式 ----------

    /** 飞书 / Lark：{"msg_type":"text","content":{"text":"..."}} */
    private static String larkPayload(String text) {
        Map<String, Object> content = new HashMap<String, Object>();
        content.put("text", text);
        Map<String, Object> body = new HashMap<String, Object>();
        body.put("msg_type", "text");
        body.put("content", content);
        return JSON.toJSONString(body);
    }

    /** 钉钉：注意是 msgtype（无下划线），内容嵌在 text.content 下 */
    private static String dingtalkPayload(String text) {
        Map<String, Object> content = new HashMap<String, Object>();
        content.put("content", text);
        Map<String, Object> body = new HashMap<String, Object>();
        body.put("msgtype", "text");
        body.put("text", content);
        return JSON.toJSONString(body);
    }

    /** OneBot 11：group_id 必须是数字类型，部分实现对字符串群号会拒收 */
    private static String qqPayload(String text, String groupId) {
        Map<String, Object> body = new HashMap<String, Object>();
        body.put("group_id", Long.parseLong(groupId));
        body.put("message", text);
        return JSON.toJSONString(body);
    }

    /** 通用格式 */
    private static String rawPayload(String text) {
        JSONObject body = new JSONObject();
        body.put("text", text);
        return body.toJSONString();
    }

    /**
     * 钉钉加签：sign = urlencode(base64(HmacSHA256(timestamp + "\n" + secret, secret)))
     */
    private static String appendDingtalkSign(String url, String secret) throws Exception {
        long timestamp = System.currentTimeMillis();
        String stringToSign = timestamp + "\n" + secret;

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] raw = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        String sign = URLEncoder.encode(Base64.getEncoder().encodeToString(raw), "UTF-8");

        return url + (url.contains("?") ? "&" : "?") + "timestamp=" + timestamp + "&sign=" + sign;
    }

    /**
     * 各平台成功都是 0，字段名不同：
     * OneBot retcode / 钉钉 errcode / 飞书 code。
     */
    private static boolean isBusinessFailure(String body) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        try {
            JSONObject o = JSON.parseObject(body);
            if (o == null) {
                return false;
            }
            for (String key : new String[]{"retcode", "errcode", "code"}) {
                Integer v = o.getInteger(key);
                if (v != null) {
                    return v != 0;
                }
            }
        } catch (Exception ignore) {
            // 非 JSON 响应不做判断
        }
        return false;
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 200 ? t.substring(0, 200) + "..." : t;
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
