package org.example.htx;

import org.example.binance.LeadOrder;

/**
 * 单条跟单信号的处理结果，用于日志与通知展示。
 */
public class CopyTradeResult {

    public enum Status {
        /** 已向 HTX 提交委托 */
        SUBMITTED("已下单"),
        /** 演练模式，只推演不提交 */
        DRY_RUN("演练"),
        /** 主动跳过，属于预期行为 */
        SKIPPED("跳过"),
        /** 执行出错，需要人工关注 */
        FAILED("失败");

        private final String label;

        Status(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }

    private final Status status;
    private final LeadOrder source;
    private final String contractCode;
    private final long volume;
    private final String detail;

    private CopyTradeResult(Status status, LeadOrder source, String contractCode,
                            long volume, String detail) {
        this.status = status;
        this.source = source;
        this.contractCode = contractCode;
        this.volume = volume;
        this.detail = detail;
    }

    public static CopyTradeResult submitted(LeadOrder source, String contractCode,
                                            long volume, String detail) {
        return new CopyTradeResult(Status.SUBMITTED, source, contractCode, volume, detail);
    }

    public static CopyTradeResult dryRun(LeadOrder source, String contractCode,
                                         long volume, String detail) {
        return new CopyTradeResult(Status.DRY_RUN, source, contractCode, volume, detail);
    }

    public static CopyTradeResult skipped(LeadOrder source, String reason) {
        return new CopyTradeResult(Status.SKIPPED, source, null, 0, reason);
    }

    public static CopyTradeResult failed(LeadOrder source, String contractCode, String reason) {
        return new CopyTradeResult(Status.FAILED, source, contractCode, 0, reason);
    }

    public Status getStatus() {
        return status;
    }

    public boolean isNoteworthy() {
        return status != Status.SKIPPED;
    }

    /**
     * 单行摘要：先说清对应的是哪条带单操作，再说本地做了什么。
     */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(status.getLabel()).append("] ");
        sb.append(source.getPortfolioName()).append("  ")
                .append(source.actionText()).append(" ").append(source.getSymbol());
        if (contractCode != null) {
            sb.append(" → HTX ").append(contractCode);
            if (volume > 0) {
                sb.append(" ").append(volume).append(" 张");
            }
        }
        if (detail != null && !detail.isEmpty()) {
            sb.append("\n  ").append(detail);
        }
        return sb.toString();
    }
}
