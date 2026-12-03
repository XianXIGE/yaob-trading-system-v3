package com.yaob.telegram.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FollowRuleEngineTest {

    private IdempotencyGuard guard;
    private FollowRuleEngine engine;
    private CircuitBreakerPort allowAll;

    @BeforeEach
    void setUp() {
        guard = new IdempotencyGuard();
        engine = new FollowRuleEngine(guard);
        allowAll = new StubCircuitBreaker();
    }

    private RuleContext validCtx() {
        RuleContext ctx = new RuleContext();
        ctx.setUserId(1001L);
        ctx.setSourceEnabled(true);
        ctx.setVipValid(true);
        ctx.setSourcePaused(false);
        ctx.setParseStatus("PARSED");
        ctx.setCurrentSnapshotValid(true);
        ctx.setCurrentFollowPositions(0);
        ctx.setMaxPositions(20);
        ctx.setFollowPct(new BigDecimal("30"));
        ctx.setFollowPctMax(new BigDecimal("50"));
        ctx.setLeverage(2);
        ctx.setMaxLeverage(5);
        ctx.setSymbolAllowed(true);
        ctx.setBalanceEnough(true);
        ctx.setCooldownOk(true);
        ctx.setAllowOpen(true);
        ctx.setAllowClose(true);
        ctx.setAllowReverse(true);
        ctx.setAction("OPEN");
        ctx.setSnapshotId(9001L);
        ctx.setSymbol("BTCUSDT");
        return ctx;
    }

    private void assertRejected(ValidationResult result, String expectedRule) {
        assertFalse(result.isOk(), "expected reject by " + expectedRule);
        assertEquals(expectedRule, result.getRejectRule());
        assertTrue(result.getRejectReason() != null && !result.getRejectReason().isBlank());
    }

    @Test
    void allRulesPass() {
        ValidationResult result = engine.evaluate(validCtx(), allowAll);
        assertTrue(result.isOk());
        assertNull(result.getRejectRule());
        assertNull(result.getRejectReason());
    }

    @Test
    void r1SourceDisabled() {
        RuleContext ctx = validCtx();
        ctx.setSourceEnabled(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R1_SUBSCRIPTION);
    }

    @Test
    void r1VipInvalid() {
        RuleContext ctx = validCtx();
        ctx.setVipValid(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R1_SUBSCRIPTION);
    }

    @Test
    void r1SourcePaused() {
        RuleContext ctx = validCtx();
        ctx.setSourcePaused(true);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R1_SUBSCRIPTION);
    }

    @Test
    void r2ParseStatusInvalid() {
        RuleContext ctx = validCtx();
        ctx.setParseStatus("STALE");
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R2_SNAPSHOT);
    }

    @Test
    void r2CurrentSnapshotInvalid() {
        RuleContext ctx = validCtx();
        ctx.setCurrentSnapshotValid(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R2_SNAPSHOT);
    }

    @Test
    void r3DuplicateIdempotencyKey() {
        RuleContext first = validCtx();
        first.setIdemKey("idem-key-1");
        assertTrue(engine.evaluate(first, allowAll).isOk());
        assertEquals(1, guard.size());

        RuleContext second = validCtx();
        second.setIdemKey("idem-key-1");
        assertRejected(engine.evaluate(second, allowAll), FollowRuleEngine.R3_IDEMPOTENCY);
        assertEquals(1, guard.size());
    }

    @Test
    void r4CircuitBreakerOpen() {
        CircuitBreakerPort rejecting = new CircuitBreakerPort() {
            @Override
            public boolean allowTrade(Long userId) {
                return false;
            }

            @Override
            public String lastReason() {
                return "daily loss limit hit";
            }
        };
        ValidationResult result = engine.evaluate(validCtx(), rejecting);
        assertRejected(result, FollowRuleEngine.R4_CIRCUIT_BREAKER);
        assertTrue(result.getRejectReason().contains("daily loss limit hit"));
    }

    @Test
    void r4CircuitBreakerMissing() {
        assertRejected(engine.evaluate(validCtx(), null), FollowRuleEngine.R4_CIRCUIT_BREAKER);
    }

    @Test
    void r5MaxPositionsReached() {
        RuleContext ctx = validCtx();
        ctx.setCurrentFollowPositions(ctx.getMaxPositions());
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R5_MAX_POSITIONS);
    }

    @Test
    void r6FollowPctExceeded() {
        RuleContext ctx = validCtx();
        ctx.setFollowPct(new BigDecimal("60"));
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R6_FOLLOW_PCT);
    }

    @Test
    void r7LeverageExceeded() {
        RuleContext ctx = validCtx();
        ctx.setLeverage(ctx.getMaxLeverage() + 1);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R7_LEVERAGE);
    }

    @Test
    void r8SymbolNotAllowed() {
        RuleContext ctx = validCtx();
        ctx.setSymbolAllowed(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R8_SYMBOL);
    }

    @Test
    void r9BalanceNotEnough() {
        RuleContext ctx = validCtx();
        ctx.setBalanceEnough(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R9_BALANCE);
    }

    @Test
    void r10CooldownActive() {
        RuleContext ctx = validCtx();
        ctx.setCooldownOk(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R10_COOLDOWN);
    }

    @Test
    void r11OpenNotAllowed() {
        RuleContext ctx = validCtx();
        ctx.setAllowOpen(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R11_ACTION);
    }

    @Test
    void r11CloseNotAllowed() {
        RuleContext ctx = validCtx();
        ctx.setAction("CLOSE");
        ctx.setAllowClose(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R11_ACTION);
    }

    @Test
    void r11CloseAllNotAllowed() {
        RuleContext ctx = validCtx();
        ctx.setAction("CLOSE_ALL");
        ctx.setAllowClose(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R11_ACTION);
    }

    @Test
    void r11CloseAllAllowed() {
        RuleContext ctx = validCtx();
        ctx.setAction("CLOSE_ALL");
        assertTrue(engine.evaluate(ctx, allowAll).isOk());
    }

    @Test
    void r11HoldPasses() {
        RuleContext ctx = validCtx();
        ctx.setAction("HOLD");
        assertTrue(engine.evaluate(ctx, allowAll).isOk());
    }

    @Test
    void r11ReverseNotAllowed() {
        RuleContext ctx = validCtx();
        ctx.setAction("REVERSE");
        ctx.setAllowReverse(false);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R11_ACTION);
    }

    @Test
    void r11UnknownAction() {
        RuleContext ctx = validCtx();
        ctx.setAction("WAIT");
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R11_ACTION);
    }

    @Test
    void shortCircuitOrder() {
        RuleContext ctx = validCtx();
        ctx.setIdemKey("short-circuit-key");
        guard.tryClaim("short-circuit-key");
        ctx.setSourceEnabled(false);
        ctx.setParseStatus("STALE");
        ctx.setCurrentFollowPositions(ctx.getMaxPositions());
        ctx.setFollowPct(new BigDecimal("99"));
        ctx.setLeverage(99);
        ctx.setSymbolAllowed(false);
        ctx.setBalanceEnough(false);
        ctx.setCooldownOk(false);
        ctx.setAllowOpen(false);

        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R1_SUBSCRIPTION);

        ctx.setSourceEnabled(true);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R2_SNAPSHOT);

        ctx.setParseStatus("PARSED");
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R3_IDEMPOTENCY);

        ctx.setIdemKey(null);
        CircuitBreakerPort rejecting = ignored -> false;
        assertRejected(engine.evaluate(ctx, rejecting), FollowRuleEngine.R4_CIRCUIT_BREAKER);

        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R5_MAX_POSITIONS);

        ctx.setCurrentFollowPositions(0);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R6_FOLLOW_PCT);

        ctx.setFollowPct(new BigDecimal("30"));
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R7_LEVERAGE);

        ctx.setLeverage(2);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R8_SYMBOL);

        ctx.setSymbolAllowed(true);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R9_BALANCE);

        ctx.setBalanceEnough(true);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R10_COOLDOWN);

        ctx.setCooldownOk(true);
        assertRejected(engine.evaluate(ctx, allowAll), FollowRuleEngine.R11_ACTION);

        ctx.setAllowOpen(true);
        assertTrue(engine.evaluate(ctx, allowAll).isOk());
    }
}
