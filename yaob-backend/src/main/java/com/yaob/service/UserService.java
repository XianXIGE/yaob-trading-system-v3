package com.yaob.service;

import com.yaob.common.BusinessException;
import com.yaob.dto.RegisterRequest;
import com.yaob.entity.ExcludedSymbol;
import com.yaob.entity.StrategyConfig;
import com.yaob.entity.User;
import com.yaob.mapper.ExcludedSymbolMapper;
import com.yaob.mapper.StrategyConfigMapper;
import com.yaob.config.CryptoUtil;
import com.yaob.mapper.UserMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Slf4j
@Service
public class UserService {

    @Autowired
    private UserMapper userMapper;
    @Autowired
    private StrategyConfigMapper strategyConfigMapper;
    @Autowired
    private ExcludedSymbolMapper excludedSymbolMapper;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private CryptoUtil cryptoUtil;

    @Value("${admin.user}")
    private String adminUser;

    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    private static final Map<String, Map<String, Object>> DEFAULT_PARAMS = new LinkedHashMap<>();
    static {
        // A: 做空，24h涨幅在[gain_min, gain_max] + 成交额达标
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("lookback_days", 66);
        a.put("gain_min", 36);
        a.put("gain_max", 50);
        a.put("vol_min", 1e7);
        // 止盈口径为保证金收益率(含杠杆)，5x 下 300% 对应价格反向 60%，数学可达。
        // 原值 800% 需价格反向 160%，超出做空上限 500%，永远不可能达成。
        a.put("tp_ratio", 300);
        a.put("sl_ratio", -20);
        DEFAULT_PARAMS.put("A", a);

        // B: 做空，当日涨幅>=gain_threshold + 成交额达标
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("gain_threshold", 38);
        b.put("vol_min", 1e7);
        b.put("tp_ratio", 60);
        b.put("sl_ratio", -20);
        DEFAULT_PARAMS.put("B", b);

        // C: 做多，从高点回撤>=drop_threshold + 成交额达标
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("lookback_days", 7);
        // 原值 96 表示"自高点回撤 96% 才做多"，近乎永不成立；改为 8%。
        c.put("drop_threshold", 8);
        c.put("vol_min", 1e8);
        c.put("tp_ratio", 100);
        c.put("sl_ratio", -20);
        DEFAULT_PARAMS.put("C", c);

        // D: 做空，N分钟涨幅>=gain_threshold + 成交额达标
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("window_minutes", 5);
        d.put("gain_threshold", 5);
        d.put("vol_min", 1e7);
        d.put("tp_ratio", 60);
        d.put("sl_ratio", -20);
        DEFAULT_PARAMS.put("D", d);

        // E: 做多，冲高>=peak_gain后回落至<=retrace_target + 成交额达标
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("gain_30d_min", 100);    // 30天涨幅下限(%)
        e.put("ema_period", 50);        // EMA周期
        e.put("pullback_min", 20);      // 回调下限(%)
        e.put("pullback_max", 40);      // 回调上限(%)
        e.put("fib_entry", 0.618);      // 斐波那契入场位
        e.put("volume_mult", 1.5);      // 成交量放大倍数
        e.put("rsi_threshold", 30);     // RSI回升阈值
        e.put("vol_min", 1e7);
        // 原 1200%/-86% 均超出合理区间：-86% 曾被执行层静默改成 -2.5% 下单。
        // 现统一为 600% / -20%：5x 下止损对应价格反向 4%，仍需强趋势才止盈。
        e.put("tp_ratio", 600);
        e.put("sl_ratio", -20);
        DEFAULT_PARAMS.put("E", e);

        // F: 斐波那契双向
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("lookback_hours", 48);
        f.put("fib_long", 0.618);
        f.put("fib_short", 0.382);
        // 容差单位：区间的百分之几。原 0.1 只剩区间 0.1% 容差，F 永不触发，已改为 5（区间 5%）
        f.put("tolerance_ratio", 5);
        f.put("vol_min", 3e7);
        f.put("tp_ratio", 120);
        f.put("sl_ratio", -20);
        DEFAULT_PARAMS.put("F", f);

        // G: 日内多空三重过滤 (1h EMA20/60 + 量比 + RSI + ATR)
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("ema_short", 20);       // 短EMA周期
        g.put("ema_long", 60);        // 长EMA周期(多空分水岭)
        g.put("vol_ratio_min", 1.3);  // 顺势信号最低量比
        g.put("rsi_oversold", 32);   // 超跌反弹RSI阈值
        g.put("wick_body_ratio", 1.5); // 冲高回落上影/实体比
        g.put("vol_min", 1e7);        // 24h最低成交额
        g.put("tp_ratio", 10);       // 止盈10%
        g.put("sl_ratio", -5);        // 止损5%
        g.put("risk_escalation", true); // 持仓风控升级状态机开关(默认开): 多单破EMA20->防守, 破EMA60->风险变大需保护; 空单对称
        DEFAULT_PARAMS.put("G", g);

        // H: BTC/ETH 专属策略 (只绑定 BTCUSDT/ETHUSDT，4h 多空分水岭动态 EMA 参考位)
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("ema_short", 20);       // 4h 分水岭 EMA
        h.put("ema_long", 60);        // 4h 趋势参考 EMA
        h.put("vol_min", 1e7);        // 24h最低成交额
        h.put("tp_ratio", 6);         // 止盈6%(参考位优先，此为兑底)
        h.put("sl_ratio", -3);        // 止损3%(参考位优先，此为兑底)
        DEFAULT_PARAMS.put("H", h);
    }

    // 默认策略启用状态: A=true, B=false, C=false, D=false, E=true, F=true
    private static final Map<String, Boolean> DEFAULT_STRATEGY_STATES = new LinkedHashMap<>();
    static {
        DEFAULT_STRATEGY_STATES.put("A", true);
        DEFAULT_STRATEGY_STATES.put("B", false);
        DEFAULT_STRATEGY_STATES.put("C", false);
        DEFAULT_STRATEGY_STATES.put("D", false);
        DEFAULT_STRATEGY_STATES.put("E", true);
        DEFAULT_STRATEGY_STATES.put("F", true);
        DEFAULT_STRATEGY_STATES.put("G", false); // 默认关闭, 用户手动开启
        DEFAULT_STRATEGY_STATES.put("H", false); // 默认关闭, 用户手动开启
    }

    // 默认自动黑名单列表（旧大盘币 v2 遗留，兼容/降级用）
    public static final List<String> DEFAULT_LARGE_CAP = List.of(
            "BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT", "XRPUSDT", "ADAUSDT",
            "DOGEUSDT", "DOTUSDT", "LINKUSDT", "LTCUSDT", "BCHUSDT", "AVAXUSDT",
            "SHIBUSDT", "TONUSDT", "TRXUSDT", "UNIUSDT", "ATOMUSDT", "XLMUSDT",
            "FILUSDT", "SUIUSDT", "NEARUSDT", "APTUSDT", "ARBUSDT", "OPUSDT",
            "INJUSDT", "SEIUSDT", "HBARUSDT", "ICPUSDT", "RENDERUSDT", "WIFUSDT",
            "TRUMPUSDT", "1000PEPEUSDT", "ETCUSDT"
    );

    @Transactional(rollbackFor = Exception.class)
    public User register(RegisterRequest req) {
        // 防御性判空：Service 是唯一可信边界，不依赖 Controller 的 @Valid
        if (req == null || req.getUsername() == null || req.getUsername().isBlank()) {
            throw new BusinessException("用户名不能为空");
        }
        String username = req.getUsername().trim();
        String password = req.getPassword();
        if (password == null || password.isBlank()) {
            throw new BusinessException("密码不能为空");
        }
        if (password.length() < 6) {
            throw new BusinessException("密码至少6位");
        }
        if (userMapper.findByUsername(username) != null) {
            throw new BusinessException("用户名已存在");
        }
        if (username.equals(adminUser)) {
            // 管理员账号不允许通过公开注册创建，必须由系统预置/其他方式开通，防止开放注册抢占管理员权限
            throw new BusinessException("该用户名不可注册");
        }
        User user = new User();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setIsVip(false);
        user.setIsAdmin(false);
        user.setBinanceApiKey("");
        user.setBinanceApiSecret("");
        user.setAutoTradeEnabled(false);
        user.setMarginMode("isolated");
        user.setOpenMargin(new BigDecimal("5.00"));
        user.setLeverage(5);
        user.setExcludeLargeCap(true);
        userMapper.insert(user);

        // 初始化策略配置
        initDefaultStrategies(user.getId());
        // 初始化大盘币黑名单
        initDefaultExcluded(user.getId());

        return user;
    }

    public User login(String username, String password, HttpSession session) {
        // 防御性判空：null 时不得进入 matches/DB 查询，避免 NPE（C5-1）
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new BusinessException("用户名或密码错误");
        }
        User user = userMapper.findByUsername(username.trim());
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new BusinessException("用户名或密码错误");
        }
        session.setAttribute("userId", user.getId());
        session.setAttribute("username", user.getUsername());
        return user;
    }

    public User getCurrentUser(HttpSession session) {
        Long userId = (Long) session.getAttribute("userId");
        if (userId == null) return null;
        // 每次从数据库重新读取，确保 VIP/权限状态实时
        return userMapper.selectById(userId);
    }

    public User findByUsername(String username) {
        return userMapper.findByUsername(username);
    }

    public User findById(Long id) {
        return userMapper.selectById(id);
    }

    public boolean isAdmin(User user) {
        return user != null && Boolean.TRUE.equals(user.getIsAdmin());
    }

    public boolean isVip(User user) {
        if (user == null || !Boolean.TRUE.equals(user.getIsVip())) return false;
        if (user.getVipExpireAt() == null) return true; // null = 永久
        return user.getVipExpireAt().isAfter(LocalDateTime.now());
    }

    public void checkVip(User user) {
        if (!isVip(user)) {
            throw new BusinessException("请先升级为VIP会员");
        }
    }

    public void setApiKeys(Long userId, String apiKey, String apiSecret) {
        if (apiKey == null || apiKey.isBlank() || apiSecret == null || apiSecret.isBlank()) {
            throw new BusinessException("请完整填写API Key和Secret");
        }
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        user.setBinanceApiKey(cryptoUtil.encrypt(apiKey.trim()));
        user.setBinanceApiSecret(cryptoUtil.encrypt(apiSecret.trim()));
        userMapper.updateById(user);
    }

    public void clearApiKeys(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        user.setBinanceApiKey("");
        user.setBinanceApiSecret("");
        userMapper.updateById(user);
    }

    public void toggleAutoTrade(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        user.setAutoTradeEnabled(!Boolean.TRUE.equals(user.getAutoTradeEnabled()));
        userMapper.updateById(user);
    }

    public void toggleMarginMode(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        user.setMarginMode("cross".equals(user.getMarginMode()) ? "isolated" : "cross");
        userMapper.updateById(user);
    }

    /**
     * 切换持仓模式: oneway(单向/BOTH) <-> hedge(双向/LONG|SHORT)
     */
    public void togglePositionMode(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        String cur = user.getPositionMode();
        user.setPositionMode("hedge".equalsIgnoreCase(cur) ? "oneway" : "hedge");
        userMapper.updateById(user);
    }

    public void toggleExcludeLargeCap(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        boolean newVal = !Boolean.TRUE.equals(user.getExcludeLargeCap());
        user.setExcludeLargeCap(newVal);
        userMapper.updateById(user);

        // 同步自动黑名单：开启=恢复默认自动黑名单列表；关闭=清空 large_cap 分类（保留用户手动 manual 的）
        if (newVal) {
            // 开启：恢复默认自动黑名单（large_cap 分类），已存在的不重复插入
            List<ExcludedSymbol> existing = excludedSymbolMapper.findByUserIdAndCategory(userId, "large_cap");
            Set<String> existingSym = new HashSet<>();
            for (ExcludedSymbol e : existing) existingSym.add(e.getSymbol());
            for (String sym : DEFAULT_LARGE_CAP) {
                if (existingSym.contains(sym)) continue;
                ExcludedSymbol ex = new ExcludedSymbol();
                ex.setUserId(userId);
                ex.setSymbol(sym);
                ex.setCategory("large_cap");
                excludedSymbolMapper.insert(ex);
                existingSym.add(sym);
            }
            log.info("用户 {} 开启排除自动黑名单，恢复 {} 个自动黑名单", user.getUsername(), DEFAULT_LARGE_CAP.size());
        } else {
            // 关闭：清空 large_cap 分类，保留 manual 手动添加
            List<ExcludedSymbol> largeCapList = excludedSymbolMapper.findByUserIdAndCategory(userId, "large_cap");
            for (ExcludedSymbol e : largeCapList) {
                excludedSymbolMapper.deleteById(e.getId());
            }
            log.info("用户 {} 关闭排除自动黑名单，清空 {} 个自动黑名单", user.getUsername(), largeCapList.size());
        }
    }

    public void updateControl(Long userId, BigDecimal openMargin, Integer leverage) {
        // 唯一可信边界：即使 Controller 未加 @Valid，也必须在此校验资金参数范围（H5）
        if (openMargin != null && openMargin.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("开仓保证金必须大于0");
        }
        if (leverage != null && (leverage < 1 || leverage > 150)) {
            throw new BusinessException("杠杆必须在1-150之间");
        }
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        if (openMargin != null) user.setOpenMargin(openMargin);
        if (leverage != null) user.setLeverage(leverage);
        userMapper.updateById(user);
    }

    public void checkVipExpiry(User user) {
        if (user == null || !Boolean.TRUE.equals(user.getIsVip())) return;
        if (user.getVipExpireAt() != null && user.getVipExpireAt().isBefore(LocalDateTime.now())) {
            user.setIsVip(false);
            userMapper.updateById(user);
            log.info("用户 {} VIP 已过期", user.getUsername());
        }
    }

    public Map<String, Boolean> getStrategyStates(Long userId) {
        List<StrategyConfig> configs = strategyConfigMapper.findByUserId(userId);
        Map<String, Boolean> states = new LinkedHashMap<>();
        for (String s : DEFAULT_STRATEGY_STATES.keySet()) {
            states.put(s, DEFAULT_STRATEGY_STATES.get(s));
        }
        for (StrategyConfig c : configs) {
            states.put(c.getStrategy(), c.getEnabled());
        }
        return states;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Map<String, Object>> getStrategyParams(Long userId) {
        List<StrategyConfig> configs = strategyConfigMapper.findByUserId(userId);
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        // Deep copy defaults
        for (String key : DEFAULT_PARAMS.keySet()) {
            result.put(key, new LinkedHashMap<>(DEFAULT_PARAMS.get(key)));
        }
        for (StrategyConfig c : configs) {
            if (c.getStrategy() == null || c.getStrategy().isBlank()) {
                continue;
            }
            String sk = c.getStrategy().toUpperCase();
            // 未知策略 key 也创建桶，避免 result.get(sk) 为 null 时 put 触发 NPE（M5）
            Map<String, Object> target = result.computeIfAbsent(sk, k -> new LinkedHashMap<>());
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
            // 覆盖 tp_ratio / sl_ratio
            if (c.getTpRatio() != null) target.put("tp_ratio", c.getTpRatio().doubleValue());
            if (c.getSlRatio() != null) target.put("sl_ratio", c.getSlRatio().doubleValue());
        }
        return result;
    }

    public void saveStrategyParams(Long userId, Map<String, Map<String, Object>> params) {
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

    public void toggleStrategy(Long userId, String strategy) {
        String sk = strategy.toUpperCase();
        if (!DEFAULT_PARAMS.containsKey(sk)) {
            throw new BusinessException("未知策略");
        }
        StrategyConfig config = strategyConfigMapper.findByUserIdAndStrategy(userId, sk);
        if (config == null) {
            throw new BusinessException("策略配置不存在");
        }
        config.setEnabled(!Boolean.TRUE.equals(config.getEnabled()));
        strategyConfigMapper.updateById(config);
    }

    public List<User> findAllUsers() {
        return userMapper.selectList(null);
    }

    public void setVip(String username, boolean vip, int days) {
        User user = userMapper.findByUsername(username);
        if (user == null) throw new BusinessException("账号 " + username + " 不存在");
        if (username.equals(adminUser)) throw new BusinessException("不能修改管理员自身 VIP");
        user.setIsVip(vip);
        if (vip) {
            user.setVipExpireAt(days > 0 ? LocalDateTime.now().plusDays(days) : null);
        } else {
            user.setVipExpireAt(null);
        }
        userMapper.updateById(user);
    }

    public void deleteUser(String username) {
        User user = userMapper.findByUsername(username);
        if (user == null) throw new BusinessException("账号 " + username + " 不存在");
        if (username.equals(adminUser)) throw new BusinessException("不能删除管理员账号");
        userMapper.deleteById(user.getId());
    }

    public void changePassword(Long userId, String oldPassword, String newPassword) {
        User user = userMapper.selectById(userId);
        if (user == null) throw new BusinessException("用户不存在");
        if (!passwordEncoder.matches(oldPassword, user.getPasswordHash())) {
            throw new BusinessException("旧密码错误");
        }
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userMapper.updateById(user);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getDefaultParams(String strategy) {
        Map<String, Object> src = DEFAULT_PARAMS.get(strategy.toUpperCase());
        if (src == null) return null;
        return new LinkedHashMap<>(src);
    }

    public static Map<String, Map<String, Object>> getDefaultParamsMap() {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        for (String key : DEFAULT_PARAMS.keySet()) {
            copy.put(key, new LinkedHashMap<>(DEFAULT_PARAMS.get(key)));
        }
        return copy;
    }

    private void initDefaultStrategies(Long userId) {
        for (String sk : DEFAULT_PARAMS.keySet()) {
            StrategyConfig config = new StrategyConfig();
            config.setUserId(userId);
            config.setStrategy(sk);
            config.setEnabled(DEFAULT_STRATEGY_STATES.get(sk));
            Map<String, Object> params = DEFAULT_PARAMS.get(sk);
            Object tp = params.get("tp_ratio");
            Object sl = params.get("sl_ratio");
            config.setTpRatio(BigDecimal.valueOf(((Number) tp).doubleValue()));
            config.setSlRatio(BigDecimal.valueOf(((Number) sl).doubleValue()));
            try {
                config.setParamsJson(objectMapper.writeValueAsString(params));
            } catch (Exception e) {
                config.setParamsJson("{}");
            }
            strategyConfigMapper.insert(config);
        }
    }

    private void initDefaultExcluded(Long userId) {
        for (String symbol : DEFAULT_LARGE_CAP) {
            ExcludedSymbol ex = new ExcludedSymbol();
            ex.setUserId(userId);
            ex.setSymbol(symbol);
            ex.setCategory("large_cap");
            excludedSymbolMapper.insert(ex);
        }
    }
}
