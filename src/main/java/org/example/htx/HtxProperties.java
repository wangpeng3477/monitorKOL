package org.example.htx;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTX 自动跟单配置，绑定 htx.* 前缀。
 * <p>
 * <b>这是会动真钱的模块，默认双保险关闭：</b>
 * <ul>
 *   <li>{@code htx.enabled=false} —— 完全不跟单，只做监控通知</li>
 *   <li>{@code htx.dry-run=true} —— 即使启用，也只推演并推送"将要下的单"，不真正提交</li>
 * </ul>
 * 两个开关都放开才会向交易所提交真实委托。
 */
@Component
@ConfigurationProperties(prefix = "htx")
public class HtxProperties {

    /** 仓位换算方式 */
    public enum SizingMode {
        /**
         * 按账户权益的百分比投入保证金，完全忽略带单员的仓位大小。
         * 名义敞口 = 权益 × equity-percent% × lever-rate。
         */
        EQUITY_PERCENT,
        /** 按带单员数量的固定比例跟 */
        RATIO,
        /** 每单固定名义金额（USDT），忽略带单员数量 */
        FIXED_NOTIONAL
    }

    /**
     * 名义金额换算成张数时的取整方式。
     * <p>
     * HTX v5 下单只接受整数张（volume 必填且为张数），没有按 USDT 计量的参数，
     * 所以「目标名义金额 → 张数」这一步必然有取整误差。
     * 每张价值越高误差越大：BTC-USDT 一张约 64 USDT，目标 173 USDT 时
     * 向下取整只能下 2 张（达成 74%）；而小市值币一张才 1 USDT 出头，误差可忽略。
     */
    public enum VolumeRounding {
        /**
         * 向上取整（默认）。宁可略超目标也不少下，保证金不够时会自动往下压到能下的最大张数。
         */
        UP,
        /** 就近取整。离目标最近，可能略超也可能略少 */
        NEAREST,
        /** 向下取整。绝不超过目标，代价是每张价值高的标的会明显少下 */
        DOWN
    }

    /** 收到平仓信号时平多少 */
    public enum CloseMode {
        /**
         * 平掉该方向的全部持仓，走 /v5/trade/position 市价全平接口。
         * <p>
         * 既然开仓不看带单员的量，本地仓位和对方就没有比例关系，
         * 按比例部分平仓是算不出来的。全平能保证带单员离场后本地不留残仓，
         * 代价是对方分批止盈时本地会一次性走完，吃不到后面的行情。
         * <p>
         * 该接口不需要传张数，因此也不存在「查到的张数在下单前已过期」的竞态。
         * 注意它恒为市价，order-price-type 与 price-match 对它不生效。
         */
        FULL,
        /** 按开仓那套换算规则算出张数再平，不足则平掉可平部分 */
        SIZED
    }

    /** 保证金模式，决定调用全仓还是逐仓接口 */
    public enum MarginMode {
        CROSS, ISOLATED
    }

    /** 总开关，默认关闭 */
    private boolean enabled = false;
    /**
     * 演练模式，默认开启。开启时把换算结果与请求体推送出来但不提交委托，
     * 用于先观察几天换算是否符合预期，再决定是否放开。
     */
    private boolean dryRun = true;

    /** API Key。只需要「合约交易」权限，切勿开提币权限 */
    private String accessKey = "";
    private String secretKey = "";

    private String baseUrl = "https://api.hbdm.com";
    /** 是否复用 bn.proxy-* 的代理访问 HTX */
    private boolean viaProxy = false;

    private MarginMode marginMode = MarginMode.CROSS;
    /**
     * 期望的杠杆倍数。
     * <p>
     * 默认 5x，与 equity-percent=20 搭配得到「名义敞口 = 权益 × 100%」。
     * <p>
     * 注意 v5 下单参数里没有杠杆，杠杆是合约维度的独立设置。程序不会去改它
     * （改杠杆会影响已有持仓的强平价），只会读取交易所的实际值用于换算，
     * 并在与这里配的值不一致时告警。想真正生效需在 HTX 里调整该合约杠杆。
     */
    private int leverRate = 5;
    /**
     * 委托类型，对应 v5 下单的 {@code type} 字段。
     * <p>
     * 跟单要成交确定性，默认 market。v5 只认 market / limit / ioc / fok / post_only，
     * v1 那套 opponent、optimal_5 之类的取值在 v5 会被拒。
     */
    private String orderPriceType = "market";

    /** v5 的 type 只有这三种，ioc / fok 属于 time_in_force，不是 type */
    private static final java.util.Set<String> V5_ORDER_TYPES = new java.util.HashSet<String>(
            java.util.Arrays.asList("market", "limit", "post_only"));

    /** v5 的 price_match 取值，对应 v1 的 opponent / optimal_N */
    private static final java.util.Set<String> V5_PRICE_MATCH = new java.util.HashSet<String>(
            java.util.Arrays.asList("opponent", "optimal_5", "optimal_10", "optimal_20"));

    /**
     * 最优档位报价，对应 v5 的 {@code price_match}，与限价 price 互斥。
     * <p>
     * v1 那套 opponent（对手价）、optimal_5 等取值在 v5 属于这个字段，不是 type。
     * 留空表示不带，配 type=market 已经足够保证成交。
     */
    private String priceMatch = "";

    private SizingMode sizingMode = SizingMode.EQUITY_PERCENT;
    /**
     * EQUITY_PERCENT 模式下，单笔投入的保证金占账户权益的百分比。
     * <p>
     * 20 表示拿 20% 权益当保证金，配 5 倍杠杆后名义敞口等于权益的 100%。
     * 想让名义敞口只占权益 20%，这里应填 4。
     */
    private BigDecimal equityPercent = new BigDecimal("20");
    /**
     * 演练模式下没配 API Key 时假定的账户权益（USDT），仅用于把换算结果算出来看。
     * 实盘一律读真实权益，这个值不参与实盘计算。
     */
    private BigDecimal dryRunEquityUsdt = new BigDecimal("1000");
    /** RATIO 模式下的跟单比例，0.01 表示带单员 1 个币我跟 0.01 个 */
    private BigDecimal ratio = new BigDecimal("0.01");
    /** FIXED_NOTIONAL 模式下每单的名义金额（USDT） */
    private BigDecimal fixedNotionalUsdt = new BigDecimal("50");
    /**
     * 单笔名义金额上限（USDT），超出则按上限截断。填 0 表示不限。
     * <p>
     * EQUITY_PERCENT 模式下敞口本来就由权益推导，这道闸门会和它打架，
     * 除非你想设一个绝对硬顶，否则填 0。
     */
    private BigDecimal maxNotionalUsdt = BigDecimal.ZERO;
    /** 平仓信号的处理方式 */
    private CloseMode closeMode = CloseMode.FULL;
    /** 张数取整方式，默认向上取整 */
    private VolumeRounding volumeRounding = VolumeRounding.UP;
    /**
     * 保证金安全余量比例，默认 2%。
     * <p>
     * 向上取整后若保证金不够要往下压张数，不能贴着可用保证金算：
     * 市价单还要扣手续费（吃单约 0.06% 名义），滑点也可能让实际占用略高于估算。
     * 贴着算会被交易所以保证金不足拒单，留一点余量才压得下去。
     */
    private BigDecimal marginBufferRate = new BigDecimal("0.02");

    /**
     * 信号有效期（毫秒），默认 10 分钟。
     * <p>
     * 超过该时长的记录只通知不跟单。重启或断网恢复后可能一次性捞到一批旧记录，
     * 那时的价格已经不是当时的价格，照单执行等于在错误价位追单。
     */
    private long maxSignalAgeMs = 600_000L;

    /**
     * 只跟这些带单员的信号，留空表示监控到的所有人都跟。
     * <p>
     * 监控和跟单是两件事：可以同时盯多个带单员看通知，但只把其中一个的操作复制到账户。
     * 多人同时跟单会共用同一套仓位，方向相反时互相对冲，平仓语义也会打架，
     * 所以默认建议只填一个。
     */
    private List<String> followPortfolioIds = new ArrayList<String>();

    /** 只跟这些币安标的，留空表示不限制 */
    private List<String> symbolWhitelist = new ArrayList<String>();
    /** 排除这些币安标的，优先级高于白名单 */
    private List<String> symbolBlacklist = new ArrayList<String>();
    /**
     * 币种映射覆盖项，key 为币安 symbol，value 为 HTX contract_code。
     * 默认规则是 BTCUSDT → BTC-USDT，遇到 1000PEPEUSDT 这类前缀倍数标的需要手动映射。
     */
    private Map<String, String> symbolMapping = new LinkedHashMap<String, String>();

    @PostConstruct
    public void validate() {
        if (!enabled) {
            System.out.println("[INFO] HTX 自动跟单未启用（htx.enabled=false），仅做监控通知");
            return;
        }
        if (dryRun) {
            System.out.println("[INFO] HTX 自动跟单已启用，但处于演练模式（htx.dry-run=true），不会提交真实委托");
        } else {
            requireText("htx.access-key", accessKey);
            requireText("htx.secret-key", secretKey);
            System.out.println("[WARN] ============================================");
            System.out.println("[WARN] HTX 自动跟单已进入实盘模式，会提交真实委托！");
            System.out.println("[WARN] " + sizingText() + "，杠杆=" + leverRate + "x"
                    + "，保证金模式=" + marginMode
                    + "，平仓=" + (closeMode == CloseMode.FULL ? "全平" : "按量平"));
            System.out.println("[WARN] ============================================");
        }

        if (leverRate <= 0) {
            throw new IllegalStateException("htx.lever-rate 必须为正数，当前值：" + leverRate);
        }
        // v5 的 type 取值和 v1 的 order_price_type 不兼容，填错会导致每一单都被拒
        String type = orderPriceType == null ? "" : orderPriceType.trim().toLowerCase(Locale.ROOT);
        if (!V5_ORDER_TYPES.contains(type)) {
            String hint = V5_PRICE_MATCH.contains(type)
                    ? "。\"" + type + "\" 在 v5 属于 htx.price-match 而不是 type"
                    : ("ioc".equals(type) || "fok".equals(type)
                        ? "。ioc / fok 在 v5 属于 time_in_force 而不是 type" : "");
            throw new IllegalStateException("htx.order-price-type=\"" + orderPriceType
                    + "\" 不是 v5 接受的委托类型，只支持 " + V5_ORDER_TYPES + hint);
        }
        if (hasPriceMatch() && !V5_PRICE_MATCH.contains(getPriceMatch())) {
            throw new IllegalStateException("htx.price-match=\"" + priceMatch
                    + "\" 不合法，只支持 " + V5_PRICE_MATCH + "，留空表示不使用");
        }
        if (hasPriceMatch() && "market".equals(type)) {
            System.out.println("[WARN] type=market 已是市价单，htx.price-match=" + getPriceMatch()
                    + " 不会起作用，要用最优档位请把 order-price-type 改成 limit");
        }
        if (sizingMode == SizingMode.EQUITY_PERCENT) {
            if (equityPercent.signum() <= 0) {
                throw new IllegalStateException("htx.equity-percent 必须大于 0，当前值：" + equityPercent);
            }
            if (equityPercent.compareTo(new BigDecimal("100")) > 0) {
                throw new IllegalStateException("htx.equity-percent 不能超过 100，当前值：" + equityPercent);
            }
            // 单笔就把全部权益压成保证金，再叠杠杆，一次反向行情就能打穿账户
            if (equityPercent.multiply(BigDecimal.valueOf(leverRate))
                    .compareTo(new BigDecimal("1000")) > 0) {
                System.out.println("[WARN] equity-percent=" + equityPercent + "% × " + leverRate
                        + "x 使单笔名义敞口达到权益的 "
                        + equityPercent.multiply(BigDecimal.valueOf(leverRate)).stripTrailingZeros().toPlainString()
                        + "%，多笔叠加后极易爆仓，请确认这是有意为之");
            }
        }
        if (sizingMode == SizingMode.RATIO && ratio.signum() <= 0) {
            throw new IllegalStateException("htx.ratio 必须大于 0，当前值：" + ratio);
        }
        if (sizingMode == SizingMode.FIXED_NOTIONAL && fixedNotionalUsdt.signum() <= 0) {
            throw new IllegalStateException("htx.fixed-notional-usdt 必须大于 0，当前值：" + fixedNotionalUsdt);
        }
        if (maxNotionalUsdt.signum() < 0) {
            throw new IllegalStateException("htx.max-notional-usdt 不能为负，填 0 表示不限，当前值：" + maxNotionalUsdt);
        }
        if (marginBufferRate.signum() < 0 || marginBufferRate.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalStateException("htx.margin-buffer-rate 必须在 [0,1) 之间，当前值："
                    + marginBufferRate);
        }
        System.out.println("[INFO] HTX 跟单配置：" + summary());
    }

    private static void requireText(String name, String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalStateException("实盘跟单缺少必填配置 " + name);
        }
    }

    /** 脱敏摘要，可安全打印 */
    public String summary() {
        return "marginMode=" + marginMode
                + ", leverRate=" + leverRate
                + ", orderPriceType=" + orderPriceType
                + ", " + sizingText()
                + ", closeMode=" + closeMode
                + ", followPortfolios=" + (followPortfolioIds.isEmpty() ? "全部" : followPortfolioIds)
                + ", maxSignalAgeMs=" + maxSignalAgeMs
                + ", whitelist=" + (symbolWhitelist.isEmpty() ? "不限" : symbolWhitelist)
                + ", blacklist=" + symbolBlacklist
                + ", accessKeyLen=" + getAccessKey().length()
                + ", secretKey=***";
    }

    /**
     * 把生效的换算参数说清楚，只输出当前模式相关的项，避免读日志时被无关默认值干扰。
     */
    private String sizingText() {
        switch (sizingMode) {
            case EQUITY_PERCENT:
                return "换算=权益 " + strip(equityPercent) + "% 作保证金"
                        + "（名义敞口约为权益的 "
                        + strip(equityPercent.multiply(BigDecimal.valueOf(leverRate))) + "%）"
                        + ", 单笔上限=" + capText();
            case FIXED_NOTIONAL:
                return "换算=每单固定 " + strip(fixedNotionalUsdt) + " USDT 名义"
                        + ", 单笔上限=" + capText();
            default:
                return "换算=带单量 × " + strip(ratio) + ", 单笔上限=" + capText();
        }
    }

    private String capText() {
        return hasNotionalCap() ? strip(maxNotionalUsdt) + " USDT" : "不限";
    }

    /** 是否设了名义金额硬顶 */
    public boolean hasNotionalCap() {
        return maxNotionalUsdt != null && maxNotionalUsdt.signum() > 0;
    }

    private static String strip(BigDecimal v) {
        return v == null ? "-" : v.stripTrailingZeros().toPlainString();
    }

    /** 是否真正提交委托 */
    public boolean isLive() {
        return enabled && !dryRun;
    }

    /** 是否配了可调用私有接口的 Key */
    public boolean hasCredentials() {
        return !getAccessKey().isEmpty() && !getSecretKey().isEmpty();
    }

    /**
     * 该带单员的信号是否参与跟单。名单为空表示全部参与。
     */
    public boolean followsPortfolio(String portfolioId) {
        if (followPortfolioIds.isEmpty()) {
            return true;
        }
        if (portfolioId == null) {
            return false;
        }
        for (String id : followPortfolioIds) {
            if (id != null && portfolioId.trim().equals(id.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 币安 symbol 是否允许跟单。黑名单优先。
     */
    public boolean allows(String binanceSymbol) {
        if (binanceSymbol == null) {
            return false;
        }
        String s = binanceSymbol.toUpperCase(Locale.ROOT);
        for (String b : symbolBlacklist) {
            if (s.equalsIgnoreCase(b.trim())) {
                return false;
            }
        }
        if (symbolWhitelist.isEmpty()) {
            return true;
        }
        for (String w : symbolWhitelist) {
            if (s.equalsIgnoreCase(w.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 币安对小市值币用倍数标的（1000PEPEUSDT 表示一手 = 1000 个 PEPE），
     * HTX 则一律用原始币名。识别这段数字前缀是必须的，否则数量会差三个数量级。
     * <p>
     * 只认 1000 及以上的整千前缀，避免把 1INCHUSDT 这类正常币名误拆成 INCH。
     * <p>
     * 分支必须按长到短排列：正则取最左匹配的分支，若 1000 在前，
     * 10000SATS 会被拆成 1000 + 0SATS。
     */
    private static final Pattern MULTIPLIER_PREFIX =
            Pattern.compile("^(1000000|100000|10000|1000)([A-Z0-9]+)$");

    /**
     * 币安 symbol 转 HTX contract_code。先查手动映射，再按默认规则拆 USDT 后缀与倍数前缀。
     *
     * @return 无法推断时返回 null
     */
    public String toContractCode(String binanceSymbol) {
        String mapped = mappingOf(binanceSymbol);
        if (mapped != null) {
            return mapped.isEmpty() ? null : mapped;
        }
        String base = baseAsset(binanceSymbol);
        if (base == null) {
            // 只跟 USDT 本位永续，其他计价单位（币本位、USDC）不在支持范围
            return null;
        }
        return base + "-USDT";
    }

    /**
     * 带单员数量到实际币数量的换算系数。
     * <p>
     * 1000PEPEUSDT 的 executedQty 单位是「千个 PEPE」，换算成 HTX 张数前必须先乘回 1000。
     * 手动映射同样走这套前缀识别，所以在 symbol-mapping 里写 1000PEPEUSDT: PEPE-USDT 也不会算错。
     */
    public BigDecimal leadQtyMultiplier(String binanceSymbol) {
        String s = normalize(binanceSymbol);
        if (s == null || !s.endsWith("USDT") || s.length() <= 4) {
            return BigDecimal.ONE;
        }
        Matcher m = MULTIPLIER_PREFIX.matcher(s.substring(0, s.length() - 4));
        return m.matches() ? new BigDecimal(m.group(1)) : BigDecimal.ONE;
    }

    /**
     * 剥掉 USDT 后缀与倍数前缀后的币名，非 USDT 计价返回 null。
     */
    private String baseAsset(String binanceSymbol) {
        String s = normalize(binanceSymbol);
        if (s == null || !s.endsWith("USDT") || s.length() <= 4) {
            return null;
        }
        String base = s.substring(0, s.length() - 4);
        Matcher m = MULTIPLIER_PREFIX.matcher(base);
        return m.matches() ? m.group(2) : base;
    }

    /**
     * 查手动映射。命中且值为空表示显式屏蔽，返回空串以便调用方区分「未命中」。
     */
    private String mappingOf(String binanceSymbol) {
        String s = normalize(binanceSymbol);
        if (s == null) {
            return null;
        }
        for (Map.Entry<String, String> e : symbolMapping.entrySet()) {
            if (e.getKey() != null && s.equalsIgnoreCase(e.getKey().trim())) {
                String v = e.getValue();
                return v == null || v.trim().isEmpty() ? "" : v.trim().toUpperCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static String normalize(String symbol) {
        if (symbol == null || symbol.trim().isEmpty()) {
            return null;
        }
        return symbol.trim().toUpperCase(Locale.ROOT);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isDryRun() {
        return dryRun;
    }

    public void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }

    public String getAccessKey() {
        return accessKey == null ? "" : accessKey.trim();
    }

    public void setAccessKey(String accessKey) {
        this.accessKey = accessKey;
    }

    public String getSecretKey() {
        return secretKey == null ? "" : secretKey.trim();
    }

    public void setSecretKey(String secretKey) {
        this.secretKey = secretKey;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public boolean isViaProxy() {
        return viaProxy;
    }

    public void setViaProxy(boolean viaProxy) {
        this.viaProxy = viaProxy;
    }

    public MarginMode getMarginMode() {
        return marginMode;
    }

    public void setMarginMode(MarginMode marginMode) {
        this.marginMode = marginMode;
    }

    public int getLeverRate() {
        return leverRate;
    }

    public void setLeverRate(int leverRate) {
        this.leverRate = leverRate;
    }

    public String getOrderPriceType() {
        return orderPriceType == null ? "market" : orderPriceType.trim().toLowerCase(Locale.ROOT);
    }

    public void setOrderPriceType(String orderPriceType) {
        this.orderPriceType = orderPriceType;
    }

    public boolean hasPriceMatch() {
        return priceMatch != null && !priceMatch.trim().isEmpty();
    }

    public String getPriceMatch() {
        return priceMatch == null ? "" : priceMatch.trim().toLowerCase(Locale.ROOT);
    }

    public void setPriceMatch(String priceMatch) {
        this.priceMatch = priceMatch;
    }

    public SizingMode getSizingMode() {
        return sizingMode;
    }

    public void setSizingMode(SizingMode sizingMode) {
        this.sizingMode = sizingMode;
    }

    public BigDecimal getEquityPercent() {
        return equityPercent;
    }

    public void setEquityPercent(BigDecimal equityPercent) {
        this.equityPercent = equityPercent;
    }

    public BigDecimal getDryRunEquityUsdt() {
        return dryRunEquityUsdt;
    }

    public void setDryRunEquityUsdt(BigDecimal dryRunEquityUsdt) {
        this.dryRunEquityUsdt = dryRunEquityUsdt;
    }

    public CloseMode getCloseMode() {
        return closeMode;
    }

    public void setCloseMode(CloseMode closeMode) {
        this.closeMode = closeMode;
    }

    public VolumeRounding getVolumeRounding() {
        return volumeRounding;
    }

    public void setVolumeRounding(VolumeRounding volumeRounding) {
        this.volumeRounding = volumeRounding;
    }

    public BigDecimal getMarginBufferRate() {
        return marginBufferRate;
    }

    public void setMarginBufferRate(BigDecimal marginBufferRate) {
        this.marginBufferRate = marginBufferRate;
    }

    public BigDecimal getRatio() {
        return ratio;
    }

    public void setRatio(BigDecimal ratio) {
        this.ratio = ratio;
    }

    public BigDecimal getFixedNotionalUsdt() {
        return fixedNotionalUsdt;
    }

    public void setFixedNotionalUsdt(BigDecimal fixedNotionalUsdt) {
        this.fixedNotionalUsdt = fixedNotionalUsdt;
    }

    public BigDecimal getMaxNotionalUsdt() {
        return maxNotionalUsdt;
    }

    public void setMaxNotionalUsdt(BigDecimal maxNotionalUsdt) {
        this.maxNotionalUsdt = maxNotionalUsdt;
    }

    public long getMaxSignalAgeMs() {
        return maxSignalAgeMs;
    }

    public void setMaxSignalAgeMs(long maxSignalAgeMs) {
        this.maxSignalAgeMs = maxSignalAgeMs;
    }

    public List<String> getFollowPortfolioIds() {
        return followPortfolioIds;
    }

    public void setFollowPortfolioIds(List<String> followPortfolioIds) {
        this.followPortfolioIds = followPortfolioIds == null
                ? new ArrayList<String>() : followPortfolioIds;
    }

    public List<String> getSymbolWhitelist() {
        return symbolWhitelist;
    }

    public void setSymbolWhitelist(List<String> symbolWhitelist) {
        this.symbolWhitelist = symbolWhitelist == null ? new ArrayList<String>() : symbolWhitelist;
    }

    public List<String> getSymbolBlacklist() {
        return symbolBlacklist;
    }

    public void setSymbolBlacklist(List<String> symbolBlacklist) {
        this.symbolBlacklist = symbolBlacklist == null ? new ArrayList<String>() : symbolBlacklist;
    }

    public Map<String, String> getSymbolMapping() {
        return symbolMapping;
    }

    public void setSymbolMapping(Map<String, String> symbolMapping) {
        this.symbolMapping = symbolMapping == null ? new LinkedHashMap<String, String>() : symbolMapping;
    }
}
