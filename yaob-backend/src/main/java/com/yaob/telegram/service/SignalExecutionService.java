package com.yaob.telegram.service;

import com.yaob.entity.OpenPosition;
import com.yaob.entity.User;
import com.yaob.mapper.OpenPositionMapper;
import com.yaob.service.UserService;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.diff.CurrentPosition;
import com.yaob.telegram.diff.DiffEngine;
import com.yaob.telegram.diff.SyncAction;
import com.yaob.telegram.engine.CircuitBreakerPort;
import com.yaob.telegram.engine.FollowRuleEngine;
import com.yaob.telegram.engine.RuleContext;
import com.yaob.telegram.engine.TgPositionSizing;
import com.yaob.telegram.engine.ValidationResult;
import com.yaob.telegram.entity.TgFollowConfig;
import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.entity.TgSyncTask;
import com.yaob.telegram.mapper.TgFollowConfigMapper;
import com.yaob.telegram.mapper.TgSyncTaskMapper;
import com.yaob.telegram.parser.ParsedSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * D7 执行层：快照 → 差异动作 → 11 项闸口 → DRY 记录。
 *
 * <p>安全约束：
 * <ul>
 *   <li>当前持仓只查 {@code source=TELEGRAM_FOLLOW}，绝不误平策略 A–H 或手动仓；</li>
 *   <li>M1 全程 DRY：LIVE 分支只写 FAILED 记录，不发起任何真实下单；</li>
 *   <li>幂等由 DB 唯一键 {@code uk_idem} 兜底，重复键直接忽略。</li>
 * </ul>
 */
@Slf4j
@Component
public class SignalExecutionService implements SnapshotHandler {

    /** 与 migration_v3.14 中 open_positions.source 取值一致 */
    public static final String SOURCE_TG = "TELEGRAM_FOLLOW";

    private final TgFollowConfigMapper followMapper;
    private final TgSyncTaskMapper taskMapper;
    private final OpenPositionMapper openPositionMapper;
    private final FollowRuleEngine ruleEngine;
    private final CircuitBreakerPort circuitBreaker;
    private final UserService userService;
    private final TgProperties properties;

    public SignalExecutionService(TgFollowConfigMapper followMapper,
                                  TgSyncTaskMapper taskMapper,
                                  OpenPositionMapper openPositionMapper,
                                  FollowRuleEngine ruleEngine,
                                  CircuitBreakerPort circuitBreaker,
                                  UserService userService,
                                  TgProperties properties) {
        this.followMapper = followMapper;
        this.taskMapper = taskMapper;
        this.openPositionMapper = openPositionMapper;
        this.ruleEngine = ruleEngine;
        this.circuitBreaker = circuitBreaker;
        this.userService = userService;
        this.properties = properties;
    }

    @Override
    public void handle(ParsedSnapshot snapshot, TgSignalSource source, Long snapshotId) {
        if (snapshot == null || !snapshot.isExecutable() || source == null || snapshotId == null) {
            return;
        }
        List<TgFollowConfig> configs = followMapper.findEnabledBySourceId(source.getId());
        if (configs == null || configs.isEmpty()) {
            return;
        }
        for (TgFollowConfig cfg : configs) {
            try {
                processUser(snapshot, source, snapshotId, cfg);
            } catch (Exception e) {
                // 单用户失败不影响其他跟随者
                log.error("[tg-follow] userId={} 快照 {} 处理失败", cfg.getUserId(), snapshotId, e);
            }
        }
    }

    private void processUser(ParsedSnapshot snapshot, TgSignalSource source,
                             Long snapshotId, TgFollowConfig cfg) {
        User user = userService.findById(cfg.getUserId());
        if (user == null || !userService.isVip(user)) {
            return;
        }

        // 关键：只读跟单仓，策略 A–H / 手动仓不进入差异计算
        List<OpenPosition> opens = openPositionMapper.findOpenByUserIdAndSource(user.getId(), SOURCE_TG);
        List<CurrentPosition> current = new ArrayList<CurrentPosition>();
        if (opens != null) {
            for (OpenPosition p : opens) {
                if (p != null && "OPEN".equalsIgnoreCase(p.getStatus())) {
                    current.add(new CurrentPosition(p.getSymbol(), p.getDirection(), p.getQty(), SOURCE_TG));
                }
            }
        }

        List<SyncAction> actions = DiffEngine.toActions(snapshot, current);
        for (SyncAction action : actions) {
            executeAction(snapshotId, source, cfg, user, action, current.size());
        }

        cfg.setLastSyncAt(LocalDateTime.now());
        followMapper.updateById(cfg);
    }

    private void executeAction(Long snapshotId, TgSignalSource source, TgFollowConfig cfg,
                               User user, SyncAction action, int currentCount) {
        RuleContext ctx = buildContext(snapshotId, source, cfg, user, action, currentCount);
        ValidationResult validation = ruleEngine.evaluate(ctx, circuitBreaker);
        if (!validation.isOk()) {
            record(snapshotId, cfg, user.getId(), action, "REJECTED", null,
                    validation.getRejectRule(), validation.getRejectReason());
            return;
        }

        String actionType = action.getAction();
        if (DiffEngine.ACTION_HOLD.equals(actionType)) {
            // 同向不动，只留痕不下单
            record(snapshotId, cfg, user.getId(), action, "HOLD", null, null, action.getReason());
            return;
        }

        String mode = cfg.getExecutionMode() == null ? "DRY" : cfg.getExecutionMode();
        if ("LIVE".equalsIgnoreCase(mode)) {
            // M1 全程 DRY；LIVE 代码路径存在但不可达，等 M0 验收签字后放开
            record(snapshotId, cfg, user.getId(), action, "FAILED", null,
                    "LIVE_NOT_READY", "实盘需 M0 安全前置验收签字后开启");
            return;
        }

        int leverage = action.getLeverage() != null ? action.getLeverage() : cfg.getLeverage();
        BigDecimal planQty = TgPositionSizing.planQty(TgPositionSizing.DRY_EQUITY,
                cfg.getFollowPct(), leverage, action.getCurrentPrice());
        record(snapshotId, cfg, user.getId(), action, "DRY_RUN", planQty, null, action.getReason());
    }

    private RuleContext buildContext(Long snapshotId, TgSignalSource source, TgFollowConfig cfg,
                                     User user, SyncAction action, int currentCount) {
        RuleContext ctx = new RuleContext();
        ctx.setUserId(user.getId());
        ctx.setSourceEnabled(Boolean.TRUE.equals(cfg.getEnabled()));
        ctx.setVipValid(userService.isVip(user));
        ctx.setSourcePaused(Boolean.TRUE.equals(source.getPaused()));
        ctx.setParseStatus("PARSED");
        ctx.setCurrentSnapshotValid(true);

        // R5 只约束新开仓：平仓/反转/持有不应被持仓上限拒绝
        ctx.setCurrentFollowPositions(DiffEngine.ACTION_OPEN.equals(action.getAction()) ? currentCount : 0);
        int cfgMax = cfg.getMaxPositions() == null ? properties.getMaxPositions() : cfg.getMaxPositions();
        ctx.setMaxPositions(Math.min(cfgMax, properties.getMaxPositions()));

        BigDecimal pct = cfg.getFollowPct() == null ? properties.getFollowPctDefault() : cfg.getFollowPct();
        ctx.setFollowPct(pct);
        ctx.setFollowPctMax(pct.min(properties.getFollowPctMax()));

        int leverage = action.getLeverage() != null ? action.getLeverage() : cfg.getLeverage();
        ctx.setLeverage(leverage);
        ctx.setMaxLeverage(cfg.getLeverage());

        // MVP：标的/余额校验待接 exchangeInfo + fapi.account；DRY 阶段恒放行
        ctx.setSymbolAllowed(true);
        ctx.setBalanceEnough(true);
        ctx.setCooldownOk(isCooldownOk(cfg));

        ctx.setAction(action.getAction());
        ctx.setAllowOpen(Boolean.TRUE.equals(cfg.getAllowOpen()));
        ctx.setAllowClose(Boolean.TRUE.equals(cfg.getAllowClose()));
        ctx.setAllowReverse(Boolean.TRUE.equals(cfg.getAllowReverse()));
        ctx.setSymbol(action.getSymbol());
        ctx.setSnapshotId(snapshotId);
        ctx.setIdemKey(buildIdemKey(snapshotId, user.getId(), action));
        return ctx;
    }

    private boolean isCooldownOk(TgFollowConfig cfg) {
        if (cfg.getLastSyncAt() == null) {
            return true;
        }
        int cooldown = cfg.getCooldownSec() == null ? properties.getCooldownSec() : cfg.getCooldownSec();
        return Duration.between(cfg.getLastSyncAt(), LocalDateTime.now()).getSeconds() >= cooldown;
    }

    private String buildIdemKey(Long snapshotId, Long userId, SyncAction action) {
        return (snapshotId == null ? "none" : snapshotId) + ":" + userId + ":"
                + action.getAction() + ":" + (action.getSymbol() == null ? "ALL" : action.getSymbol());
    }

    private void record(Long snapshotId, TgFollowConfig cfg, Long userId, SyncAction action,
                        String status, BigDecimal planQty, String rejectRule, String rejectReason) {
        TgSyncTask task = new TgSyncTask();
        task.setSnapshotId(snapshotId);
        task.setUserId(userId);
        task.setSourceId(cfg.getSourceId());
        task.setAccountName(cfg.getAccountName());
        task.setAction(action.getAction());
        task.setSymbol(action.getSymbol());
        task.setDirection(action.getDirection());
        task.setPlanQty(planQty);
        task.setLeverage(action.getLeverage());
        task.setStatus(status);
        task.setRejectRule(rejectRule);
        task.setRejectReason(rejectReason);
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException e) {
            log.debug("[tg-follow] 重复动作已忽略 userId={} action={} symbol={}",
                    userId, action.getAction(), action.getSymbol());
        }
    }
}
