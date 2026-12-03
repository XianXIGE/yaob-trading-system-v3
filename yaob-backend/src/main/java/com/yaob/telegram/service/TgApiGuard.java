package com.yaob.telegram.service;

import com.yaob.common.BusinessException;
import com.yaob.entity.User;
import com.yaob.service.UserService;
import com.yaob.telegram.config.TgProperties;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/**
 * 跟单 API 统一鉴权与开关检查。
 *
 * <p>沿用现有 Session + UserService，不另起权限体系；写接口由 WebConfig 的
 * Auth + CSRF 拦截器覆盖，这里补管理员/VIP/模块开关三层。
 */
@Component
public class TgApiGuard {

    private final TgProperties properties;
    private final UserService userService;

    public TgApiGuard(TgProperties properties, UserService userService) {
        this.properties = properties;
        this.userService = userService;
    }

    /** 模块总开关；tg.enabled=false 时所有跟单 API 不可用 */
    public void requireEnabled() {
        if (!properties.isEnabled()) {
            throw new BusinessException(403, "跟单模块未启用");
        }
    }

    public User requireUser(HttpSession session) {
        User user = userService.getCurrentUser(session);
        if (user == null) {
            throw new BusinessException(401, "未登录");
        }
        return user;
    }

    public User requireAdmin(HttpSession session) {
        User user = requireUser(session);
        if (!userService.isAdmin(user)) {
            throw new BusinessException(403, "无管理权限");
        }
        return user;
    }

    public User requireVip(HttpSession session) {
        User user = requireUser(session);
        userService.checkVip(user);
        return user;
    }

    /** LIVE 二次确认：未显式确认一律降级 DRY，不允许开实盘 */
    public String resolveExecutionMode(String requested, Boolean confirmLive) {
        if ("LIVE".equalsIgnoreCase(requested) && !Boolean.TRUE.equals(confirmLive)) {
            throw new BusinessException(400, "开启实盘需二次确认");
        }
        return "LIVE".equalsIgnoreCase(requested) ? "LIVE" : "DRY";
    }
}
