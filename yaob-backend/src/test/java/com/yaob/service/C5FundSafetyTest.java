package com.yaob.service;

import com.yaob.dto.LoginRequest;
import com.yaob.dto.RegisterRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** C5 资金正确性四项修复的回归单测。 */
class C5FundSafetyTest {

    @Test
    @DisplayName("C5-1: 注册/登录 DTO 缺字段被 @NotBlank 拦截，完整字段通过")
    void dtoValidationRejectsBlankFields() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            RegisterRequest reg = new RegisterRequest();
            reg.setUsername("   ");
            reg.setPassword("secret123");
            assertFalse(validator.validate(reg).isEmpty(), "空白用户名应校验失败");

            LoginRequest login = new LoginRequest();
            login.setUsername("tester");
            login.setPassword(null);
            assertFalse(validator.validate(login).isEmpty(), "空密码应校验失败");

            RegisterRequest good = new RegisterRequest();
            good.setUsername("tester");
            good.setPassword("secret123");
            assertTrue(validator.validate(good).isEmpty(), "合法注册请求应通过校验");
        }
    }

    @Test
    @DisplayName("C5-2: tp_ratio=800 时涨8%不止盈、涨800%才止盈；sl=-20 时跌20%止损")
    void backtestTakeProfitUsesPercentUnit() {
        double tp = 800, sl = -20;
        assertFalse(BacktestRunner.shouldClosePosition(8.0, tp, sl), "涨8%不得触发 tp=800 止盈(旧口径会误触发)");
        assertFalse(BacktestRunner.shouldClosePosition(799.0, tp, sl), "涨799%仍未达阈值");
        assertTrue(BacktestRunner.shouldClosePosition(800.0, tp, sl), "涨800%应止盈");
        assertFalse(BacktestRunner.shouldClosePosition(-19.0, tp, sl), "跌19%未到止损");
        assertTrue(BacktestRunner.shouldClosePosition(-20.0, tp, sl), "跌20%应止损");
        assertFalse(BacktestRunner.shouldClosePosition(0.0, tp, sl), "无波动不触发");
    }

    @Test
    @DisplayName("C5-3: 单笔风险上限在超大单触发、常规档位不触发")
    void singleRiskCapTriggersOnlyForOversizedOrders() {
        double totalAssets = 100.0; // 总资产1% = 1U
        double capPct = TradeEngineService.USER_RISK_PCT_CAP;
        assertEquals(1.0, TradeEngineService.calcMaxSingleRisk(totalAssets, capPct), 1e-9);
        assertFalse(TradeEngineService.isSingleRiskExceeded(1.0, totalAssets, capPct),
                "5U档位×20%止损=1U，等于上限不拦截");
        assertTrue(TradeEngineService.isSingleRiskExceeded(40.0, totalAssets, capPct),
                "200U档位×20%止损=40U，远超上限必须拦截");

        assertEquals(0.5, TradeEngineService.calcMaxSingleRisk(totalAssets, 0.005), 1e-9,
                "用户风险档位更保守时取较小者");
        assertTrue(TradeEngineService.isSingleRiskExceeded(1.0, totalAssets, 0.005));
        assertEquals(TradeEngineService.MIN_RISK_FLOOR_USDT,
                TradeEngineService.calcMaxSingleRisk(0, capPct), 1e-9, "总资产为0时保留正数下限");
    }

    @Test
    @DisplayName("C5-4: 模拟盘候选按priority降序，选到涨幅最大的候选")
    void simTradeSortSelectsHighestGainCandidate() {
        List<Map<String, Object>> signals = new ArrayList<>();
        signals.add(sig("LOW", 0.01));
        signals.add(sig("HIGH", 0.08));
        signals.add(sig("MID", 0.03));

        signals.sort(SimTradeService.SIGNAL_PRIORITY_DESC);

        assertEquals("HIGH", signals.get(0).get("symbol"), "涨幅最大者应排第一");
        assertEquals("MID", signals.get(1).get("symbol"));
        assertEquals("LOW", signals.get(2).get("symbol"), "涨幅最小者应排最后");
    }

    private static Map<String, Object> sig(String symbol, double priority) {
        Map<String, Object> m = new HashMap<>();
        m.put("symbol", symbol);
        m.put("priority", priority);
        return m;
    }
}
