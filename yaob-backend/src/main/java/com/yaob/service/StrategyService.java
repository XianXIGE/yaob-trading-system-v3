package com.yaob.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yaob.common.BusinessException;
import com.yaob.common.ResultCode;
import com.yaob.entity.StrategyConfig;
import com.yaob.entity.User;
import com.yaob.mapper.StrategyConfigMapper;
import com.yaob.mapper.UserMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.*;

@Slf4j
@Service
public class StrategyService {

    @Autowired
    private StrategyConfigMapper strategyConfigMapper;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private UserMapper userMapper;

    // 策略类型描述
    public static final Map<String, String> STRATEGY_TYPES = new LinkedHashMap<>();
    static {
        STRATEGY_TYPES.put("A", "空");
        STRATEGY_TYPES.put("B", "空");
        STRATEGY_TYPES.put("C", "多");
        STRATEGY_TYPES.put("D", "空");
        STRATEGY_TYPES.put("E", "多");
        STRATEGY_TYPES.put("F", "斐波那契双向");
        STRATEGY_TYPES.put("G", "日内多空三重过滤");
        STRATEGY_TYPES.put("H", "BTC/ETH 4h分水岭双向");
    }

    @SuppressWarnings("unchecked")
    public Map<String, Map<String, Object>> getStrategyParams(Long userId) {
        List<StrategyConfig> configs = strategyConfigMapper.findByUserId(userId);
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        // Use defaults from UserService
        for (String sk : UserService.getDefaultParamsMap().keySet()) {
            result.put(sk.toLowerCase(), new LinkedHashMap<>(UserService.getDefaultParamsMap().get(sk)));
        }
        for (StrategyConfig c : configs) {
            String sk = c.getStrategy().toUpperCase();
            Map<String, Object> target = result.get(sk.toLowerCase());
            if (target == null) {
                target = new LinkedHashMap<>();
                result.put(sk.toLowerCase(), target);
            }
            // 策略元信息（类型/描述）持久化在 strategy_type / description 字段
            if (c.getStrategyType() != null && !c.getStrategyType().isBlank()) {
                target.put("strategy_type", c.getStrategyType());
            }
            if (c.getDescription() != null && !c.getDescription().isBlank()) {
                target.put("description", c.getDescription());
            }
            if (c.getParamsJson() != null && !c.getParamsJson().isBlank()) {
                try {
                    Map<String, Object> params = objectMapper.readValue(c.getParamsJson(),
                            new TypeReference<Map<String, Object>>() {});
                    for (String pk : params.keySet()) {
                        target.put(pk, params.get(pk));
                    }
                } catch (Exception e) {
                    log.warn("解析策略 {} 参数JSON失败: {}", sk, e.getMessage());
                }
            }
            if (c.getTpRatio() != null) target.put("tp_ratio", c.getTpRatio().doubleValue());
            if (c.getSlRatio() != null) target.put("sl_ratio", c.getSlRatio().doubleValue());
        }
        return result;
    }

    /**
     * 保存策略参数。
     *
     * <p>[v3.14 参数防呆] 保存前做强制校验：任一策略参数非法则<b>整体拒绝</b>，
     * 避免「部分策略保存成功、部分失败」造成前后端状态不一致。
     * 校验规则集中在 {@link StrategyParamSchema}，与前端 paramDefs 保持同一套区间。</p>
     *
     * <p>修复前此处无任何校验，sl_ratio=-86 这类值会被原样写库，
     * 到运行时才被 TradeEngineService 静默改成 -2.5，造成界面与执行不一致。</p>
     */
    public void saveStrategyParams(Long userId, Map<String, Map<String, Object>> params) {
        int leverage = resolveLeverage(userId);

        List<String> allErrors = new ArrayList<>();
        List<String> allWarns = new ArrayList<>();
        for (String sk : params.keySet()) {
            StrategyParamSchema.CheckResult r =
                    StrategyParamSchema.validate(sk, params.get(sk), leverage);
            allErrors.addAll(r.errors());
            allWarns.addAll(r.warnings());
        }
        if (!allErrors.isEmpty()) {
            log.warn("[strategy-param] 用户{} 保存被拒绝，共 {} 项问题: {}",
                    userId, allErrors.size(), String.join(" | ", allErrors));
            throw new BusinessException(ResultCode.PARAM_ERROR.getCode(),
                    "参数校验未通过：" + String.join("；", allErrors));
        }
        if (!allWarns.isEmpty()) {
            // 提醒项不阻断保存，但要留痕，便于后续「参数体检」汇总展示
            log.info("[strategy-param] 用户{} 保存存在提醒项: {}", userId, String.join(" | ", allWarns));
        }

        for (String sk : params.keySet()) {
            StrategyConfig config = strategyConfigMapper.findByUserIdAndStrategy(userId, sk.toUpperCase());
            if (config == null) continue;
            Map<String, Object> p = params.get(sk);
            try {
                config.setParamsJson(objectMapper.writeValueAsString(p));
            } catch (Exception e) {
                log.warn("序列化策略 {} 参数失败", sk);
            }
            Object tp = p.get("tp_ratio");
            Object sl = p.get("sl_ratio");
            if (tp instanceof Number) config.setTpRatio(BigDecimal.valueOf(((Number) tp).doubleValue()));
            if (sl instanceof Number) config.setSlRatio(BigDecimal.valueOf(((Number) sl).doubleValue()));
            strategyConfigMapper.updateById(config);
        }
    }

    /**
     * 读取用户杠杆，用于做空止盈可达性判定。取不到时按默认 5x 处理。
     */
    private int resolveLeverage(Long userId) {
        try {
            User u = userMapper.selectById(userId);
            if (u != null && u.getLeverage() != null && u.getLeverage() > 0) {
                return u.getLeverage();
            }
        } catch (Exception e) {
            log.warn("读取用户{}杠杆失败，按默认 5x 校验: {}", userId, e.getMessage());
        }
        return 5;
    }

    /**
     * 对当前库中已有的参数做一次体检（不修改任何数据）。
     *
     * <p>用途：把历史脏数据（如 E 的 sl=-86、C 的 drop=96、A 的 tp=800）全部暴露出来，
     * 前端「参数体检」按钮调用。返回结构：策略 -> {errors, warnings}。</p>
     */
    public Map<String, Object> checkAllParams(Long userId) {
        int leverage = resolveLeverage(userId);
        Map<String, Map<String, Object>> all = getStrategyParams(userId);
        Map<String, Object> result = new LinkedHashMap<>();
        int totalErr = 0;
        int totalWarn = 0;
        for (Map.Entry<String, Map<String, Object>> entry : all.entrySet()) {
            String sk = entry.getKey().toUpperCase();
            StrategyParamSchema.CheckResult r =
                    StrategyParamSchema.validate(sk, entry.getValue(), leverage);
            if (r.ok() && r.warnings().isEmpty()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("strategy", sk);
            item.put("errors", r.errors());
            item.put("warnings", r.warnings());
            result.put(sk, item);
            totalErr += r.errors().size();
            totalWarn += r.warnings().size();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("leverage", leverage);
        summary.put("errorCount", totalErr);
        summary.put("warningCount", totalWarn);
        summary.put("items", result);
        return summary;
    }

    /**
     * 返回参数元数据，供前端渲染输入控件（min/max/step/unit/label）。
     * 与后端校验共用 {@link StrategyParamSchema}，保证前后端规则不漂移。
     */
    public Map<String, Map<String, Object>> getParamSchema() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (String sk : new String[]{"A", "B", "C", "D", "E", "F", "G", "H"}) {
            Map<String, Object> fields = new LinkedHashMap<>();
            for (StrategyParamSchema.ParamDef d : StrategyParamSchema.fieldsOf(sk).values()) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("key", d.key());
                f.put("label", d.label());
                f.put("unit", d.unit());
                f.put("min", d.min());
                f.put("max", d.max());
                f.put("step", d.step());
                f.put("integer", d.integer());
                f.put("hint", d.hint());
                fields.put(d.key(), f);
            }
            out.put(sk.toLowerCase(), fields);
        }
        return out;
    }

    public void toggleStrategy(Long userId, String strategy) {
        String sk = strategy.toUpperCase();
        StrategyConfig config = strategyConfigMapper.findByUserIdAndStrategy(userId, sk);
        if (config == null) {
            // 内置默认策略(如新增的 H/BTC/ETH专属)首次开启时自动落库，避免“策略配置不存在”
            Map<String, Object> defaults = UserService.getDefaultParamsMap().get(sk);
            addStrategy(userId, sk, defaults, null, null);
            config = strategyConfigMapper.findByUserIdAndStrategy(userId, sk);
            if (config == null) throw new RuntimeException("策略配置创建失败");
            config.setEnabled(true);
            strategyConfigMapper.updateById(config);
            log.info("策略 {} 首次开启，已自动创建默认配置 (user_id={})", sk, userId);
            return;
        }
        config.setEnabled(!Boolean.TRUE.equals(config.getEnabled()));
        strategyConfigMapper.updateById(config);
    }

    public void addStrategy(Long userId, String strategy) {
        addStrategy(userId, strategy, null, null, null);
    }

    public void addStrategy(Long userId, String strategy, Map<String, Object> initialParams) {
        addStrategy(userId, strategy, initialParams, null, null);
    }

    public void addStrategy(Long userId, String strategy, Map<String, Object> initialParams, String type, String description) {
        String sk = strategy.toUpperCase();
        if (sk.length() != 1 || !sk.matches("[A-Z]"))
            throw new RuntimeException("策略只能用单个字母 A-Z");
        StrategyConfig existing = strategyConfigMapper.findByUserIdAndStrategy(userId, sk);
        if (existing != null) throw new RuntimeException("策略 " + sk + " 已存在");
        Map<String, Object> params = (initialParams == null || initialParams.isEmpty())
                ? new LinkedHashMap<>() : new LinkedHashMap<>(initialParams);
        // [v3.14 参数防呆] 新增策略的初始参数同样要过校验，否则可以绕过保存接口写入非法值
        if (!params.isEmpty()) {
            StrategyParamSchema.CheckResult r =
                    StrategyParamSchema.validate(sk, params, resolveLeverage(userId));
            if (!r.ok()) {
                throw new BusinessException(ResultCode.PARAM_ERROR.getCode(),
                        "参数校验未通过：" + String.join("；", r.errors()));
            }
        }
        Object tp = params.get("tp_ratio");
        Object sl = params.get("sl_ratio");
        StrategyConfig config = new StrategyConfig();
        config.setUserId(userId);
        config.setStrategy(sk);
        config.setEnabled(false);
        config.setTpRatio(tp instanceof Number ? java.math.BigDecimal.valueOf(((Number) tp).doubleValue()) : java.math.BigDecimal.ZERO);
        config.setSlRatio(sl instanceof Number ? java.math.BigDecimal.valueOf(((Number) sl).doubleValue()) : java.math.BigDecimal.ZERO);
        config.setStrategyType(type);
        config.setDescription(description);
        try {
            config.setParamsJson(objectMapper.writeValueAsString(params));
        } catch (Exception e) {
            config.setParamsJson("{}");
        }
        strategyConfigMapper.insert(config);
    }

    public void deleteStrategy(Long userId, String strategy) {
        String sk = strategy.toUpperCase();
        StrategyConfig config = strategyConfigMapper.findByUserIdAndStrategy(userId, sk);
        if (config == null) throw new RuntimeException("策略 " + sk + " 不存在");
        strategyConfigMapper.deleteById(config.getId());
    }

    public Map<String, Boolean> getStrategyStates(Long userId) {
        List<StrategyConfig> configs = strategyConfigMapper.findByUserId(userId);
        Map<String, Boolean> states = new LinkedHashMap<>();
        // Defaults
        states.put("A", true);
        states.put("B", false);
        states.put("C", false);
        states.put("D", false);
        states.put("E", true);
        states.put("F", true);
        for (StrategyConfig c : configs) {
            states.put(c.getStrategy().toUpperCase(), c.getEnabled());
        }
        return states;
    }
}
