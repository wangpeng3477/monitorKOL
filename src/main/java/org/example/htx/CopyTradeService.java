package org.example.htx;

import com.alibaba.fastjson.JSON;
import org.example.binance.LeadOrder;
import org.example.binance.MonitorProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把币安带单员的操作翻译成 HTX 委托并执行。
 * <p>
 * 只借用带单员的<b>方向和时机</b>，仓位大小由本地账户权益决定
 * （默认 EQUITY_PERCENT 模式），对方是重仓还是试仓一概不看。
 * <p>
 * 方向映射（币安 side + positionSide 组合决定开平）：
 * <pre>
 * BUY  + LONG  开多 → HTX direction=buy,  offset=open
 * SELL + LONG  平多 → HTX direction=sell, offset=close
 * SELL + SHORT 开空 → HTX direction=sell, offset=open
 * BUY  + SHORT 平空 → HTX direction=buy,  offset=close
 * </pre>
 * 设计上的几条硬约束：
 * <ul>
 *   <li>只处理新增信号，首次建立基线时不跟单（由调用方保证）</li>
 *   <li>过期信号只通知不执行，避免重启后在错误价位追一批旧单</li>
 *   <li>平仓永远以本地实际持仓为准，没有持仓就跳过，绝不因跟单而反向开仓</li>
 *   <li>开仓前核对可用保证金，不足则跳过，而不是丢给交易所报错</li>
 *   <li>任何一条信号出错都不影响后续信号，也不向上抛异常中断调度</li>
 * </ul>
 */
@Component
public class CopyTradeService {

    /** 换算中间精度，足够覆盖 PEPE 这类 1e-8 量级的价格 */
    private static final int SCALE = 18;

    private final HtxProperties props;
    private final HtxClient client;

    private final MonitorProperties monitorProps;

    public CopyTradeService(HtxProperties props, HtxClient client, MonitorProperties monitorProps) {
        this.props = props;
        this.client = client;
        this.monitorProps = monitorProps;
    }

    /**
     * 启动预检：跟单开着就先探一次账户，别等信号来了才发现账户根本不能下单。
     * <p>
     * 只调只读接口，任何失败都只打日志，不阻断启动 —— 监控本身不该被跟单的问题拖垮。
     */
    @PostConstruct
    public void preflight() {
        if (!props.isEnabled()) {
            return;
        }

        List<String> monitored = monitorProps.portfolioIds();
        List<String> follow = props.getFollowPortfolioIds();
        if (follow.isEmpty()) {
            System.out.println("[INFO] 跟单范围：监控到的全部带单员 " + monitored);
            if (monitored.size() > 1) {
                System.out.println("[WARN] 同时跟多个带单员会共用同一套仓位，"
                        + "方向相反时互相对冲、平仓也会互相误平。"
                        + "建议用 htx.follow-portfolio-ids 指定只跟一个人。");
            }
        } else {
            System.out.println("[INFO] 跟单范围：只跟 " + follow
                    + "，其余带单员只通知不跟单");
            for (String id : follow) {
                if (!monitored.contains(id)) {
                    System.out.println("[WARN] htx.follow-portfolio-ids 里的 " + id
                            + " 不在 bn.portfolio-ids 监控列表里，它永远不会产生跟单信号，请检查是否填错");
                }
            }
        }
        if (!props.hasCredentials()) {
            System.out.println("[WARN] HTX 跟单已启用但未配 API Key，"
                    + "开仓会用 htx.dry-run-equity-usdt 假定权益推演，平仓无法核对持仓");
            return;
        }
        try {
            HtxClient.AccountBalance b = client.accountBalance();
            BigDecimal avail = b.getMarginAvailable();
            System.out.println("[INFO] HTX 账户权益 " + money(b.getMarginBalance()) + " USDT"
                    + "，可用保证金 " + (avail == null ? "未知" : money(avail) + " USDT"));
            if (avail != null && avail.signum() <= 0) {
                System.out.println("[WARN] 可用保证金为 0，当前无法开新仓，开仓信号会被跳过。"
                        + "账户里已有持仓占满保证金时属正常现象。");
            }
        } catch (Exception e) {
            System.out.println("[WARN] 读取 HTX 账户权益失败：" + e.getMessage());
        }
        // 持仓查询是平仓的前提，探一次让问题在启动时就暴露
        try {
            client.availableToClose("BTC-USDT", "long");
            System.out.println("[INFO] HTX 持仓查询正常");
        } catch (Exception e) {
            System.out.println("[WARN] ============================================");
            System.out.println("[WARN] HTX 持仓查询不可用，平仓信号会全部失败：" + e.getMessage());
            System.out.println("[WARN] 在此之前请勿把 htx.dry-run 关掉，"
                    + "否则会开出无法自动平仓的仓位。");
            System.out.println("[WARN] ============================================");
        }
    }

    public boolean isEnabled() {
        return props.isEnabled();
    }

    /**
     * 按时间正序逐条跟单。
     * <p>
     * 顺序很重要：必须按带单员实际操作的先后执行，先开后平。
     * 通知展示是倒序，执行必须正序，两者不能混。
     *
     * @param ordersAsc 新增信号，需按时间升序
     */
    public List<CopyTradeResult> follow(List<LeadOrder> ordersAsc) {
        List<CopyTradeResult> results = new ArrayList<CopyTradeResult>();
        if (!props.isEnabled()) {
            return results;
        }
        for (LeadOrder o : ordersAsc) {
            CopyTradeResult r;
            try {
                r = followOne(o);
            } catch (Exception e) {
                // 兜住一切，单条失败不能拖累其余信号
                r = CopyTradeResult.failed(o, null,
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            System.out.println("[HTX] " + r.summary());
            results.add(r);
        }
        return results;
    }

    private CopyTradeResult followOne(LeadOrder o) throws HtxClient.HtxException {
        // 只跟名单里的带单员。其余人的操作照常通知，但不动账户
        if (!props.followsPortfolio(o.getPortfolioId())) {
            return CopyTradeResult.skipped(o, o.getPortfolioName() + " 只监控不跟单");
        }

        String side = o.getSide();
        String positionSide = o.getPositionSide();
        if (side == null || positionSide == null) {
            return CopyTradeResult.skipped(o, "缺少 side/positionSide，无法判断开平方向");
        }
        boolean buy = "BUY".equalsIgnoreCase(side);
        boolean sell = "SELL".equalsIgnoreCase(side);
        boolean longPos = "LONG".equalsIgnoreCase(positionSide);
        boolean shortPos = "SHORT".equalsIgnoreCase(positionSide);
        if (!buy && !sell) {
            return CopyTradeResult.skipped(o, "无法识别的 side=" + side);
        }
        if (!longPos && !shortPos) {
            return CopyTradeResult.skipped(o, "无法识别的 positionSide=" + positionSide);
        }

        if (o.getTime() <= 0) {
            return CopyTradeResult.skipped(o, "记录缺少时间，无法判断是否过期");
        }
        long age = System.currentTimeMillis() - o.getTime();
        if (age > props.getMaxSignalAgeMs()) {
            return CopyTradeResult.skipped(o, "信号已过期 " + (age / 1000) + " 秒（上限 "
                    + (props.getMaxSignalAgeMs() / 1000) + " 秒），只通知不跟单");
        }

        if (!props.allows(o.getSymbol())) {
            return CopyTradeResult.skipped(o, o.getSymbol() + " 不在跟单名单内");
        }
        String contractCode = props.toContractCode(o.getSymbol());
        if (contractCode == null) {
            return CopyTradeResult.skipped(o, "无法把 " + o.getSymbol()
                    + " 映射为 HTX 合约，可在 htx.symbol-mapping 里手动指定");
        }
        HtxClient.ContractInfo info = client.contractInfo(contractCode);
        if (info == null) {
            return CopyTradeResult.skipped(o, "HTX 没有 " + contractCode
                    + " 这个可交易的 USDT 永续合约");
        }

        // 开多、开空是 buy+LONG 与 sell+SHORT，即 buy 与 longPos 同真同假
        boolean open = (buy == longPos);
        return open
                ? followOpen(o, info, contractCode, buy ? "buy" : "sell", longPos ? "long" : "short")
                : followClose(o, info, contractCode, longPos);
    }

    /**
     * 取该合约该方向的实际杠杆。
     * <p>
     * v5 的杠杆是合约维度的独立设置，不在下单参数里，所以换算必须用交易所的实际值。
     * 拿不到就退回配置值，并说明原因。
     */
    private int leverageFor(String contractCode, String positionSide) {
        if (!props.hasCredentials()) {
            return props.getLeverRate();
        }
        try {
            Integer actual = client.leverageOf(contractCode, positionSide);
            if (actual == null || actual <= 0) {
                return props.getLeverRate();
            }
            if (actual != props.getLeverRate()) {
                System.out.println("[WARN] " + contractCode + " " + positionSide
                        + " 在 HTX 上的实际杠杆是 " + actual + "x，配置写的是 "
                        + props.getLeverRate() + "x。按实际值换算，"
                        + "要改请到 HTX 里调整该合约杠杆（改杠杆会影响已有持仓的强平价，程序不会自动改）。");
            }
            return actual;
        } catch (Exception e) {
            System.out.println("[WARN] 读取 " + contractCode + " 实际杠杆失败，暂用配置值 "
                    + props.getLeverRate() + "x：" + e.getMessage());
            return props.getLeverRate();
        }
    }

    // ---------- 开仓 ----------

    private CopyTradeResult followOpen(LeadOrder o, HtxClient.ContractInfo info,
                                       String contractCode, String side, String positionSide)
            throws HtxClient.HtxException {
        BigDecimal coinPrice = coinPrice(o);
        if (coinPrice == null) {
            return CopyTradeResult.skipped(o, "记录缺少有效均价，无法换算下单量");
        }

        int lever = leverageFor(contractCode, positionSide);

        // 目标名义金额。EQUITY_PERCENT 下与带单员的量完全无关
        BigDecimal notional;
        BigDecimal margin = null;
        BigDecimal equity = null;
        HtxClient.AccountBalance balance = null;

        switch (props.getSizingMode()) {
            case EQUITY_PERCENT:
                balance = equityOf();
                if (balance == null) {
                    return CopyTradeResult.skipped(o,
                            "演练模式未配 API Key 且 htx.dry-run-equity-usdt 无效，无法推演权益比例下单");
                }
                equity = balance.getMarginBalance();
                if (equity.signum() <= 0) {
                    return CopyTradeResult.skipped(o, "HTX 账户权益为 "
                            + strip(equity) + " USDT，无法开仓");
                }
                margin = equity.multiply(props.getEquityPercent())
                        .divide(new BigDecimal("100"), SCALE, RoundingMode.DOWN);
                notional = margin.multiply(BigDecimal.valueOf(lever));
                break;
            case FIXED_NOTIONAL:
                notional = props.getFixedNotionalUsdt();
                break;
            default:
                BigDecimal leadCoinQty = leadCoinQty(o);
                if (leadCoinQty == null) {
                    return CopyTradeResult.skipped(o, "记录缺少有效数量，比例模式无法换算");
                }
                notional = leadCoinQty.multiply(props.getRatio()).multiply(coinPrice);
                break;
        }

        // 名义金额硬顶：超限就压到上限，而不是整单放弃，保证方向能跟上
        boolean capped = false;
        if (props.hasNotionalCap() && notional.compareTo(props.getMaxNotionalUsdt()) > 0) {
            notional = props.getMaxNotionalUsdt();
            capped = true;
        }

        BigDecimal targetNotional = notional;
        long volume = toVolume(notional, coinPrice, info);
        if (volume <= 0) {
            return CopyTradeResult.skipped(o, notEnoughForOneLot(info, coinPrice, notional, lever));
        }

        if (balance == null && props.hasCredentials()) {
            // 非权益模式也要拿一次余额，否则会往一个没有可用保证金的账户里丢单
            try {
                balance = client.accountBalance();
            } catch (Exception ignore) {
                // 查不到就不拦，交给交易所判断
            }
        }

        // 向上取整可能超出可用保证金，这里往下压到能下的最大张数，而不是整单放弃
        String shrinkNote = null;
        if (balance != null && balance.getMarginAvailable() != null) {
            BigDecimal available = balance.getMarginAvailable();
            BigDecimal lotNotional = info.getContractSize().multiply(coinPrice);
            long affordable = affordableVolume(available, lever, lotNotional);
            if (affordable <= 0) {
                return CopyTradeResult.skipped(o, "可用保证金不足，连 1 张都下不起（1 张需 "
                        + money(lotNotional.divide(BigDecimal.valueOf(lever), SCALE, RoundingMode.UP))
                        + " USDT，可用 " + money(available) + " USDT）");
            }
            if (affordable < volume) {
                shrinkNote = "保证金不足，张数由 " + volume + " 压到 " + affordable
                        + "（可用 " + money(available) + " USDT，留 "
                        + strip(props.getMarginBufferRate().multiply(new BigDecimal("100")))
                        + "% 余量给手续费与滑点）";
                volume = affordable;
            }
        }

        BigDecimal actualNotional = notionalOf(volume, info, coinPrice);
        BigDecimal actualMargin = actualNotional.divide(BigDecimal.valueOf(lever), SCALE, RoundingMode.UP);

        String note = openNote(o, info, coinPrice, volume, equity, targetNotional, actualNotional,
                actualMargin, lever, capped);
        if (shrinkNote != null) {
            note = note + "\n  " + shrinkNote;
        }
        return submit(o, contractCode, side, positionSide, volume, false, note);
    }

    // ---------- 平仓 ----------

    /**
     * 平仓一律以本地实际持仓为准。
     * <p>
     * FULL 模式直接全平；SIZED 模式按开仓那套算出张数，再与可平量取小。
     * 两种模式都不会因为带单员平仓而在本地开出反向仓。
     */
    private CopyTradeResult followClose(LeadOrder o, HtxClient.ContractInfo info,
                                        String contractCode, boolean longPos)
            throws HtxClient.HtxException {
        // 平多是卖出多头仓位，平空是买入空头仓位
        String side = longPos ? "sell" : "buy";
        String positionSide = longPos ? "long" : "short";
        String positionLabel = longPos ? "多头" : "空头";

        if (!props.hasCredentials()) {
            // 演练且没 Key，查不到持仓，只能把意图讲清楚
            return CopyTradeResult.dryRun(o, contractCode, 0,
                    "将平掉 HTX 上 " + contractCode + " 的" + positionLabel
                            + (props.getCloseMode() == HtxProperties.CloseMode.FULL ? "全部持仓" : "对应张数")
                            + "\n  未配 API Key，查不到实际张数，故未推演具体数量");
        }

        BigDecimal available = client.availableToClose(contractCode, positionSide);
        long availableVolume = available.setScale(0, RoundingMode.DOWN).longValue();
        if (availableVolume <= 0) {
            return CopyTradeResult.skipped(o, "HTX 上没有 " + contractCode + " 的"
                    + positionLabel + "持仓（可平 " + strip(available) + " 张），无需平仓");
        }

        if (props.getCloseMode() == HtxProperties.CloseMode.FULL) {
            // 走市价全平专用接口：不传张数，避免查询到下单之间持仓变化导致数量过期
            return closeAll(o, contractCode, positionSide, positionLabel, availableVolume);
        }

        long volume;
        String note;
        {
            BigDecimal coinPrice = coinPrice(o);
            if (coinPrice == null) {
                return CopyTradeResult.skipped(o, "记录缺少有效均价，SIZED 模式无法换算平仓量");
            }
            long sized = sizedCloseVolume(o, info, coinPrice,
                    leverageFor(contractCode, positionSide));
            if (sized <= 0) {
                return CopyTradeResult.skipped(o, "按量平仓换算后不足 1 张");
            }
            volume = Math.min(sized, availableVolume);
            note = "按量平 " + positionLabel + " " + volume + " 张"
                    + (sized > availableVolume ? "（目标 " + sized + " 张，可平仅 " + availableVolume + " 张）" : "");
        }
        return submit(o, contractCode, side, positionSide, volume, true, note);
    }

    /**
     * 市价全平。用 /v5/trade/position，请求里不带张数。
     *
     * @param knownVolume 下单前查到的可平张数，仅用于日志展示，不参与请求
     */
    private CopyTradeResult closeAll(LeadOrder o, String contractCode, String positionSide,
                                     String positionLabel, long knownVolume)
            throws HtxClient.HtxException {
        String note = "市价全平" + positionLabel + "（下单时查到 " + knownVolume
                + " 张，请求不带张数，由交易所按实际持仓全平）";
        Map<String, Object> body = client.closePositionBody(contractCode, positionSide);

        if (!props.isLive()) {
            return CopyTradeResult.dryRun(o, contractCode, knownVolume,
                    note + "\n  请求体 " + JSON.toJSONString(body));
        }
        String orderId = client.closePosition(contractCode, positionSide);
        return CopyTradeResult.submitted(o, contractCode, knownVolume,
                note + "\n  orderId " + orderId);
    }

    /**
     * SIZED 平仓的目标张数，复用开仓的名义金额口径。
     */
    private long sizedCloseVolume(LeadOrder o, HtxClient.ContractInfo info,
                                  BigDecimal coinPrice, int lever)
            throws HtxClient.HtxException {
        BigDecimal notional;
        switch (props.getSizingMode()) {
            case EQUITY_PERCENT:
                HtxClient.AccountBalance b = equityOf();
                if (b == null || b.getMarginBalance().signum() <= 0) {
                    return 0;
                }
                notional = b.getMarginBalance().multiply(props.getEquityPercent())
                        .divide(new BigDecimal("100"), SCALE, RoundingMode.DOWN)
                        .multiply(BigDecimal.valueOf(lever));
                break;
            case FIXED_NOTIONAL:
                notional = props.getFixedNotionalUsdt();
                break;
            default:
                BigDecimal leadCoinQty = leadCoinQty(o);
                if (leadCoinQty == null) {
                    return 0;
                }
                notional = leadCoinQty.multiply(props.getRatio()).multiply(coinPrice);
                break;
        }
        if (props.hasNotionalCap() && notional.compareTo(props.getMaxNotionalUsdt()) > 0) {
            notional = props.getMaxNotionalUsdt();
        }
        return toVolume(notional, coinPrice, info);
    }

    // ---------- 公共辅助 ----------

    /**
     * @param reduceOnly 平仓传 true。v5 没有 offset，靠这个防止张数算多时反手开仓
     */
    private CopyTradeResult submit(LeadOrder o, String contractCode, String side,
                                   String positionSide, long volume, boolean reduceOnly, String note)
            throws HtxClient.HtxException {
        Map<String, Object> body = client.orderBody(contractCode, side, positionSide, volume, reduceOnly);
        if (!props.isLive()) {
            return CopyTradeResult.dryRun(o, contractCode, volume,
                    note + "\n  请求体 " + JSON.toJSONString(body));
        }
        String orderId = client.placeOrder(contractCode, side, positionSide, volume, reduceOnly);
        return CopyTradeResult.submitted(o, contractCode, volume, note + "\n  orderId " + orderId);
    }

    /**
     * 取账户权益。实盘必须读真实值；演练且没配 Key 时用假定值，让人能先看换算。
     *
     * @return 无法确定权益时返回 null
     */
    private HtxClient.AccountBalance equityOf() throws HtxClient.HtxException {
        if (props.hasCredentials()) {
            return client.accountBalance();
        }
        BigDecimal assumed = props.getDryRunEquityUsdt();
        if (assumed == null || assumed.signum() <= 0) {
            return null;
        }
        // 假定权益全部可用，演练不做保证金校验
        return new HtxClient.AccountBalance(assumed, null);
    }

    /**
     * 单币口径的价格。
     * <p>
     * 币安 1000PEPEUSDT 的价格是「每千个」，必须除掉倍数才能和 HTX 的
     * contract_size 同量纲，否则数量会差三个数量级。
     */
    private BigDecimal coinPrice(LeadOrder o) {
        BigDecimal leadPrice = parsePositive(o.getPrice());
        if (leadPrice == null) {
            return null;
        }
        return leadPrice.divide(props.leadQtyMultiplier(o.getSymbol()), SCALE, RoundingMode.HALF_UP);
    }

    /** 带单员成交量换算成单币口径 */
    private BigDecimal leadCoinQty(LeadOrder o) {
        BigDecimal q = parsePositive(o.getQty());
        return q == null ? null : q.multiply(props.leadQtyMultiplier(o.getSymbol()));
    }

    /**
     * 名义金额 → 张数。
     * <p>
     * v5 只接受整数张，所以这一步必然有误差。DOWN 绝不超目标但可能明显少下，
     * NEAREST 更贴近目标但可能略超，超出部分由后面的可用保证金校验兜住。
     */
    private long toVolume(BigDecimal notional, BigDecimal coinPrice, HtxClient.ContractInfo info) {
        BigDecimal lots = notional.divide(coinPrice, SCALE, RoundingMode.DOWN)
                .divide(info.getContractSize(), SCALE, RoundingMode.DOWN);
        RoundingMode mode;
        switch (props.getVolumeRounding()) {
            case UP:
                mode = RoundingMode.UP;
                break;
            case NEAREST:
                mode = RoundingMode.HALF_UP;
                break;
            default:
                mode = RoundingMode.DOWN;
                break;
        }
        return lots.setScale(0, mode).longValue();
    }

    /**
     * 在可用保证金允许范围内最多能下多少张。
     * <p>
     * 留 margin-buffer-rate 的余量：市价单还要扣手续费，滑点也可能让实际占用高于估算，
     * 贴着可用保证金算会被交易所拒单。
     */
    private long affordableVolume(BigDecimal available, int lever, BigDecimal lotNotional) {
        BigDecimal usable = available.multiply(
                BigDecimal.ONE.subtract(props.getMarginBufferRate()));
        if (usable.signum() <= 0) {
            return 0;
        }
        return usable.multiply(BigDecimal.valueOf(lever))
                .divide(lotNotional, 0, RoundingMode.DOWN).longValue();
    }

    private static BigDecimal notionalOf(long volume, HtxClient.ContractInfo info,
                                         BigDecimal coinPrice) {
        return info.getContractSize().multiply(BigDecimal.valueOf(volume)).multiply(coinPrice);
    }

    private String notEnoughForOneLot(HtxClient.ContractInfo info, BigDecimal coinPrice,
                                      BigDecimal notional, int lever) {
        BigDecimal oneLot = info.getContractSize().multiply(coinPrice);
        String knob;
        switch (props.getSizingMode()) {
            case EQUITY_PERCENT:
                knob = "htx.equity-percent 或 htx.lever-rate";
                break;
            case FIXED_NOTIONAL:
                knob = "htx.fixed-notional-usdt";
                break;
            default:
                knob = "htx.ratio";
                break;
        }
        return "目标名义 " + money(notional) + " USDT（" + lever + "x）不足 1 张（1 张 = "
                + strip(info.getContractSize()) + " 币，约 " + money(oneLot)
                + " USDT），需调大 " + knob;
    }

    /**
     * 说明这一单是怎么算出来的，便于事后核对换算是否符合预期。
     */
    private String openNote(LeadOrder o, HtxClient.ContractInfo info, BigDecimal coinPrice,
                            long volume, BigDecimal equity, BigDecimal targetNotional,
                            BigDecimal notional, BigDecimal margin, int lever, boolean capped) {
        BigDecimal coinQty = info.getContractSize().multiply(BigDecimal.valueOf(volume));
        StringBuilder sb = new StringBuilder();

        if (props.getSizingMode() == HtxProperties.SizingMode.EQUITY_PERCENT && equity != null) {
            sb.append("权益 ").append(money(equity)).append(" USDT × ")
                    .append(strip(props.getEquityPercent())).append("% × ")
                    .append(lever).append("x = 目标名义 ").append(money(targetNotional))
                    .append(" USDT");
        } else {
            sb.append("目标名义 ").append(money(targetNotional)).append(" USDT，")
                    .append(lever).append("x");
        }
        sb.append("\n  → ").append(volume).append(" 张 × ")
                .append(strip(info.getContractSize())).append(" = ")
                .append(strip(coinQty)).append(" 币，实际名义 ").append(money(notional))
                .append(" USDT，占用保证金 ").append(money(margin)).append(" USDT，")
                .append(props.getMarginMode() == HtxProperties.MarginMode.CROSS ? "全仓" : "逐仓");

        // 每张价值高的标的（BTC 一张 64 USDT）取整误差会很显眼，偏差超 5% 就点出来
        if (targetNotional.signum() > 0) {
            BigDecimal ratio = notional.divide(targetNotional, 4, RoundingMode.HALF_UP);
            BigDecimal deviation = ratio.subtract(BigDecimal.ONE).abs();
            if (deviation.compareTo(new BigDecimal("0.05")) > 0) {
                sb.append("\n  取整后达成 ").append(pct(ratio))
                        .append("（1 张 = ").append(money(info.getContractSize().multiply(coinPrice)))
                        .append(" USDT，").append(props.getVolumeRounding())
                        .append(" 取整）");
            }
        }

        BigDecimal multiplier = props.leadQtyMultiplier(o.getSymbol());
        if (multiplier.compareTo(BigDecimal.ONE) != 0) {
            sb.append("\n  已按币安倍数标的还原单币价格：÷").append(strip(multiplier));
        }
        if (capped) {
            sb.append("\n  已按单笔上限 ").append(strip(props.getMaxNotionalUsdt())).append(" USDT 截断");
        }
        return sb.toString();
    }

    private static BigDecimal parsePositive(String s) {
        if (s == null || s.trim().isEmpty()) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(s.trim());
            return v.signum() > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String money(BigDecimal v) {
        return v == null ? "-" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String pct(BigDecimal ratio) {
        return ratio.multiply(new BigDecimal("100")).setScale(1, RoundingMode.HALF_UP)
                .toPlainString() + "%";
    }

    private static String strip(BigDecimal v) {
        return v == null ? "-" : v.stripTrailingZeros().toPlainString();
    }
}
