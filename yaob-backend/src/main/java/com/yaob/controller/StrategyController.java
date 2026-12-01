package com.yaob.controller;

import com.yaob.common.BusinessException;
import com.yaob.common.Result;
import com.yaob.dto.ToggleStrategyRequest;
import com.yaob.entity.User;
import com.yaob.service.StrategyService;
import com.yaob.service.UserService;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class StrategyController {

    @Autowired
    private StrategyService strategyService;
    @Autowired
    private UserService userService;

    @GetMapping("/get_strategy_params")
    public Result<Map<String, Map<String, Object>>> getStrategyParams(HttpSession session) {
        User user = userService.getCurrentUser(session);
        if (user == null) throw new BusinessException(401, "未登录");
        Map<String, Map<String, Object>> params = strategyService.getStrategyParams(user.getId());
        return Result.success(params);
    }

    /**
     * 参数元数据（min/max/step/unit/label/hint）。
     * 前端据此渲染输入控件，避免 min 取不到值导致实际为 -Infinity、任何数都能填。
     */
    @GetMapping("/param_schema")
    public Result<Map<String, Map<String, Object>>> paramSchema() {
        return Result.success(strategyService.getParamSchema());
    }

    /**
     * 参数体检：对库里现有参数跑一遍校验，只读不改。
     * 把历史脏数据（E 的 sl=-86、C 的 drop=96、A 的 tp=800 等）一次性暴露给用户。
     */
    @GetMapping("/param_check")
    public Result<Map<String, Object>> paramCheck(HttpSession session) {
        User user = userService.getCurrentUser(session);
        if (user == null) throw new BusinessException(401, "未登录");
        return Result.success(strategyService.checkAllParams(user.getId()));
    }

    /**
     * 保存前预演校验：只读不写库。
     * 返回 errors（必须修正，阻断保存）与 warnings（极端值，前端弹二次确认后可继续）。
     */
    @PostMapping("/param_validate")
    public Result<Map<String, Object>> paramValidate(@RequestBody Map<String, Object> body, HttpSession session) {
        User user = userService.getCurrentUser(session);
        if (user == null) throw new BusinessException(401, "未登录");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> params = (Map<String, Map<String, Object>>) body.get("strategy_params");
        return Result.success(strategyService.validateParams(user.getId(), params));
    }

    @PostMapping("/save_strategy_params")
    public Result<Void> saveStrategyParams(@RequestBody Map<String, Object> body, HttpSession session,
                                          jakarta.servlet.http.HttpServletRequest request) {
        User user = userService.getCurrentUser(session);
        if (user == null) throw new BusinessException(401, "未登录");
        userService.checkVip(user);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> params = (Map<String, Map<String, Object>>) body.get("strategy_params");
        if (params == null) throw new BusinessException("参数格式错误");
        strategyService.saveStrategyParams(user.getId(), params, clientIp(request));
        return Result.success();
    }

    /**
     * 取真实客户端 IP。服务前面有 Nginx 反代，remoteAddr 会是 127.0.0.1，
     * 因此优先取 X-Forwarded-For 的第一段（最左侧为原始客户端）。
     */
    private String clientIp(jakarta.servlet.http.HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        String real = request.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) return real.trim();
        return request.getRemoteAddr();
    }

    @PostMapping("/toggle_strategy")
    public Result<Map<String, Object>> toggleStrategy(@Valid @RequestBody ToggleStrategyRequest req, HttpSession session) {
        User user = userService.getCurrentUser(session);
        if (user == null) throw new BusinessException(401, "未登录");
        userService.checkVip(user);
        String strategy = req.getStrategy();
        strategyService.toggleStrategy(user.getId(), strategy);
        Map<String, Boolean> states = strategyService.getStrategyStates(user.getId());
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("strategy", strategy.toUpperCase());
        data.put("enabled", states.get(strategy.toUpperCase()));
        return Result.success(data);
    }

    @PostMapping("/add_strategy")
    public Result<Void> addStrategy(@RequestBody Map<String, Object> body, HttpSession session) {
        User user = userService.getCurrentUser(session);
        if (user == null) throw new BusinessException(401, "未登录");
        userService.checkVip(user);
        String strategy = (String) body.get("strategy");
        if (strategy == null || strategy.isBlank()) throw new BusinessException("策略不能为空");
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) body.get("params");
        String type = (String) body.get("type");
        String description = (String) body.get("description");
        strategyService.addStrategy(user.getId(), strategy, params, type, description);
        return Result.success("策略已添加", null);
    }

    @DeleteMapping("/delete_strategy")
    public Result<Void> deleteStrategy(@RequestParam String strategy, HttpSession session) {
        User user = userService.getCurrentUser(session);
        if (user == null) throw new BusinessException(401, "未登录");
        userService.checkVip(user);
        strategyService.deleteStrategy(user.getId(), strategy.toUpperCase());
        return Result.success("策略已删除", null);
    }
}
