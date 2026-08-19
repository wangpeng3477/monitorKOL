package org.example.binance;

import org.example.htx.CopyTradeResult;
import org.example.htx.CopyTradeService;
import org.example.htx.HtxProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 带单操作监控的定时任务。
 * <p>
 * 用 fixedDelayString 而非 fixedRate：保证两次请求之间始终留足完整间隔，
 * 不会因为单次耗时过长而堆积请求触发风控。
 * <p>
 * 首次运行只建立基线、不推送通知，避免把历史订单一次性刷成告警。
 */
@Component
public class LeadOrderMonitorTask {

    /** 连续失败达到该次数才推送告警，避免网络抖动造成噪音 */
    private static final int ALERT_AFTER_FAILURES = 3;

    private final MonitorProperties props;
    private final LeadOrderClient client;
    private final SeenStore store;
    private final Notifier notifier;
    private final CopyTradeService copyTrade;
    private final HtxProperties htxProps;
    private final PollStats stats;

    private int consecutiveFailures;
    private boolean authAlertSent;
    private boolean unreachableAlertSent;
    /** 启动自检是否已发送，保证每个进程只发一次 */
    private boolean startupNotified;

    public LeadOrderMonitorTask(MonitorProperties props, LeadOrderClient client,
                                SeenStore store, Notifier notifier,
                                CopyTradeService copyTrade, HtxProperties htxProps,
                                PollStats stats) {
        this.props = props;
        this.client = client;
        this.store = store;
        this.notifier = notifier;
        this.copyTrade = copyTrade;
        this.htxProps = htxProps;
        this.stats = stats;
        System.out.println("[INFO] 带单监控任务已注册：" + props.summary());
    }

    /**
     * 定时轮询。initialDelay 留 5 秒等容器完全就绪。
     * 间隔由 bn.interval-ms 控制，默认 5 分钟。
     */
    @Scheduled(initialDelay = 5_000L, fixedDelayString = "${bn.interval-ms:60000}")
    public void poll() {
        try {
            // 逐个带单员拉取。单个失败不能拖垮其他人，所以异常在循环里就地处理，
            // 只有全部失败才按整体故障对外告警。
            List<String> ids = props.portfolioIds();
            List<LeadOrder> fresh = new ArrayList<LeadOrder>();
            LeadOrder latest = null;
            int windowTotal = 0;
            int failed = 0;
            boolean dirty = false;
            Exception lastError = null;

            for (String id : ids) {
                List<LeadOrder> orders;
                try {
                    orders = client.fetchRecent(id);
                    stats.recordSuccess(id);
                } catch (Exception e) {
                    failed++;
                    lastError = e;
                    stats.recordFailure(id, e);
                    System.out.println("[ERROR] 拉取带单员 " + client.nicknameOf(id) + " 失败："
                            + e.getClass().getSimpleName() + " " + e.getMessage());
                    continue;
                }
                windowTotal += orders.size();
                latest = later(latest, latestOf(orders));

                // 该带单员还没建基线时，历史记录只入库不推送
                boolean baselined = store.isBaselined(id);
                for (LeadOrder o : orders) {
                    if (store.contains(o.getId())) {
                        continue;
                    }
                    store.add(o.getId());
                    dirty = true;
                    if (baselined) {
                        fresh.add(o);
                    }
                }
                if (!baselined) {
                    store.markBaselined(id);
                    dirty = true;
                    System.out.println("[INFO] 带单员 " + id + " 首次纳入监控，已记录 "
                            + orders.size() + " 条历史订单作为基线，未推送通知");
                }
            }

            // 统计快照每轮都刷，保证运行中随时能查到最新频率
            Map<String, String> names = traderNames(ids);
            stats.writeSnapshot(names);
            reportStatsIfDue(names);

            if (failed == ids.size() && lastError != null) {
                // 全挂了才走异常分类逻辑，交给外层 catch
                throw lastError;
            }

            consecutiveFailures = 0;
            authAlertSent = false;
            unreachableAlertSent = false;

            // 启动自检只打日志不推群
            if (props.isNotifyOnStartup() && !startupNotified) {
                startupNotified = true;
                List<String> traders = new ArrayList<String>();
                for (String id : ids) {
                    traders.add(client.nicknameOf(id) + "(" + id + ")");
                }
                notifier.notifyStartup(latest, windowTotal, traders);
            }

            if (fresh.isEmpty()) {
                if (dirty) {
                    store.save();
                }
                System.out.println("[INFO] 本轮无新增（窗口内 " + windowTotal
                        + " 条，累计已知 " + store.size() + " 条）");
                return;
            }

            // 多个带单员的记录混在一起，按时间升序排好，保证跟单按实际发生顺序执行
            Collections.sort(fresh, new Comparator<LeadOrder>() {
                @Override
                public int compare(LeadOrder a, LeadOrder b) {
                    return Long.compare(a.getTime(), b.getTime());
                }
            });

            // 先落盘再跟单：万一下单过程中进程被杀，重启后不会把同一批信号再执行一遍
            store.save();
            notifier.notifyNewOrders(fresh);
            followOnHtx(fresh);

        } catch (LeadOrderClient.UnreachableException e) {
            // 网络不通属于环境问题，重试无用，只提醒一次，恢复后自动复位
            System.out.println("[ERROR] " + e.getMessage());
            if (!unreachableAlertSent) {
                notifier.notifyAlert("网络不可达，监控已暂停产出", e.getMessage());
                unreachableAlertSent = true;
            }
        } catch (LeadOrderClient.AuthExpiredException e) {
            // 凭证问题重试无意义，必须人工介入，但只提醒一次避免刷屏
            System.out.println("[ERROR] " + e.getMessage());
            if (!authAlertSent) {
                notifier.notifyAlert("凭证已失效，监控已暂停产出",
                        e.getMessage() + "\n请重新登录币安，更新 BN_COOKIE 与 BN_CSRF_TOKEN 后重启进程。");
                authAlertSent = true;
            }
        } catch (LeadOrderClient.BlockedException e) {
            System.out.println("[ERROR] " + e.getMessage());
            notifier.notifyAlert("请求被风控拦截", e.getMessage());
        } catch (Exception e) {
            // 兜住所有异常，否则 @Scheduled 任务抛异常后本次调度链会中断
            consecutiveFailures++;
            System.out.println("[ERROR] 第 " + consecutiveFailures + " 次失败："
                    + e.getClass().getSimpleName() + " " + e.getMessage());
            if (consecutiveFailures >= ALERT_AFTER_FAILURES) {
                notifier.notifyAlert("连续 " + consecutiveFailures + " 次拉取失败",
                        String.valueOf(e.getMessage()));
                consecutiveFailures = 0;
            }
        }
    }

    /** portfolioId → 展示名，用于统计输出 */
    private Map<String, String> traderNames(List<String> ids) {
        Map<String, String> names = new LinkedHashMap<String, String>();
        for (String id : ids) {
            names.put(id, client.nicknameOf(id));
        }
        return names;
    }

    /**
     * 到点就打一次汇总，失败率过高时额外推群。
     * <p>
     * 告警只在窗口结束时判定一次，不会每轮刷屏；判定后窗口计数清零，
     * 所以恢复正常后下个窗口自然不再告警。
     */
    private void reportStatsIfDue(Map<String, String> names) {
        if (!stats.dueForReport()) {
            return;
        }
        System.out.println("[STAT] " + stats.summaryText(names));

        List<String> bad = stats.unhealthy(names);
        if (!bad.isEmpty()) {
            notifier.notifyAlert("拉取失败率偏高", String.join("\n", bad)
                    + "\n\n" + stats.summaryText(names));
        }
        stats.resetWindow();
    }

    /**
     * 按新增信号在 HTX 同步下单/平仓。
     * <p>
     * fresh 是升序的，直接按序执行即符合带单员的实际操作顺序。
     * 跟单整体失败只告警，不影响监控本身继续运行。
     */
    private void followOnHtx(List<LeadOrder> fresh) {
        if (!copyTrade.isEnabled()) {
            return;
        }
        try {
            List<CopyTradeResult> results = copyTrade.follow(fresh);
            notifier.notifyCopyResults(results, htxProps.isLive());
        } catch (Exception e) {
            System.out.println("[ERROR] HTX 跟单流程异常：" + e.getClass().getSimpleName()
                    + " " + e.getMessage());
            notifier.notifyAlert("HTX 跟单流程异常", String.valueOf(e.getMessage()));
        }
    }

    /**
     * 取时间最大的一条。客户端返回的是升序，但不依赖该假设，显式比较更稳。
     */
    private static LeadOrder latestOf(List<LeadOrder> orders) {
        LeadOrder latest = null;
        for (LeadOrder o : orders) {
            if (latest == null || o.getTime() > latest.getTime()) {
                latest = o;
            }
        }
        return latest;
    }

    /** 取两者中较晚的一条，用于跨带单员求全局最新 */
    private static LeadOrder later(LeadOrder a, LeadOrder b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return b.getTime() > a.getTime() ? b : a;
    }
}
