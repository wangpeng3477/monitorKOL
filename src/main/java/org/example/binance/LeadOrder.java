package org.example.binance;

import com.alibaba.fastjson.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 带单员的一条成交/订单记录。
 * <p>
 * 注意：order-history 是币安站内未公开接口，字段名可能随前端改版变化。
 * 这里对每个字段都准备了多个候选名，取到第一个非空的。
 * 如果发现解析结果为空，用 BN_DUMP_RAW=true 打印原始响应再按实际字段调整。
 */
public class LeadOrder {

    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private final String id;
    private final String portfolioId;
    /** 带单员昵称，只用于展示。刻意不参与去重键，昵称改了不该让历史记录重新推一遍 */
    private final String portfolioName;
    private final String symbol;
    private final String side;
    private final String positionSide;
    private final String price;
    private final String qty;
    private final String quoteQty;
    private final String realizedPnl;
    private final long time;
    private final JSONObject raw;

    private LeadOrder(String id, String portfolioId, String portfolioName, String symbol,
                      String side, String positionSide, String price, String qty, String quoteQty,
                      String realizedPnl, long time, JSONObject raw) {
        this.id = id;
        this.portfolioId = portfolioId;
        this.portfolioName = portfolioName;
        this.symbol = symbol;
        this.side = side;
        this.positionSide = positionSide;
        this.price = price;
        this.qty = qty;
        this.quoteQty = quoteQty;
        this.realizedPnl = realizedPnl;
        this.time = time;
        this.raw = raw;
    }

    public static LeadOrder from(JSONObject o, String portfolioId) {
        return from(o, portfolioId, null);
    }

    /**
     * @param portfolioId   该记录属于哪个带单员，会并入去重键，避免两个带单员的相同操作互相吞掉
     * @param portfolioName 带单员昵称，仅用于展示，可为 null
     */
    public static LeadOrder from(JSONObject o, String portfolioId, String portfolioName) {
        String id = firstNonEmpty(o, "id", "orderId", "tradeId", "uniqueId");
        String symbol = firstNonEmpty(o, "symbol", "symbolName", "pair");
        String side = firstNonEmpty(o, "side", "orderSide");
        String positionSide = firstNonEmpty(o, "positionSide", "posSide", "positionType");
        String price = firstNonEmpty(o, "avgPrice", "averagePrice", "price", "dealPrice");
        String qty = firstNonEmpty(o, "executedQty", "qty", "origQty", "dealQty", "amount");
        // totalPnl 是实测确认的字段名，其余为兼容候选
        String realizedPnl = firstNonEmpty(o, "totalPnl", "realizedPnl", "realizedProfit", "profit", "pnl");
        // 优先 orderTime（下单时刻），LIMIT 单它与 orderUpdateTime 不同
        long time = firstLong(o, "orderTime", "time", "orderUpdateTime", "updateTime", "createTime", "dealTime", "ts");

        // 接口不返回成交金额，用均价 × 数量自己算
        String quoteQty = firstNonEmpty(o, "cumQuote", "quoteQty", "notional", "dealAmount");
        if (quoteQty == null) {
            quoteQty = multiply(price, qty);
        }

        // 该接口不返回订单 ID，用「时间+币种+方向+价格+数量」组合成指纹保证去重可用。
        // 这些值在后续轮询中不会变化，指纹是稳定的。
        if (id == null) {
            id = "fp:" + time + "|" + nz(symbol) + "|" + nz(side) + "|" + nz(positionSide)
                    + "|" + nz(price) + "|" + nz(qty);
        }
        // 带单员前缀：两个人在同一毫秒做出同价同量的相同操作时，指纹会撞车，
        // 后一条会被当成重复而静默丢弃。加前缀彻底避免。
        id = nz(portfolioId) + "|" + id;

        return new LeadOrder(id, portfolioId, portfolioName, symbol, side, positionSide, price, qty,
                quoteQty, realizedPnl, time, o);
    }

    /**
     * 均价 × 数量，保留 2 位小数。任一值非法则返回 null。
     */
    private static String multiply(String price, String qty) {
        if (price == null || qty == null) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(price).multiply(new BigDecimal(qty));
            return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 去掉数字末尾的无意义零，接口返回的是 1674.80627700 这种形式。
     */
    private static String tidy(String num) {
        if (num == null) {
            return null;
        }
        try {
            return new BigDecimal(num).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return num;
        }
    }

    /**
     * 判断盈亏是否为零，用于决定要不要在摘要里展示。
     */
    private static boolean isZero(String num) {
        if (num == null) {
            return true;
        }
        try {
            return new BigDecimal(num).compareTo(BigDecimal.ZERO) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String firstNonEmpty(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.get(k);
            if (v != null) {
                String s = String.valueOf(v).trim();
                if (!s.isEmpty() && !"null".equals(s)) {
                    return s;
                }
            }
        }
        return null;
    }

    private static long firstLong(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.get(k);
            if (v == null) {
                continue;
            }
            try {
                return Long.parseLong(String.valueOf(v).trim());
            } catch (NumberFormatException ignore) {
                // 有可能是字符串日期，交给下一个候选字段
            }
        }
        return 0L;
    }

    private static String nz(String s) {
        return s == null ? "-" : s;
    }

    public String getId() {
        return id;
    }

    /** 该记录属于哪个带单员 */
    public String getPortfolioId() {
        return portfolioId;
    }

    /** 带单员昵称，没取到时退回 ID，保证展示不为空 */
    public String getPortfolioName() {
        return portfolioName == null || portfolioName.trim().isEmpty() ? portfolioId : portfolioName;
    }

    public long getTime() {
        return time;
    }

    public String getSymbol() {
        return symbol;
    }

    /** BUY / SELL */
    public String getSide() {
        return side;
    }

    /** LONG / SHORT */
    public String getPositionSide() {
        return positionSide;
    }

    /** 成交均价 */
    public String getPrice() {
        return price;
    }

    /** 成交数量，单位为币 */
    public String getQty() {
        return qty;
    }

    public JSONObject getRaw() {
        return raw;
    }

    public String timeText() {
        return time > 0 ? FMT.format(Instant.ofEpochMilli(time)) : "时间未知";
    }

    /**
     * 把开平仓方向翻译成中文，便于通知里直接读懂。
     * 币安永续里 side=BUY/SELL 与 positionSide=LONG/SHORT 组合决定开还是平。
     */
    public String actionText() {
        if (side == null || positionSide == null) {
            return nz(side) + "/" + nz(positionSide);
        }
        boolean buy = "BUY".equalsIgnoreCase(side);
        boolean longPos = "LONG".equalsIgnoreCase(positionSide);
        if (longPos) {
            return buy ? "开多" : "平多";
        }
        return buy ? "平空" : "开空";
    }

    /**
     * 单行摘要，用于日志和通知正文。
     */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append(timeText()).append("  ").append(actionText()).append("  ").append(nz(symbol));
        if (price != null) {
            sb.append("  均价 ").append(tidy(price));
        }
        if (qty != null) {
            sb.append("  数量 ").append(tidy(qty));
        }
        if (quoteQty != null) {
            sb.append("  金额 ").append(quoteQty).append(" USDT");
        }
        // 开仓单 totalPnl 为 0，只在平仓有盈亏时展示
        if (!isZero(realizedPnl)) {
            BigDecimal pnl = new BigDecimal(realizedPnl).setScale(2, RoundingMode.HALF_UP);
            sb.append(pnl.signum() >= 0 ? "  盈利 " : "  亏损 ")
                    .append(pnl.abs().toPlainString()).append(" USDT");
        }
        return sb.toString();
    }
}
