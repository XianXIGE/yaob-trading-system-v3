package com.yaob.telegram.security;

import com.yaob.entity.OpenPosition;
import com.yaob.entity.User;
import com.yaob.mapper.OpenPositionMapper;
import com.yaob.service.UserService;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.diff.SyncAction;
import com.yaob.telegram.engine.CircuitBreakerPort;
import com.yaob.telegram.engine.FollowRuleEngine;
import com.yaob.telegram.engine.RuleContext;
import com.yaob.telegram.engine.ValidationResult;
import com.yaob.telegram.entity.TgFollowConfig;
import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.entity.TgSyncTask;
import com.yaob.telegram.mapper.TgFollowConfigMapper;
import com.yaob.telegram.mapper.TgSyncTaskMapper;
import com.yaob.telegram.parser.ParseStatus;
import com.yaob.telegram.parser.ParsedPosition;
import com.yaob.telegram.parser.ParsedSnapshot;
import com.yaob.telegram.service.SignalExecutionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * D11 安全测试：执行层不得真实下单、不得误平策略仓、闸口拒绝与幂等。
 */
class SignalExecutionSecurityTest {

    private TgFollowConfigMapper followMapper;
    private TgSyncTaskMapper taskMapper;
    private OpenPositionMapper openPositionMapper;
    private FollowRuleEngine ruleEngine;
    private CircuitBreakerPort circuitBreaker;
    private UserService userService;
    private TgProperties properties;
    private SignalExecutionService service;

    private TgSignalSource source;
    private TgFollowConfig cfg;
    private User user;
    private ParsedSnapshot snapshot;

    @BeforeEach
    void setUp() {
        followMapper = mock(TgFollowConfigMapper.class);
        taskMapper = mock(TgSyncTaskMapper.class);
        openPositionMapper = mock(OpenPositionMapper.class);
        ruleEngine = mock(FollowRuleEngine.class);
        circuitBreaker = mock(CircuitBreakerPort.class);
        userService = mock(UserService.class);
        properties = new TgProperties();

        service = new SignalExecutionService(followMapper, taskMapper, openPositionMapper,
                ruleEngine, circuitBreaker, userService, properties);

        source = new TgSignalSource();
        source.setId(1L);
        source.setPaused(false);

        cfg = new TgFollowConfig();
        cfg.setId(10L);
        cfg.setUserId(100L);
        cfg.setSourceId(1L);
        cfg.setAccountName("熬鹰");
        cfg.setEnabled(true);
        cfg.setFollowPct(new BigDecimal("5"));
        cfg.setLeverage(2);
        cfg.setMaxPositions(3);
        cfg.setAllowOpen(true);
        cfg.setAllowClose(true);
        cfg.setAllowReverse(true);
        cfg.setCooldownSec(0);
        cfg.setExecutionMode("DRY");

        user = new User();
        user.setId(100L);

        ParsedPosition p = new ParsedPosition("ANTUSDT", "SHORT", new BigDecimal("8095.24"),
                new BigDecimal("109.63"), new BigDecimal("112.57"), 2, "cross");
        snapshot = new ParsedSnapshot(ParseStatus.PARSED, null, "熬鹰", 1,
                LocalDateTime.now(), Collections.singletonList(p));

        when(followMapper.findEnabledBySourceId(1L)).thenReturn(Collections.singletonList(cfg));
        when(userService.findById(100L)).thenReturn(user);
        when(userService.isVip(user)).thenReturn(true);
        when(circuitBreaker.allowTrade(100L)).thenReturn(true);
        when(ruleEngine.evaluate(any(RuleContext.class), any(CircuitBreakerPort.class)))
                .thenReturn(ValidationResult.ok());
        when(openPositionMapper.findOpenByUserIdAndSource(100L, SignalExecutionService.SOURCE_TG))
                .thenReturn(Collections.emptyList());
    }

    private List<TgSyncTask> capturedTasks() {
        ArgumentCaptor<TgSyncTask> captor = ArgumentCaptor.forClass(TgSyncTask.class);
        verify(taskMapper, atLeastOnce()).insert(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void dryRunNeverPlacesRealOrder() {
        service.handle(snapshot, source, 500L);
        List<TgSyncTask> tasks = capturedTasks();
        assertEquals(1, tasks.size());
        assertEquals("DRY_RUN", tasks.get(0).getStatus());
        assertNull(tasks.get(0).getExchangeOrderId(), "DRY 分支不得写真实订单号");
        assertNotNull(tasks.get(0).getPlanQty());
    }

    @Test
    void liveModeIsUnreachableAndRecordsFailure() {
        cfg.setExecutionMode("LIVE");
        service.handle(snapshot, source, 500L);
        List<TgSyncTask> tasks = capturedTasks();
        assertEquals(1, tasks.size());
        assertEquals("FAILED", tasks.get(0).getStatus());
        assertEquals("LIVE_NOT_READY", tasks.get(0).getRejectRule());
        assertNull(tasks.get(0).getExchangeOrderId(), "M1 LIVE 分支不得产生真实订单");
    }

    @Test
    void onlyTouchesTelegramFollowPositions() {
        OpenPosition strategy = new OpenPosition();
        strategy.setUserId(100L);
        strategy.setSymbol("BTCUSDT");
        strategy.setDirection("LONG");
        strategy.setQty(BigDecimal.ONE);
        strategy.setStatus("OPEN");
        OpenPosition follow = new OpenPosition();
        follow.setUserId(100L);
        follow.setSymbol("ANTUSDT");
        follow.setDirection("SHORT");
        follow.setQty(new BigDecimal("100"));
        follow.setStatus("OPEN");

        when(openPositionMapper.findOpenByUserIdAndSource(100L, SignalExecutionService.SOURCE_TG))
                .thenReturn(Arrays.asList(strategy, follow));

        service.handle(snapshot, source, 500L);

        verify(openPositionMapper).findOpenByUserIdAndSource(100L, "TELEGRAM_FOLLOW");
        verify(openPositionMapper, never()).findOpenByUserIdAndSymbol(anyLong(), anyString());
    }

    @Test
    void nonVipUserIsSkipped() {
        when(userService.isVip(user)).thenReturn(false);
        service.handle(snapshot, source, 500L);
        verify(taskMapper, never()).insert(any(TgSyncTask.class));
    }

    @Test
    void unparsableSnapshotIsIgnored() {
        ParsedSnapshot bad = new ParsedSnapshot(ParseStatus.PARSE_INCOMPLETE, "partial", "熬鹰", 1,
                LocalDateTime.now(), Collections.emptyList());
        service.handle(bad, source, 500L);
        verify(taskMapper, never()).insert(any(TgSyncTask.class));
    }

    @Test
    void gateRejectionRecordsReasonWithoutOrder() {
        when(ruleEngine.evaluate(any(RuleContext.class), any(CircuitBreakerPort.class)))
                .thenReturn(ValidationResult.reject(FollowRuleEngine.R4_CIRCUIT_BREAKER, "circuit breaker open"));
        service.handle(snapshot, source, 500L);
        List<TgSyncTask> tasks = capturedTasks();
        assertEquals(1, tasks.size());
        assertEquals("REJECTED", tasks.get(0).getStatus());
        assertEquals(FollowRuleEngine.R4_CIRCUIT_BREAKER, tasks.get(0).getRejectRule());
        assertNull(tasks.get(0).getExchangeOrderId());
    }

    @Test
    void duplicateKeyIsSwallowedForIdempotency() {
        org.springframework.dao.DuplicateKeyException dup =
                new org.springframework.dao.DuplicateKeyException("uk_idem");
        doThrow(dup).when(taskMapper).insert(any(TgSyncTask.class));
        assertDoesNotThrow(() -> service.handle(snapshot, source, 500L));
    }

    @Test
    void staleAndIgnoredSnapshotDoNotExecute() {
        service.handle(ParsedSnapshot.ignored("not snapshot"), source, 500L);
        service.handle(ParsedSnapshot.stale("expired", "熬鹰", 1, LocalDateTime.now().minusHours(1),
                Collections.singletonList(new ParsedPosition("ANTUSDT", "SHORT", BigDecimal.ONE,
                        BigDecimal.ONE, BigDecimal.ONE, 2, "cross"))), source, 500L);
        verify(taskMapper, never()).insert(any(TgSyncTask.class));
    }

    @Test
    void followPctIsRecomputedNotCopiedFromMaster() {
        service.handle(snapshot, source, 500L);
        TgSyncTask task = capturedTasks().get(0);
        assertNotEquals(new BigDecimal("8095.24"), task.getPlanQty(), "不得照搬主账号持仓量");
        assertTrue(task.getPlanQty().compareTo(BigDecimal.ONE) > 0);
    }
}
