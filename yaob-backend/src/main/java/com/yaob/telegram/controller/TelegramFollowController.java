package com.yaob.telegram.controller;

import com.yaob.common.BusinessException;
import com.yaob.common.Result;
import com.yaob.entity.User;
import com.yaob.telegram.dto.TgFollowRequest;
import com.yaob.telegram.dto.TgSourceRequest;
import com.yaob.telegram.service.TgApiGuard;
import com.yaob.telegram.service.TgConfigService;
import com.yaob.telegram.service.TgQueryService;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 跟单模块 REST API。业务全在 Service；这里只做鉴权、参数校验与 Result 包装。
 * Auth + CSRF 由 WebConfig 的 /api/** 拦截器覆盖。
 */
@RestController
@RequestMapping("/api/tg")
public class TelegramFollowController {

    private final TgApiGuard guard;
    private final TgConfigService configService;
    private final TgQueryService queryService;

    public TelegramFollowController(TgApiGuard guard,
                                    TgConfigService configService,
                                    TgQueryService queryService) {
        this.guard = guard;
        this.configService = configService;
        this.queryService = queryService;
    }

    // ---------------- 管理员 ----------------

    @PostMapping("/source")
    public Result<?> saveSource(@Valid @RequestBody TgSourceRequest req, HttpSession session) {
        guard.requireAdmin(session);
        return Result.success(configService.saveSource(req));
    }

    @GetMapping("/source")
    public Result<?> getSources(HttpSession session) {
        guard.requireAdmin(session);
        return Result.success(configService.listSources());
    }

    @PostMapping("/source/test")
    public Result<?> testSource(HttpSession session) {
        guard.requireAdmin(session);
        return Result.success(configService.testSource());
    }

    @PostMapping("/source/pause")
    public Result<?> pauseSource(@RequestBody Map<String, Object> body, HttpSession session) {
        guard.requireAdmin(session);
        Object paused = body.get("paused");
        if (!(paused instanceof Boolean)) {
            throw new BusinessException(400, "paused 必须为布尔值");
        }
        configService.pauseAll((Boolean) paused);
        return Result.success("已更新全局急停状态");
    }

    @GetMapping("/sources")
    public Result<?> listSources(HttpSession session) {
        guard.requireEnabled();
        guard.requireUser(session);
        return Result.success(configService.listSources());
    }

    @GetMapping("/health")
    public Result<?> health(HttpSession session) {
        guard.requireAdmin(session);
        return Result.success(queryService.health());
    }

    // ---------------- 用户 ----------------

    @PostMapping("/follow")
    public Result<?> saveFollow(@Valid @RequestBody TgFollowRequest req, HttpSession session) {
        guard.requireEnabled();
        User user = guard.requireVip(session);
        return Result.success(configService.saveFollow(req, user.getId()));
    }

    @PostMapping("/follow/toggle")
    public Result<?> toggleFollow(@RequestBody Map<String, Object> body, HttpSession session) {
        guard.requireEnabled();
        User user = guard.requireVip(session);
        Object sourceId = body.get("sourceId");
        Object accountName = body.get("accountName");
        Object enabled = body.get("enabled");
        if (!(sourceId instanceof Number) || !(accountName instanceof String) || !(enabled instanceof Boolean)) {
            throw new BusinessException(400, "sourceId/accountName/enabled 参数错误");
        }
        configService.toggleFollow(((Number) sourceId).longValue(), (String) accountName,
                (Boolean) enabled, user.getId());
        return Result.success("已更新订阅状态");
    }

    @GetMapping("/follow")
    public Result<?> listFollow(HttpSession session) {
        guard.requireEnabled();
        User user = guard.requireUser(session);
        return Result.success(configService.listFollow(user.getId()));
    }

    @GetMapping("/snapshots")
    public Result<?> snapshots(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize,
            @RequestParam(required = false) String accountName,
            @RequestParam(required = false) String parseStatus,
            HttpSession session) {
        guard.requireEnabled();
        guard.requireUser(session);
        return Result.success(queryService.listSnapshots(page, pageSize, accountName, parseStatus));
    }

    @GetMapping("/sync-tasks")
    public Result<?> syncTasks(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String symbol,
            HttpSession session) {
        guard.requireEnabled();
        User user = guard.requireUser(session);
        return Result.success(queryService.listSyncTasks(user.getId(), page, pageSize, status, symbol));
    }

    @PostMapping("/sync-tasks/{id}/retry")
    public Result<?> retry(@PathVariable Long id, HttpSession session) {
        guard.requireEnabled();
        guard.requireVip(session);
        throw new BusinessException(400, "人工重试将在 M2 开放");
    }

    @GetMapping("/stats")
    public Result<?> stats(HttpSession session) {
        guard.requireEnabled();
        User user = guard.requireUser(session);
        return Result.success(queryService.stats(user.getId()));
    }
}
