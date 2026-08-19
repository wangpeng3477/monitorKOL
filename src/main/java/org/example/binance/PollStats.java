package org.example.binance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 拉取成功率统计，用来回答「运行中错误有多频繁」。
 * <p>
 * 三个出口，覆盖不同的查看时机：
 * <ul>
 *   <li>状态文件：每轮覆盖写一次，随时 cat 就能看到当前累计与最近错误</li>
 *   <li>定期汇总日志：每 {@code bn.stats-interval-ms} 打一次，翻日志能看趋势</li>
 *   <li>阈值告警：窗口内失败率过高时主动推群，不用盯着看</li>
 * </ul>
 * 单线程调度调用，不额外加锁。
 */
@Component
public class PollStats {

    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    /** 单个带单员的计数 */
    private static class Counter {
        private long attempts;
        private long failures;
        private int consecutiveFailures;
        private int maxConsecutiveFailures;
        private long lastFailureAt;
        private String lastError;
        /** 错误特征 → 次数，用 TreeMap 让输出顺序稳定 */
        private final Map<String, Long> errorCounts = new TreeMap<String, Long>();
        /** 本汇总窗口内的计数 */
        private long windowAttempts;
        private long windowFailures;
    }

    private final MonitorProperties props;
    private final Map<String, Counter> counters = new LinkedHashMap<String, Counter>();
    private final long startedAt = System.currentTimeMillis();
    private long windowStartedAt = System.currentTimeMillis();
    private Path file;

    public PollStats(MonitorProperties props) {
        this.props = props;
        this.file = Paths.get(props.getStatsFile());
    }

    public void recordSuccess(String portfolioId) {
        Counter c = counterOf(portfolioId);
        c.attempts++;
        c.windowAttempts++;
        c.consecutiveFailures = 0;
    }

    public void recordFailure(String portfolioId, Exception e) {
        Counter c = counterOf(portfolioId);
        c.attempts++;
        c.windowAttempts++;
        c.failures++;
        c.windowFailures++;
        c.consecutiveFailures++;
        if (c.consecutiveFailures > c.maxConsecutiveFailures) {
            c.maxConsecutiveFailures = c.consecutiveFailures;
        }
        c.lastFailureAt = System.currentTimeMillis();
        c.lastError = e.getClass().getSimpleName() + ": " + e.getMessage();

        String key = errorKey(e);
        Long n = c.errorCounts.get(key);
        c.errorCounts.put(key, n == null ? 1L : n + 1);
    }

    /**
     * 把错误归成可统计的特征。
     * <p>
     * 币安的业务失败都长成「接口返回失败 code=11012005 message=...」，
     * 按 code 归类才能看出是同一个毛病在反复出现，否则每条 message 都算一种错。
     */
    private static String errorKey(Exception e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("code=(\\w+)").matcher(msg);
        if (m.find()) {
            return "code=" + m.group(1);
        }
        return e.getClass().getSimpleName();
    }

    private Counter counterOf(String portfolioId) {
        Counter c = counters.get(portfolioId);
        if (c == null) {
            c = new Counter();
            counters.put(portfolioId, c);
        }
        return c;
    }

    /** 是否到了打汇总的时候 */
    public boolean dueForReport() {
        return System.currentTimeMillis() - windowStartedAt >= props.getStatsIntervalMs();
    }

    /**
     * 窗口内失败率超阈值的带单员，用于主动告警。
     * 样本太少（不足 3 次）不判定，避免刚启动就误报。
     */
    public List<String> unhealthy(Map<String, String> names) {
        List<String> bad = new ArrayList<String>();
        for (Map.Entry<String, Counter> e : counters.entrySet()) {
            Counter c = e.getValue();
            if (c.windowAttempts < 3) {
                continue;
            }
            double rate = (double) c.windowFailures / c.windowAttempts;
            if (rate >= props.getStatsAlertRate()) {
                String name = names == null ? null : names.get(e.getKey());
                bad.add((name == null ? e.getKey() : name)
                        + " 失败率 " + pct(rate)
                        + "（" + c.windowFailures + "/" + c.windowAttempts + "）");
            }
        }
        return bad;
    }

    /**
     * 汇总文本。窗口部分反映近期，累计部分反映全程。
     */
    public String summaryText(Map<String, String> names) {
        StringBuilder sb = new StringBuilder();
        long upMs = System.currentTimeMillis() - startedAt;
        sb.append("拉取统计（已运行 ").append(duration(upMs))
                .append("，本窗口 ").append(duration(System.currentTimeMillis() - windowStartedAt))
                .append("）");
        for (Map.Entry<String, Counter> e : counters.entrySet()) {
            Counter c = e.getValue();
            String name = names == null ? null : names.get(e.getKey());
            sb.append("\n  ").append(name == null ? e.getKey() : name).append("：");
            sb.append("累计 ").append(c.attempts - c.failures).append("/").append(c.attempts)
                    .append(" 成功");
            if (c.attempts > 0) {
                sb.append("（失败率 ").append(pct((double) c.failures / c.attempts)).append("）");
            }
            if (c.windowAttempts > 0) {
                sb.append("，本窗口 ").append(c.windowAttempts - c.windowFailures)
                        .append("/").append(c.windowAttempts)
                        .append("（失败率 ").append(pct((double) c.windowFailures / c.windowAttempts))
                        .append("）");
            }
            if (c.maxConsecutiveFailures > 0) {
                sb.append("，最长连续失败 ").append(c.maxConsecutiveFailures).append(" 次");
            }
            if (!c.errorCounts.isEmpty()) {
                sb.append("\n    错误分布 ").append(topErrors(c));
            }
            if (c.lastError != null) {
                sb.append("\n    最近失败 ").append(FMT.format(Instant.ofEpochMilli(c.lastFailureAt)))
                        .append(" ").append(brief(c.lastError));
            }
        }
        return sb.toString();
    }

    /** 按次数降序列出错误特征 */
    private static String topErrors(Counter c) {
        List<Map.Entry<String, Long>> list =
                new ArrayList<Map.Entry<String, Long>>(c.errorCounts.entrySet());
        java.util.Collections.sort(list, new Comparator<Map.Entry<String, Long>>() {
            @Override
            public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                return Long.compare(b.getValue(), a.getValue());
            }
        });
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> e : list) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(e.getKey()).append(" ×").append(e.getValue());
        }
        return sb.toString();
    }

    /** 打完汇总后重置窗口计数，累计值保留 */
    public void resetWindow() {
        for (Counter c : counters.values()) {
            c.windowAttempts = 0;
            c.windowFailures = 0;
        }
        windowStartedAt = System.currentTimeMillis();
    }

    /**
     * 每轮覆盖写一次快照，方便运行中随时查看，不用等汇总也不用翻日志。
     * 写失败只记日志，绝不影响监控主流程。
     */
    public void writeSnapshot(Map<String, String> names) {
        try {
            JSONObject root = new JSONObject(true);
            root.put("updatedAt", FMT.format(Instant.now()));
            root.put("startedAt", FMT.format(Instant.ofEpochMilli(startedAt)));
            root.put("uptime", duration(System.currentTimeMillis() - startedAt));

            JSONObject traders = new JSONObject(true);
            for (Map.Entry<String, Counter> e : counters.entrySet()) {
                Counter c = e.getValue();
                JSONObject t = new JSONObject(true);
                String name = names == null ? null : names.get(e.getKey());
                t.put("name", name == null ? e.getKey() : name);
                t.put("attempts", c.attempts);
                t.put("failures", c.failures);
                t.put("failureRate", c.attempts == 0 ? "-"
                        : pct((double) c.failures / c.attempts));
                t.put("consecutiveFailures", c.consecutiveFailures);
                t.put("maxConsecutiveFailures", c.maxConsecutiveFailures);
                t.put("errorCounts", new LinkedHashMap<String, Long>(c.errorCounts));
                if (c.lastError != null) {
                    t.put("lastFailureAt", FMT.format(Instant.ofEpochMilli(c.lastFailureAt)));
                    t.put("lastError", brief(c.lastError));
                }
                traders.put(e.getKey(), t);
            }
            root.put("traders", traders);

            Path parent = file.toAbsolutePath().getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = Paths.get(file.toAbsolutePath() + ".tmp");
            Files.write(tmp, JSON.toJSONBytes(root, com.alibaba.fastjson.serializer.SerializerFeature.PrettyFormat));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.out.println("[WARN] 统计快照写入失败（不影响监控）：" + e.getMessage());
        }
    }

    private static String pct(double v) {
        return String.format("%.1f%%", v * 100);
    }

    private static String duration(long ms) {
        long s = ms / 1000;
        if (s < 60) {
            return s + " 秒";
        }
        long m = s / 60;
        if (m < 60) {
            return m + " 分";
        }
        long h = m / 60;
        return h < 24 ? h + " 小时 " + (m % 60) + " 分" : (h / 24) + " 天 " + (h % 24) + " 小时";
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 160 ? t.substring(0, 160) + "..." : t;
    }
}
