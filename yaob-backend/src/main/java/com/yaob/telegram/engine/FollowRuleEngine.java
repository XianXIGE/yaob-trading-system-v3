package com.yaob.telegram.engine;

import java.math.BigDecimal;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * D6 风控闸口引擎。
 *
 * <p>按 R1 → R11 顺序短路校验，任一闸口失败立即返回，不执行后续检查。
 * 引擎只依赖 {@link RuleContext}、{@link CircuitBreakerPort} 与内存幂等预检器，
 * 不依赖数据库实体，可独立单测。
 */
@Component
public class FollowRuleEngine {

    public static final String R1_SUBSCRIPTION = "R1_SUBSCRIPTION";
    public static final String R2_SNAPSHOT = "R2_SNAPSHOT";
    public static final String R3_IDEMPOTENCY = "R3_IDEMPOTENCY";
    public static final String R4_CIRCUIT_BREAKER = "R4_CIRCUIT_BREAKER";
    public static final String R5_MAX_POSITIONS = "R5_MAX_POSITIONS";
    public static final String R6_FOLLOW_PCT = "R6_FOLLOW_PCT";
    public static final String R7_LEVERAGE = "R7_LEVERAGE";
    public static final String R8_SYMBOL = "R8_SYMBOL";
    public static final String R9_BALANCE = "R9_BALANCE";
    public static final String R10_COOLDOWN = "R10_COOLDOWN";
    public static final String R11_ACTION = "R11_ACTION";

    private static final String PARSED = "PARSED";
    private static final IdempotencyGuard DEFAULT_GUARD = new IdempotencyGuard();

    private final IdempotencyGuard idempotencyGuard;

    /** Spring 注入通道。 */
    @Autowired
    public FollowRuleEngine(IdempotencyGuard idempotencyGuard) {
        this.idempotencyGuard = idempotencyGuard == null ? DEFAULT_GUARD : idempotencyGuard;
    }

    /** 无参构造复用进程级默认幂等预检器，便于 DRY 与测试。 */
    public FollowRuleEngine() {
        this(DEFAULT_GUARD);
    }

    public IdempotencyGuard getIdempotencyGuard() {
        return idempotencyGuard;
    }

    /**
     * 依次执行 11 项风控闸口。
     *
     * @param ctx 本次差异动作的上下文
     * @param cb  熔断端口；为 {@code null} 时按熔断拒绝处理
     * @return 通过或首个拒绝结果
     */
    public ValidationResult evaluate(RuleContext ctx, CircuitBreakerPort cb) {
        if (ctx == null) {
            return ValidationResult.reject(R1_SUBSCRIPTION, "RuleContext is null");
        }

        // R1 订阅与资格
        if (!ctx.isSourceEnabled()) {
            return ValidationResult.reject(R1_SUBSCRIPTION, "signal source disabled");
        }
        if (!ctx.isVipValid()) {
            return ValidationResult.reject(R1_SUBSCRIPTION, "VIP invalid or expired");
        }
        if (ctx.isSourcePaused()) {
            return ValidationResult.reject(R1_SUBSCRIPTION, "signal source paused");
        }

        // R2 快照有效性
        if (!isParsed(ctx.getParseStatus())) {
            return ValidationResult.reject(R2_SNAPSHOT, "snapshot parse status invalid: " + ctx.getParseStatus());
        }
        if (!ctx.isCurrentSnapshotValid()) {
            return ValidationResult.reject(R2_SNAPSHOT, "current snapshot invalid");
        }

        // R3 幂等预检：已占用则直接拒绝；本轮通过后占用（避免前置闸口失败时污染幂等键）
        String idemKey = ctx.getIdemKey();
        boolean needClaim = idemKey != null && !idemKey.isBlank();
        if (needClaim && idempotencyGuard.isClaimed(idemKey)) {
            return ValidationResult.reject(R3_IDEMPOTENCY, "duplicate idempotency key: " + idemKey);
        }

        // R4 熔断
        if (cb == null) {
            return ValidationResult.reject(R4_CIRCUIT_BREAKER, "circuit breaker unavailable");
        }
        if (!cb.allowTrade(ctx.getUserId())) {
            String reason = cb.lastReason();
            return ValidationResult.reject(R4_CIRCUIT_BREAKER,
                    reason == null || reason.isBlank() ? "circuit breaker open" : reason);
        }

        // R5 最大持仓数
        if (ctx.getMaxPositions() <= 0 || ctx.getCurrentFollowPositions() >= ctx.getMaxPositions()) {
            return ValidationResult.reject(R5_MAX_POSITIONS, "max positions reached: "
                    + ctx.getCurrentFollowPositions() + "/" + ctx.getMaxPositions());
        }

        // R6 跟单比例
        BigDecimal followPct = ctx.getFollowPct();
        BigDecimal followPctMax = ctx.getFollowPctMax();
        if (followPct == null || followPctMax == null || followPctMax.compareTo(BigDecimal.ZERO) <= 0
                || followPct.compareTo(BigDecimal.ZERO) <= 0 || followPct.compareTo(followPctMax) > 0) {
            return ValidationResult.reject(R6_FOLLOW_PCT, "follow pct invalid: " + followPct
                    + ", max=" + followPctMax);
        }

        // R7 杠杆
        if (ctx.getMaxLeverage() <= 0 || ctx.getLeverage() <= 0 || ctx.getLeverage() > ctx.getMaxLeverage()) {
            return ValidationResult.reject(R7_LEVERAGE, "leverage invalid: " + ctx.getLeverage()
                    + ", max=" + ctx.getMaxLeverage());
        }

        // R8 交易对白名单
        if (!ctx.isSymbolAllowed()) {
            return ValidationResult.reject(R8_SYMBOL, "symbol not allowed: " + ctx.getSymbol());
        }

        // R9 余额
        if (!ctx.isBalanceEnough()) {
            return ValidationResult.reject(R9_BALANCE, "insufficient balance");
        }

        // R10 冷却窗口
        if (!ctx.isCooldownOk()) {
            return ValidationResult.reject(R10_COOLDOWN, "cooldown active");
        }

        // R11 动作权限
        ValidationResult actionResult = checkAction(ctx);
        if (!actionResult.isOk()) {
            return actionResult;
        }

        if (needClaim && !idempotencyGuard.tryClaim(idemKey)) {
            return ValidationResult.reject(R3_IDEMPOTENCY, "duplicate idempotency key: " + idemKey);
        }
        return ValidationResult.ok();
    }

    private ValidationResult checkAction(RuleContext ctx) {
        String raw = ctx.getAction();
        if (raw == null || raw.isBlank()) {
            return ValidationResult.reject(R11_ACTION, "action is blank");
        }
        String action = raw.trim().toUpperCase(Locale.ROOT);
        return switch (action) {
            case "OPEN" -> ctx.isAllowOpen()
                    ? ValidationResult.ok()
                    : ValidationResult.reject(R11_ACTION, "OPEN not allowed");
            case "CLOSE" -> ctx.isAllowClose()
                    ? ValidationResult.ok()
                    : ValidationResult.reject(R11_ACTION, "CLOSE not allowed");
            case "CLOSE_ALL" -> ctx.isAllowClose()
                    ? ValidationResult.ok()
                    : ValidationResult.reject(R11_ACTION, "CLOSE_ALL not allowed");
            case "REVERSE" -> ctx.isAllowReverse()
                    ? ValidationResult.ok()
                    : ValidationResult.reject(R11_ACTION, "REVERSE not allowed");
            // 无交易动作的占位状态直接放行，由执行层决定不下单
            case "HOLD", "NONE", "SKIP" -> ValidationResult.ok();
            default -> ValidationResult.reject(R11_ACTION, "unknown action: " + raw);
        };
    }

    private boolean isParsed(String parseStatus) {
        return parseStatus != null && PARSED.equalsIgnoreCase(parseStatus.trim());
    }
}
