package com.yaob.telegram.engine;

/**
 * D6 风控校验结果。不可变，便于在引擎与执行层之间安全传递。
 */
public final class ValidationResult {

    private final boolean ok;
    private final String rejectRule;
    private final String rejectReason;

    private ValidationResult(boolean ok, String rejectRule, String rejectReason) {
        this.ok = ok;
        this.rejectRule = rejectRule;
        this.rejectReason = rejectReason;
    }

    /** 构造通过结果。 */
    public static ValidationResult ok() {
        return new ValidationResult(true, null, null);
    }

    /** 构造拒绝结果。 */
    public static ValidationResult reject(String rule, String reason) {
        return new ValidationResult(false, rule, reason);
    }

    public boolean isOk() {
        return ok;
    }

    public String getRejectRule() {
        return rejectRule;
    }

    public String getRejectReason() {
        return rejectReason;
    }

    @Override
    public String toString() {
        return ok ? "ValidationResult{ok=true}" : ("ValidationResult{ok=false, rule=" + rejectRule
                + ", reason=" + rejectReason + '}');
    }
}
