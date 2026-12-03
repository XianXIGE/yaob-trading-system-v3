package com.yaob.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yaob.entity.*;
import com.yaob.config.CryptoUtil;
import com.yaob.mapper.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.yaob.service.TradeMath.*;

@Slf4j
@Service
public class TradeEngineService {

    @Autowired
    private BinanceFapiService fapi;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private OpenPositionMapper openPositionMapper;
    @Autowired
    private TradeHistoryMapper tradeHistoryMapper;
    @Autowired
    private StrategyConfigMapper strategyConfigMapper;
    @Autowired
    private ExcludedSymbolMapper excludedSymbolMapper;
    @Autowired
    private UserService userService;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private CryptoUtil cryptoUtil;
    @Autowired
    private PositionCloseService positionCloseService;
    @Autowired
    private org.springframework.data.redis.core.StringRedisTemplate redisTemplate;
    @Autowired
    private StrategyDetectorService strategyDetector;
    @Autowired
    private OperationLogMapper operationLogMapper;
    @Autowired
    private SimTradeService simTradeService;

    /** 用户并行扫描并发度（可选，application.yml 可覆盖） */
    @org.springframework.beans.factory.annotation.Value("${trade.scan.parallel:}")
    private String maxUserScanParallel = "";

    /**
     * [v3.15 组合层敞口上限] 全部持仓保证金占总资产的比例上限，默认 50%。
     *
     * <p>背景：原有检查是「逐笔扣减可用余额」，只能保证不超余额，无法约束占用比例。
     * 当多个策略同时触发（A/E/F 各自独立判断），账户可能在极短时间内被吃满，
     * 遇到反向插针没有任何缓冲，且熔断来不及生效。
     * 这里加一层"总预算"，策略之间共用同一份额度。</p>
     *
     * <p>可用 {@code trade.risk.max-margin-ratio} 覆盖（0.1~1.0），非法值回落默认。</p>
     */
    @org.springframework.beans.factory.annotation.Value("${trade.risk.max-margin-ratio:0.5}")
    private double maxTotalMarginRatio = 0.5;

    // 运行时状态: userId -> runtime
    private final Map<Long, RuntimeState> runtimeMap = new ConcurrentHashMap<>();

    /**
     * [凭据可观测性] 解密失败告警节流：同一用户 10 分钟内只记一次 ERROR。
     * 扫描是分钟级循环，若不节流会把日志刷满，反而淹没其他错误。
     */
    private final Map<String, Long> credentialWarnAt = new ConcurrentHashMap<>();
    private static final long CREDENTIAL_WARN_INTERVAL_MS = 10 * 60 * 1000L;

    /** 止损冷却: "userId:symbol" -> 冷却截止时间戳(epoch ms)。止损平仓后短期内禁止再次开仓, 避免同一币反复止损(PROM坏洞)。
     *  [H2修复] key 必须带 userId：原先只用 symbol，A 用户止损会把 B 用户同一币也锁死(跨用户污染)。 */
    private final Map<String, Long> slCooldownEnds = new ConcurrentHashMap<>();
    private static final long SL_COOLDOWN_MS = 30 * 60 * 1000L; // 30分钟

    /** [v3.14 P1-假突破过滤] 近期止损次数: "userId:symbol" -> 近 FACADE_WINDOW_MS 内的止损时间戳队列(升序)。
     *  JASMY 类“假突破专业户”币种常跨小时反复触发同一方向信号并被扫损,
     *  仅靠 30 分钟冷却治标不治本。此处做跨窗口记忆: 近 N 小时内止损 >= FACADE_MIN_SLS 次的币,
     *  自动移出候选池(防反复假突破), 直到窗口内不再高频止损才恢复入场资格。
     *  [H2修复] 同样按 userId 隔离，避免一个用户的止损记录污染其他用户的候选池。 */
    private final Map<String, java.util.ArrayDeque<Long>> slFreqWindow = new ConcurrentHashMap<>();
    private static final long FACADE_WINDOW_MS = 4 * 60 * 60 * 1000L; // 4小时窗口
    private static final int FACADE_MIN_SLS = 2;                        // 窗口内止损>=2次则判定假突破币
    private static final long FACADE_BAR_MS = 30 * 60 * 1000L;          // 与冷却对齐的检查粒度

    /** [H2修复] 止损冷却/假突破记忆的统一 key 生成：按用户隔离 */
    private static String slKey(Long userId, String symbol) {
        return (userId == null ? "null" : userId.toString()) + ":" + symbol;
    }

    /**
     * 候选池检测线程池（复用，避免每次扫描新建/销毁 16-48 线程）。
     * 懒加载：TradeEngineService 为长生命周期单例，池常驻，跨扫描复用。
     * 线程数按 CPU 核数在 16-48 之间钳制，与币安/代理吞吐匹配。
     */
    private volatile ExecutorService detectPool;

    private ExecutorService getDetectPool() {
        ExecutorService pool = detectPool;
        if (pool == null) {
            synchronized (this) {
                pool = detectPool;
                if (pool == null) {
                    int threads = Math.min(48, Math.max(16, Runtime.getRuntime().availableProcessors()));
                    pool = Executors.newFixedThreadPool(threads, r -> {
                        Thread t = new Thread(r, "yaob-detect-pool");
                        t.setDaemon(true);
                        return t;
                    });
                    detectPool = pool;
                }
            }
        }
        return pool;
    }

    /**
     * 用户扫描并行线程池（复用常驻）。
     * 多用户架构：每轮扫描并行处理多个用户的 runScan，而非串行逐个。
     * 并发度有上限（默认 maxUserScanParallel），避免多用户同时调币安账户接口触发限流；
     * 行情走 Redis 缓存（2分钟TTL）不重复拉。
     */
    private volatile ExecutorService scanPool;

    private ExecutorService getScanPool() {
        ExecutorService pool = scanPool;
        if (pool == null) {
            synchronized (this) {
                pool = scanPool;
                if (pool == null) {
                    int threads = getMaxUserScanParallel();
                    pool = Executors.newFixedThreadPool(threads, r -> {
                        Thread t = new Thread(r, "yaob-user-scan");
                        t.setDaemon(true);
                        return t;
                    });
                    scanPool = pool;
                }
            }
        }
        return pool;
    }

    /** 用户扫描并行并发度：4-32，默认 min(8, CPU核数)。@Value 可覆盖 */
    private int getMaxUserScanParallel() {
        int cpu = Runtime.getRuntime().availableProcessors();
        int def = Math.max(4, Math.min(8, cpu));
        try {
            int cfg = Integer.parseInt(maxUserScanParallel);
            return Math.max(4, Math.min(32, cfg));
        } catch (Exception e) {
            return def;
        }
    }

    /**
     * 单日回撤熔断阈值（相对账户总资产的百分比）。
     * 当日亏损 <= -(总资产 * 该比例) 时触发熔断，停止开仓。
     * 统一口径：runScan() 的实时熔断状态与 autoOpenPositions() 的开仓熔断检查共用同一个值。
     */
    private static final double DAILY_LOSS_CIRCUIT_BREAKER_RATIO = 0.05; // 5% [v3.4 放宽熔断, 配合风控]

    /** [v3.12] ATR自适应止损保护倍数: 允许 N 倍ATR(1h) 的瞬时波动不触发止损（妖币插针保护） */
    private static final double ATR_PROTECT_MULT = 2.5;

    /** [v3.13.1 P0] G策略杠杆封顶: 价格口径止损(-5%~-15%)下 20x 会致价格仅跌~5%即爆仓, 封顶 5x 保证止损前有充足保证金缓冲。 */
    private static final int G_LEVERAGE_CAP = 5;

    /** [C5-3] 单笔风险硬上限：账户总资产的 1%（用户风险档位上限，当前无独立配置字段）。 */
    static final double USER_RISK_PCT_CAP = 0.01;
    /** [C5-3] 正数下限(U)：避免极小账户上限为 0 时所有仓位都被拦截。 */
    static final double MIN_RISK_FLOOR_USDT = 0.01;

    /** [v3.12] 二级熔断阈值: 周亏损比例(相对总资产), 触发后停开仓至下周一 */
    private static final double WEEKLY_LOSS_CIRCUIT_BREAKER_RATIO = 0.10; // 10%
    /** [v3.12] 三级熔断阈值: 账户历史最大回撤比例(相对峰值总资产), 触发后停开仓 */
    private static final double DRAWDOWN_CIRCUIT_BREAKER_RATIO = 0.20; // 20%

    /** 解密并返回指定用户的币安 API 密钥对（无密钥返回 null 表示模拟模式） */
    /**
     * 取出并解密用户的币安凭据。
     *
     * [可观测性] 三种失败必须可区分，且都留痕：
     *   1) 未配置（Key/Secret 为空）  —— 正常状态，静默返回 null；
     *   2) 解密后为空                —— ERROR（数据异常），需重新保存凭据；
     *   3) 解密抛异常                —— ERROR（通常是 YAOB_ENCRYPTION_KEY 变更）。
     * 原实现把 2/3 一并 catch 后静默返回 null，导致外部只能看到
     * “hasApiKey=true 但资产恒为 0”，无法判断是密钥坏了还是账户没钱。
     */
    private String[] apiKeysOf(User user) {
        if (user == null) return null;
        String encKey = user.getBinanceApiKey();
        String encSecret = user.getBinanceApiSecret();
        if (encKey == null || encKey.isBlank() || encSecret == null || encSecret.isBlank()) {
            return null; // 未配置，属正常状态
        }
        try {
            String apiKey = cryptoUtil.decrypt(encKey);
            String apiSecret = cryptoUtil.decrypt(encSecret);
            if (apiKey == null || apiKey.isBlank() || apiSecret == null || apiSecret.isBlank()) {
                warnCredential(user.getUsername(), "解密结果为空，请在后台重新保存 API Key/Secret");
                return null;
            }
            return new String[]{apiKey, apiSecret};
        } catch (Exception e) {
            warnCredential(user.getUsername(), "解密失败(" + e.getClass().getSimpleName()
                    + ")，通常因 YAOB_ENCRYPTION_KEY 与加密时不一致，请在后台重新保存 API Key/Secret");
            return null;
        }
    }

    /** 凭据异常告警（节流，不含任何密文/明文内容） */
    private void warnCredential(String username, String reason) {
        String k = "cred:" + username;
        long now = System.currentTimeMillis();
        Long last = credentialWarnAt.get(k);
        if (last != null && now - last < CREDENTIAL_WARN_INTERVAL_MS) return;
        credentialWarnAt.put(k, now);
        log.error("[credential:{}] 币安凭据不可用 —— {}。该用户将无法读取账户与下单，"
                + "但行情扫描与信号计算仍正常。", username, reason);
    }

    /**
     * 单笔持仓占用的保证金 = 数量 × 开仓价 / 杠杆。
     * 任一项缺失时返回 0：宁少算不少拦，实际约束仍由 avail 逐笔扣减兜底。
     */
    private double marginOf(OpenPosition op) {
        try {
            double qty = op.getQty() != null ? op.getQty().doubleValue() : 0;
            double entry = op.getEntryPrice() != null ? op.getEntryPrice().doubleValue() : 0;
            int lev = op.getLeverage() != null && op.getLeverage() > 0 ? op.getLeverage() : 1;
            if (qty <= 0 || entry <= 0) return 0;
            return qty * entry / lev;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 组合层保证金预算上限。账户总资产读取失败（<=0）时返回 0 表示"不启用该约束"，
     * 避免因读不到资产把开仓全部禁掉（此时 avail 逐笔扣减仍在工作）。
     * 配置值非法（<=0 或 >1）时回落 50%，不允许配置错误放大风险。
     */
    private double resolveMarginCap(double accountTotal) {
        if (accountTotal <= 0) return 0;
        double ratio = maxTotalMarginRatio;
        if (!(ratio > 0 && ratio <= 1.0)) ratio = 0.5;
        return accountTotal * ratio;
    }

    // ============ [v3.14 P1-假突破过滤] 近期高频止损币记忆 ============

    /** 记录一次止损时间戳, 并清理窗口外过期记录, 返回窗口内止损次数(含本次)。[H2] 按 userId 隔离 */
    private int recordSlFreq(Long userId, String sym0, long now) {
        if (sym0 == null) return 0;
        String key = slKey(userId, sym0);
        java.util.ArrayDeque<Long> q = slFreqWindow.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
        synchronized (q) {
            // 先进先出, 清掉窗口外的时间戳
            while (!q.isEmpty() && (now - q.peekFirst()) > FACADE_WINDOW_MS) {
                q.pollFirst();
            }
            q.addLast(now);
            // 只保留窗口内的(最多 FACADE_MIN_SLS+1 条足矣)
            while (q.size() > FACADE_MIN_SLS + 2) {
                q.pollFirst();
            }
            int cnt = q.size();
            log.info("[假突破过滤] user={} {} 近{}h止损次数 -> {}", userId, sym0, FACADE_WINDOW_MS / 3600000L, cnt);
            return cnt;
        }
    }

    /** 判断币种是否为“近期高频止损”(假突破币): 近窗口内止损 >= FACADE_MIN_SLS 次。[H2] 按 userId 隔离 */
    private boolean isFacadeCoin(Long userId, String sym0, long now) {
        if (sym0 == null) return false;
        java.util.ArrayDeque<Long> q = slFreqWindow.get(slKey(userId, sym0));
        if (q == null) return false;
        synchronized (q) {
            while (!q.isEmpty() && (now - q.peekFirst()) > FACADE_WINDOW_MS) {
                q.pollFirst();
            }
            return q.size() >= FACADE_MIN_SLS;
        }
    }

    public static class RuntimeState {
        public String scannerStatus = "⏳ 倒计时";
        public double lastScanDuration = 0.0;
        public long nextScanTimestamp = System.currentTimeMillis() / 1000 + 120;
        public long scanStartTimestamp = 0;
        public BigDecimal accountTotalAssets = BigDecimal.ZERO;
        public BigDecimal availableMargin = BigDecimal.ZERO;
        public List<Map<String, Object>> candidatePool = new ArrayList<>();
        public List<Map<String, Object>> positions = new ArrayList<>();
        public double dailyPnl = 0;
        public double realizedPnl = 0;
        public double unrealizedPnl = 0;
        public boolean circuitBreaker = false;
    }

    // 策略类型描述
    private static final Map<String, String> STAT = new LinkedHashMap<>();
    static {
        STAT.put("A", "空");
        STAT.put("B", "空");
        STAT.put("C", "多");
        STAT.put("D", "空");
        STAT.put("E", "多");
        STAT.put("F", "斐波那契双向");
        STAT.put("G", "日内多空三重过滤");
    }

    public RuntimeState getRuntime(Long userId) {
        return runtimeMap.computeIfAbsent(userId, k -> new RuntimeState());
    }

    // ==================== Scan Loop ====================

    /** 轻量级持仓刷新：每30秒更新账户资产和持仓（不等完整扫描，与下方 sleep 30_000 一致） */
    public void positionRefreshLoop() {
        while (true) {
            try {
                List<User> traders = getActiveTraders();
                for (User user : traders) {
                    if (user.getBinanceApiKey() == null || user.getBinanceApiKey().isBlank()) continue;
                    try {
                        String apiKey = cryptoUtil.decrypt(user.getBinanceApiKey());
                        String apiSecret = cryptoUtil.decrypt(user.getBinanceApiSecret());
                        if (apiKey != null && !apiKey.isBlank() && apiSecret != null && !apiSecret.isBlank()) {
                            RuntimeState rt = getRuntime(user.getId());
                            updateAccountAndPositions(rt, user);
                        }
                    } catch (Exception e) {
                        // [L7] 不中断主循环，但记录上下文便于排查（如解密失败/账户接口限流）
                        log.warn("[refresh:{}] 更新账户/持仓失败: {}", user.getUsername(), e.getMessage());
                    }
                }
            } catch (Exception e) {
                // [L7] 不中断主循环，记录整轮异常摘要
                log.warn("[refresh] 持仓刷新整轮异常: {}", e.getMessage());
            }
            try {
                Thread.sleep(30_000); // [v3.8.1 防封] 30秒刷新一次(原10秒)——降低币安账户接口请求频率, 防止IP再被风控封禁
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * [v3.11 止盈止损低延迟] 高频专属平价循环（15秒）：只针对 open_positions 表里持仓的币
     * 用 symbolPrice 拉最新价判断止盈止损，避免依赖 120 秒 scanLoop 导致平价迟滞(~2.5分钟)。
     * 只请求持仓币行情，币安压力小。
     */
    public void tpSlFastLoop() {
        while (true) {
            try {
                List<User> traders = getActiveTraders();
                for (User user : traders) {
                    if (user.getBinanceApiKey() == null || user.getBinanceApiKey().isBlank()) continue;
                    String[] keys = apiKeysOf(user);
                    if (keys == null) continue;
                    List<OpenPosition> openPositions = openPositionMapper.findOpenByUserId(user.getId());
                    if (openPositions.isEmpty()) continue;
                    try {
                        Map<String, Map<String, Object>> tk = new HashMap<>();
                        for (OpenPosition pos : openPositions) {
                            String sym0 = rawSymbol(pos.getSymbol());
                            try {
                                JsonNode p = fapi.symbolPrice(sym0);
                                if (p != null && p.has("price")) {
                                    Map<String, Object> m = new HashMap<>();
                                    m.put("symbol", sym0);
                                    m.put("lastPrice", p.get("price").asText());
                                    tk.put(sym0, m);
                                }
                            } catch (Exception e) {
                                // [L7] 单币拉价失败跳过, 不影响其他持仓；记录 symbol 便于定位
                                log.warn("[auto-close:{}] {} 15秒拉价失败: {}", user.getUsername(), sym0, e.getMessage());
                            }
                        }
                        if (!tk.isEmpty()) {
                            Map<String, Map<String, Object>> params = userService.getStrategyParams(user.getId());
                            autoClosePositions(user, tk, params);
                        }
                    } catch (Exception e) {
                        log.warn("[auto-close:{}] 15秒平价循环异常: {}", user.getUsername(), e.getMessage());
                    }
                }
            } catch (Exception e) {
                // [L7] 不中断主循环，记录整轮异常摘要
                log.warn("[auto-close] 15秒平价整轮异常: {}", e.getMessage());
            }
            try {
                Thread.sleep(15_000); // 15秒高频平价
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    public void scanLoop() {
        while (true) {
            try {
                List<User> traders = getActiveTraders();
                if (traders.isEmpty()) {
                    Thread.sleep(120_000);
                    continue;
                }
                // 并行扫描多个用户（多用户架构），并发度受控避免币安账户接口限流；
                // 行情走 Redis 缓存不重复拉。所有用户扫完后统一休眠再进入下一轮。
                ExecutorService pool = getScanPool();
                List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
                for (User user : traders) {
                    futures.add(pool.submit(() -> {
                        try {
                            runScan(user);
                        } catch (Exception e) {
                            log.error("[scan:{} 扫描异常", user.getUsername(), e);
                        }
                    }));
                }
                for (java.util.concurrent.Future<?> f : futures) {
                    // [L7] 单个用户失败不影响整体，但记录摘要(完整堆栈已在 runScan 内日志)
                    try { f.get(); } catch (Exception e) { log.warn("[scan] 用户扫描任务异常: {}", e.getMessage()); }
                }
            } catch (Exception e) {
                log.error("[scan] loop err", e);
            }
            try {
                Thread.sleep(120_000); // 2分钟扫描间隔
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private List<User> getActiveTraders() {
        // 查找所有用户：有API Key且开启自动交易的优先，
        // 但也要包含至少有一个用户能扫描行情（即使没配API Key）
        List<User> all = userMapper.selectList(null);
        List<User> traders = new ArrayList<>();
        List<User> fallback = new ArrayList<>();
        for (User u : all) {
            if (u.getBinanceApiKey() != null && !u.getBinanceApiKey().isBlank()) {
                // 有 API Key 的用户加入
                if (Boolean.TRUE.equals(u.getAutoTradeEnabled())) {
                    traders.add(0, u); // 开启自动交易的优先
                } else {
                    fallback.add(u); // 有Key但没开自动交易
                }
            } else if (fallback.isEmpty() && traders.isEmpty()) {
                fallback.add(u); // 至少留一个用户用于行情扫描
            }
        }
        // 合并：有Key的在前，没Key的在后
        traders.addAll(fallback);

        // [B1 模拟盘] 确保独立模拟账户(sim_g_paper)始终进入扫描，作为实时跟单模拟盘的宿主
        // （模拟账户无真实API Key, runScan 内会走 SimTradeService.simulate, 不开真实单）
        // [M3修复] 原先按硬编码 id==SIM_USER_ID(3) 判断，干净库无种子数据时 id 不固定会漏掉模拟盘；
        //   改为按 username 判断。SIM_USER_ID 常量仅作兼容保留，不再用于身份判断。
        boolean foundSim = false;
        for (User u : traders) {
            if ("sim_g_paper".equals(u.getUsername())) { foundSim = true; break; }
        }
        if (!foundSim) {
            for (User u : all) {
                if ("sim_g_paper".equals(u.getUsername())) {
                    traders.add(u);
                    break;
                }
            }
        }
        return traders;
    }

    // ==================== Run Scan ====================

    @SuppressWarnings("unchecked")
    public void runScan(User user) {
        Long userId = user.getId();

        // [B1 模拟盘] 模拟账户(auto_trade_enabled=0, 无真实API Key)只跑 G 策略模拟交易，不触碰真实资金
        // [M3修复] 按 username 判断而非硬编码 id==3；传入真实查询到的 userId 给 SimTradeService，
        //   避免模拟持仓写死 user_id=3 混入其他用户 Dashboard。
        if ("sim_g_paper".equals(user.getUsername())) {
            log.info("[SimG] 模拟盘扫描开始 (user_id={})", userId);
            Map<String, Map<String, Object>> simParams = userService.getStrategyParams(userId);
            Map<String, Object> gParams = simParams.get("G") != null ? simParams.get("G") : simParams.get("g");
            try {
                List<Map<String, Object>> simTickers = fapi.allTickers();
                Map<String, Map<String, Object>> tickers = new HashMap<>();
                for (Map<String, Object> t : simTickers) {
                    Object sym = t.get("symbol");
                    if (sym != null) tickers.put(sym.toString(), t);
                }
                simTradeService.simulate(userId, tickers, gParams);
            } catch (Exception e) {
                log.error("[SimG] 模拟盘 runScan 异常: {}", e.getMessage());
            }
            return;
        }

        RuntimeState rt = getRuntime(userId);
        Map<String, Map<String, Object>> params = userService.getStrategyParams(userId);
        Map<String, Boolean> states = userService.getStrategyStates(userId);

        // VIP 过期检查
        userService.checkVipExpiry(user);

        rt.scannerStatus = "正在扫描...";
        // 刷新BTC趋势状态(大盘过滤器)
        strategyDetector.refreshBtcTrend();
        rt.scanStartTimestamp = System.currentTimeMillis() / 1000;
        long startTime = System.currentTimeMillis();

        try {
            // 解密当前用户 API 密钥（可能为空，不影响公开行情接口）
            String apiKey = user.getBinanceApiKey() != null ? cryptoUtil.decrypt(user.getBinanceApiKey()) : "";
            String apiSecret = user.getBinanceApiSecret() != null ? cryptoUtil.decrypt(user.getBinanceApiSecret()) : "";
            boolean hasKey = apiKey != null && !apiKey.isBlank() && apiSecret != null && !apiSecret.isBlank();

            // 获取 24h ticker 全市场数据
            log.info("[scan:{}] 开始获取币安行情...", user.getUsername());
            List<Map<String, Object>> tickerList = fapi.allTickers();
            Map<String, Map<String, Object>> tickers = new HashMap<>();
            for (Map<String, Object> t : tickerList) {
                Object sym = t.get("symbol");
                if (sym != null) {
                    tickers.put(sym.toString(), t);
                }
            }
            log.info("[scan:{}] 获取到 {} 个交易对行情", user.getUsername(), tickers.size());

            // 先更新账户资产和持仓（不用等候选池跑完）
            if (hasKey) {
                updateAccountAndPositions(rt, user);
            }

            // 生成候选池
            List<Map<String, Object>> pool = candidates(tickers, user, params, states);
            rt.candidatePool = pool;

            // 更新当日盈亏和熔断状态
            double dailyLoss = getDailyLoss(user, rt);
            rt.dailyPnl = dailyLoss;
            double totalAssets = rt.accountTotalAssets != null ? rt.accountTotalAssets.doubleValue() : 0;
            rt.circuitBreaker = !Boolean.TRUE.equals(user.getCircuitBreakerOverride())
                    && totalAssets > 0 && dailyLoss <= -(totalAssets * DAILY_LOSS_CIRCUIT_BREAKER_RATIO);

            // 自动交易
            if (Boolean.TRUE.equals(user.getAutoTradeEnabled())
                    && user.getBinanceApiKey() != null && !user.getBinanceApiKey().isBlank()
                    && hasKey) {

                // 自动平仓引擎
                autoClosePositions(user, tickers, params);

                // 自动开仓
                autoOpenPositions(user, rt, pool, params, states);
            }

            rt.scannerStatus = "⏳ 倒计时";
        } catch (Exception e) {
            log.error("[scan:{}] FAPI错误: {}", user.getUsername(), e.getMessage());
            rt.scannerStatus = "行情获取失败";
        }

        rt.lastScanDuration = (System.currentTimeMillis() - startTime) / 1000.0;
        rt.nextScanTimestamp = System.currentTimeMillis() / 1000 + 120;
    }

    // ==================== Candidates Generation ====================

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> candidates(Map<String, Map<String, Object>> tickers,
                                                  User user,
                                                  Map<String, Map<String, Object>> params,
                                                  Map<String, Boolean> states) {
        List<Map<String, Object>> pool = new ArrayList<>();

        // 获取用户黑名单
        Set<String> excluded = getExcludedSet(user);

        // 计算最低成交额门槛
        double minVol = Double.MAX_VALUE;
        for (String sk : params.keySet()) {
            if (Boolean.TRUE.equals(states.get(sk.toUpperCase()))) {
                Object vol = params.get(sk).get("vol_min");
                double v = vol instanceof Number ? ((Number) vol).doubleValue() : 1e7;
                minVol = Math.min(minVol, v);
            }
        }
        if (minVol == Double.MAX_VALUE) minVol = 0;

        // 实际提交检测的币数上限（仅统计通过前置过滤的 USDT 对）。
        // [v3.14 修复] 原实现用 count++ 在循环首行计数并 break，导致只遍历 tickers 的前 601 项
        // （HashMap 顺序随机，819 个交易对里约 205 个 USDT 对根本没被检测，含合格币被漏）。
        // 改为遍历全部 ticker，仅对真正要提交检测的币计数。
        int submitted = 0;
        // 候选币暂存（并发），按 symbol -> sig 收集
        List<Map<String, Object>> concurrentPool = new java.util.concurrent.CopyOnWriteArrayList<>();
        // 固定线程池并发拉K线/检测，大幅降低扫描耗时（主因：D/E/F/G 逐币串行请求币安K线）
        // 币安/代理吞吐有限，但并发能显著压缩冷启动全量扫描时间。
        // 线程池为类级复用（getDetectPool），避免每次扫描新建/销毁线程。
        ExecutorService detectPool = getDetectPool();
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : tickers.entrySet()) {
            final String sym = entry.getKey();
            final Map<String, Object> tick = entry.getValue();

            // 快速 tiker 过滤（无网络请求）放主线程预判，不合格的直接跳过不提交任务
            if (!sym.endsWith("USDT")) continue;
            // excluded 集合已按分类处理：手动黑名单无条件排除，自动(大市值)名单由 getExcludedSet 内按开关过滤
            if (excluded.contains(sym)) continue;
            double qv0 = getDouble(tick, "quoteVolume");
            if (qv0 == 0 || qv0 < minVol) continue;

            boolean needsKlines0 = false;
            for (String sk : new String[]{"D", "E", "F", "G"}) {
                if (Boolean.TRUE.equals(states.get(sk))) { needsKlines0 = true; break; }
            }
            if (needsKlines0) {
                double klineVolMin0 = Double.MAX_VALUE;
                boolean hasG = false;
                for (String sk : new String[]{"D", "E", "F", "G"}) {
                    if (!Boolean.TRUE.equals(states.get(sk))) continue;
                    if ("G".equals(sk)) hasG = true;
                    Map<String, Object> pp = params.get(sk);
                    if (pp == null) continue;
                    Object v = pp.get("vol_min");
                    double vv = v instanceof Number ? ((Number) v).doubleValue() : 1e7;
                    if (vv < klineVolMin0) klineVolMin0 = vv;
                }
                double priceChange = getDouble(tick, "priceChangePercent");
                // G 策略(日内三罉过滤)只对有明显趋势/波动的币有价值：
                // 完全横盘的币拉K线也是浪费。启用 G 时要求 24h 涨跌幅更明显，避免滤死大部分币又保证不拉废请求。
                double minActivity = hasG ? 0.3 : 0.1;
                if (qv0 < klineVolMin0 || Math.abs(priceChange) < minActivity) continue;
            }

            // [v3.14 P1-假突破过滤] 近期高频止损币(如 JASMY 类假突破专业户)不进候选池: 近窗口内止损>=阈值的币,
            //   即使当前有信号也跳过, 避免反复同一币假突破被扫损。此为跨4h记忆性过滤, 配合下方30分钟冷却形成双重防护。
            // 仅当 G 启用时该过滤生效(假突破多发生在 G 日内多空逻辑); 其它策略不受影响。
            boolean facadeGEnabled = Boolean.TRUE.equals(states.get("G"));
            if (facadeGEnabled && isFacadeCoin(user.getId(), sym, System.currentTimeMillis())) {
                continue;
            }

            // 提交并行检测任务（每币独立，无共享可变状态）
            // 上限 800 仅作极端保护（当前全市场 USDT 永续约 770 个），正常不会触发
            if (submitted++ >= 800) {
                log.warn("[candidates:{}] 已达单轮检测上限 800，跳过剩余交易对", user.getUsername());
                break;
            }
            futures.add(detectPool.submit(() -> {
                List<Map<String, Object>> localSig = new ArrayList<>();
                for (String sk : new String[]{"A", "B", "C", "D", "E", "F", "G", "H"}) {
                    if (!Boolean.TRUE.equals(states.get(sk))) continue;
                    Map<String, Object> p = params.get(sk);
                    if (p == null) continue;
                    Map<String, Object> sig = null;
                    try {
                        sig = strategyDetector.check(sk, sym, tick, p);
                    } catch (Exception e) {
                        // [L7] 单币单策略检测失败跳过，不影响其余候选；记录关键上下文
                        log.warn("[candidates] {} {} 信号检测失败: {}", user.getUsername(), sym, e.getMessage());
                    }
                    if (sig != null) {
                        sig.put("symbol", normSymbol(sym));
                        sig.put("current_price", getDouble(tick, "lastPrice"));
                        double pr = getDouble(tick, "priceChangePercent") / 100.0;
                        // 大盘降权: BTC强势时做空信号降权, BTC弱势时做多信号降权(顺大盘优先)
                        // [方案1] G策略自带多空三重过滤(EMA趋势+量价+RSI), 不参与全局顺大盘降权, 避免被过度压制
                        String dir = (String) sig.get("direction");
                        boolean btcBull = strategyDetector.isBtcBullish();
                        boolean isG = "G".equals(sk);
                        if (!isG) {
                            if ("SHORT".equals(dir) && btcBull) {
                                pr *= 0.5;   // BTC强势 -> 做空降权
                            } else if ("LONG".equals(dir) && !btcBull) {
                                pr *= 0.5;   // BTC弱势 -> 做多降权
                            }
                        }
                        sig.put("priority", pr);
                        sig.put("trigger_time", LocalDateTime.now().toString());
                        sig.put("unopen_reason", "等待开仓");
                        localSig.add(sig);
                        break; // 每币取一个信号
                    }
                }
                if (!localSig.isEmpty()) {
                    concurrentPool.addAll(localSig);
                }
            }));
        }
        // 等待所有检测完成
        for (java.util.concurrent.Future<?> f : futures) {
            // [L7] 单任务失败不影响整体，记录摘要便于定位
            try { f.get(); } catch (Exception e) { log.warn("[candidates:{}] 检测任务异常: {}", user.getUsername(), e.getMessage()); }
        }
        // 复用线程池，此处不 shutdown（池为类级常驻）
        pool.addAll(concurrentPool);

        // 排序: 全局按 priority 降序混排(不再 SHORT 全排前面把 LONG 挤出版外 → 候选池 10 名内多空自然分布)
        List<Map<String, Object>> result = new ArrayList<>(pool);
        result.sort((a, b) -> Double.compare(getDouble(b, "priority"), getDouble(a, "priority")));
        if (result.size() > 10) result = result.subList(0, 10);
        return result;
    }

    // ==================== Auto Close Positions =====================

    /**
     * [H1修复] 加 synchronized：15s 高频平价线程(tpSlFastLoop)与 120s 扫描线程(scanLoop)会并发调用本方法，
     * 无锁时两线程可同时判断同一持仓为"应平仓"并向币安重复下单/重复归档(一笔变两笔)。
     * 同步保证同一时刻只有一个线程执行平仓判断；代价是串行化，但单用户持仓量小、可忽略。
     */
    @Transactional
    @SuppressWarnings("unchecked")
    private synchronized void autoClosePositions(User user, Map<String, Map<String, Object>> tickers,
                                     Map<String, Map<String, Object>> params) {
        Long userId = user.getId();
        List<OpenPosition> openPositions = openPositionMapper.findOpenByUserId(userId);
        if (openPositions.isEmpty()) return;
        String[] keys = apiKeysOf(user);
        if (keys == null) return;

        // 获取实时持仓
        Map<String, JsonNode> livePositions = new HashMap<>();
        boolean accountOk = false;
        try {
            JsonNode acct = fapi.account(keys[0], keys[1]);
            accountOk = true;
            JsonNode positionsNode = acct.get("positions");
            if (positionsNode != null && positionsNode.isArray()) {
                for (JsonNode p : positionsNode) {
                    double amt = p.get("positionAmt").asDouble();
                    if (amt != 0) {
                        livePositions.put(p.get("symbol").asText(), p);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[auto-close:{}] 获取持仓失败, 跳过本轮平仓判断: {}", user.getUsername(), e.getMessage());
        }

        // account 拉取失败时绝对不能误判仓位状态，直接跳过本轮
        if (!accountOk) return;

        for (OpenPosition pos : openPositions) {
            // 统一用币安全原始格式(去斜杠)做匹配，避免 slash/raw 格式不一致导致误判"无持仓"而错误清理记录
            String sym0 = rawSymbol(pos.getSymbol());
            JsonNode livePos = livePositions.get(sym0);

            if (livePos == null) {
                // 该币已无持仓（手动平/已平/强平），清理为 manual
                closePositionRecord(pos, null, "manual", null, null, userId);
                continue;
            }

            double entry = pos.getEntryPrice().doubleValue();
            double last = 0;
            // 尝试从 ticker 获取最新价
            Map<String, Object> tick = tickers.get(sym0);
            if (tick != null) {
                last = getDouble(tick, "lastPrice");
            }
            if (last == 0) {
                last = livePos.get("entryPrice").asDouble();
            }

            double amt = livePos.get("positionAmt").asDouble();
            double mg = livePos.get("initialMargin").asDouble();
            double pnl = livePos.get("unrealizedProfit").asDouble();

            // 盈亏比例用保证金口径: pnl / initialMargin * 100
            double ratio;
            if (mg != 0) {
                ratio = pnl / mg * 100;
            } else if (entry <= 0) {
                ratio = 0.0;
            } else if (amt > 0) {
                ratio = (last - entry) / entry * 100;
            } else {
                ratio = (entry - last) / entry * 100;
            }

            double tp = pos.getTpRatio() != null ? pos.getTpRatio().doubleValue() : 0;
            double sl = pos.getSlRatio() != null ? pos.getSlRatio().doubleValue() : 0;

            // 修复: tp=0 或 sl=0 时从策略参数现取 (修复大小写不匹配 bug)
            if ((tp == 0 || sl == 0) && pos.getStrategy() != null) {
                String sk = pos.getStrategy().toUpperCase();
                Map<String, Object> sp = params.get(sk);
                if (sp != null) {
                    if (tp == 0) {
                        Object tpObj = sp.get("tp_ratio");
                        if (tpObj instanceof Number) tp = ((Number) tpObj).doubleValue();
                    }
                    if (sl == 0) {
                        Object slObj = sp.get("sl_ratio");
                        if (slObj instanceof Number) sl = ((Number) slObj).doubleValue();
                    }
                }
            }

            double qty = Math.abs(amt);
            if (qty <= 0) continue;

            String side = amt > 0 ? "SELL" : "BUY";
            // 双向持仓模式(Hedge): 平仓必须带对应的 positionSide (LONG/SHORT); 单向传 BOTH
            String positionSide = isHedge(user) ? ("LONG".equalsIgnoreCase(pos.getDirection()) ? "LONG" : "SHORT") : "BOTH";

            // 触发止盈或止损
            boolean shouldClose = false;
            String reason = null;

            // [v3.6 G策略动态参考位优先] 当持仓带 defense_price/target_price 时，用结构性价位替代固定百分比止盈止损：
            //   止损：现价跌破/升破 防守位(defense)；止盈：现价触及 目标位(target)。
            //   参考位缺失或与方向不符时，自动退回固定 tp_ratio/sl_ratio（下方原有分支兜底）。
            boolean isLongPos = pos.getDirection() != null && "LONG".equalsIgnoreCase(pos.getDirection());
            boolean gDynamic = pos.getStrategy() != null && "G".equalsIgnoreCase(pos.getStrategy())
                    && pos.getDefensePrice() != null && pos.getTargetPrice() != null
                    && pos.getDefensePrice().doubleValue() > 0 && pos.getTargetPrice().doubleValue() > 0;
            if (gDynamic) {
                double defP = pos.getDefensePrice().doubleValue();
                double tgtP = pos.getTargetPrice().doubleValue();
                if (isLongPos) {
                    if (last <= defP) { // 多单跌破防守位 -> 止损
                        log.info("[auto-close:{}] {} G动态止损 现价{}<={} 防守位", user.getUsername(), sym0, fmt(last), fmt(defP));
                        shouldClose = true; reason = "sl";
                    } else if (last >= tgtP) { // 多单触及目标位 -> 止盈
                        log.info("[auto-close:{}] {} G动态止盈 现价{}>={} 目标位", user.getUsername(), sym0, fmt(last), fmt(tgtP));
                        shouldClose = true; reason = "tp";
                    }
                } else {
                    if (last >= defP) { // 空单升破防守位 -> 止损
                        log.info("[auto-close:{}] {} G动态止损 现价{}>={} 防守位", user.getUsername(), sym0, fmt(last), fmt(defP));
                        shouldClose = true; reason = "sl";
                    } else if (last <= tgtP) { // 空单触及目标位 -> 止盈
                        log.info("[auto-close:{}] {} G动态止盈 现价{}<={} 目标位", user.getUsername(), sym0, fmt(last), fmt(tgtP));
                        shouldClose = true; reason = "tp";
                    }
                }
            }

            // 固定比例止盈/止损（G策略无有效参考位时兜底，A-F 策略一直走这里）
            // [v3.8 价格止损] G 策略统一用“价格跌幅”口径止损（用户直觉：价格跌到 sl% 才平），
            //   避免 20x 杠杆下保证金 ratio 达 -15% 其实价格只跌 0.75% 就被无脑扫损。
            //   A-F 策略维持原保证金收益率口径（ratio）不变。
            boolean isGStrat = pos.getStrategy() != null && "G".equalsIgnoreCase(pos.getStrategy());
            if (!shouldClose && isGStrat && sl < 0 && entry > 0) {
                // 价格口径涨跌幅: 多单=(last-entry)/entry, 空单=(entry-last)/entry
                double pricePct = isLongPos ? (last - entry) / entry * 100 : (entry - last) / entry * 100;

                // [H4修复] ATR自适应止损价优先(仅替代"固定百分比止损"，不影响上面 gDynamic 的结构性防守位)：
                //   - defense_price：更近的结构性主止损，由 gDynamic 分支优先判断；
                //   - atr_stop_price：开仓时信号侧落库的 2×ATR 缓冲止损价(更宽、防插针)，作为固定止损的最后防线。
                //   原先该字段持久化后从未被读取(H4死数据)；现优先用它触发止损，无该值才退回现算 ATR/百分比逻辑。
                BigDecimal atrStopDec = pos.getAtrStopPrice();
                if (atrStopDec != null && atrStopDec.doubleValue() > 0) {
                    double atrStopP = atrStopDec.doubleValue();
                    boolean atrStopHit = isLongPos ? (last <= atrStopP) : (last >= atrStopP);
                    if (atrStopHit) {
                        log.info("[auto-close:{}] {} G-ATR止损价触发 现价{} {} {} (ATR缓冲最后防线)",
                                user.getUsername(), sym0, String.format("%.6g", last),
                                isLongPos ? "<=" : ">=", String.format("%.6g", atrStopP));
                        shouldClose = true;
                        reason = "sl";
                    }
                }

                if (!shouldClose) {
                // [v3.13.1 P0-G ATR缓冲] G策略价格止损前叠加 ATR 波动缓冲(与 A-F 策略保护机制对齐, 但用价格口径):
                //   妖币正常插针往往瞬间跌超固定 sl(-5%/-15%), 若偏离开仓价仍在 N×ATR(1h) 范围内则判定为波动而非趋势反转, 暂不扫损。
                //   仅在固定止损位触及但处于 ATR 带宽内时生效; 持续突破 ATR 上限或 ATR 计算失败则正常止损。
                boolean gAtrProtectHit = false;
                if (pricePct <= sl) {
                    double gBreach = -pricePct; // 当前亏损幅度(正数)
                    try {
                        JsonNode gk = fapi.klines(sym0, "1h", 120);
                        if (gk != null && gk.isArray() && gk.size() >= 16) {
                            int gn = gk.size();
                            double[] gHigh = new double[gn], gLow = new double[gn];
                            double[] gClose = new double[gn];
                            for (int gi = 0; gi < gn; gi++) {
                                gHigh[gi] = gk.get(gi).get(2).asDouble();
                                gLow[gi] = gk.get(gi).get(3).asDouble();
                                gClose[gi] = gk.get(gi).get(4).asDouble();
                            }
                            double gAtr = TradeMath.atrLast(gHigh, gLow, gClose, 14, 0);
                            if (gAtr > 0) {
                                // ATR 带宽按 1h ATR 相对开仓价折算成百分比
                                double gAtrPct = gAtr / entry * 100.0;
                                // 允许 N×ATR 的插针波动, 带宽上限兜底为 |sl| 的 2 倍(避免无限放大)
                                double gTolerance = Math.abs(sl) * 2.0;
                                if (gBreach >= (-sl) && gBreach < Math.min(gAtrPct * ATR_PROTECT_MULT, gTolerance)) {
                                    gAtrProtectHit = true;
                                    log.info("[auto-close:{}] {} G-ATR保护: 跌幅{}%触及sl={}%但仍在{}xATR({}%)内, 判定插针暂不扫损",
                                            user.getUsername(), sym0, String.format("%.2f", gBreach), sl,
                                            ATR_PROTECT_MULT, String.format("%.2f", gAtrPct * ATR_PROTECT_MULT));
                                }
                            }
                        }
                    } catch (Exception gAtrErr) {
                        log.warn("[auto-close:{}] {} G-ATR计算失败, 退固定止损: {}", user.getUsername(), sym0, gAtrErr.getMessage());
                    }
                }
                if (!gAtrProtectHit && pricePct <= sl) { // 价格跌幅达到 sl%(如 -15) 才止损
                    log.info("[auto-close:{}] {} G价格止损 价格跌幅={}% <= sl={}% (entry={},last={})",
                            user.getUsername(), sym0, String.format("%.2f", pricePct), sl,
                            String.format("%.6g", entry), String.format("%.6g", last));
                    shouldClose = true;
                    reason = "sl";
                }
                } // end if(!shouldClose) —— 无有效 atr_stop_price 时退回现算 ATR/百分比止损
            } else if (!shouldClose && tp > 0 && ratio >= tp) {
                log.info("[auto-close:{}] {} 止盈 ratio={}% >= tp={}", user.getUsername(), sym0, String.format("%.2f", ratio), tp);
                shouldClose = true;
                reason = "tp";
            } else if (!shouldClose && sl < 0 && ratio <= sl) {
                // [v3.12 ATR自适应止损保护] 固定比例止损前叠加ATR缓冲:
                //   妖币波动剧烈, 固定 sl_ratio 易被瞬时插针打掉。当价格跌幅已触及固定止损位,
                //   但偏离开仓价仍在 N 倍ATR(14) 波动范围内时, 判定为正常波动而非趋势反转, 暂不扫损。
                //   仅 A-F 非G策略走此保护; G 策略已用价格口径+G动态防守位, 不在此叠加。
                //   命中ATR保护时仅记录日志(不置 shouldClose), 等价格持续突破 ATR 上限后才真正止损。
                boolean atrProtectHit = false;
                boolean isGStrat2 = pos.getStrategy() != null && "G".equalsIgnoreCase(pos.getStrategy());
                if (!isGStrat2 && entry > 0) {
                    double priceMove = isLongPos ? (last - entry) / entry * 100
                                                : (entry - last) / entry * 100; // 价格口径跌幅(多空统一为负值亏损方向)
                    try {
                        JsonNode kl = fapi.klines(sym0, "1h", 80);
                        if (kl != null && kl.isArray() && kl.size() >= 16) {
                            int n = kl.size();
                            double atrSum = 0;
                            for (int i = 1; i < n; i++) {
                                double hi  = kl.get(i).get(2).asDouble();
                                double lo  = kl.get(i).get(3).asDouble();
                                double pc  = kl.get(i - 1).get(4).asDouble();
                                double tr1 = hi - lo;
                                double tr2 = Math.abs(hi - pc);
                                double tr3 = Math.abs(lo - pc);
                                atrSum += Math.max(tr1, Math.max(tr2, tr3));
                            }
                            double atr = atrSum / (n - 1);
                            // ATR保护: 若价格跌幅 尚未达到 atr倍数(按1h ATR相对开仓价折算) 视为插针
                            //   阈值: atrPct = atr / entry * 100; 允许 2.5 倍 ATR 的瞬时波动
                            double atrPct = atr / entry * 100.0;
                            double tolerance = Math.abs(sl) * 1.5; // 兜底: 保护带宽上限(避免无限放大)
                            double breachPct = -priceMove; // 当前亏损幅度(正数)
                            if (atrPct > 0 && breachPct >= (-sl) && breachPct < Math.min(atrPct * ATR_PROTECT_MULT, tolerance)) {
                                atrProtectHit = true;
                                log.info("[auto-close:{}] {} ATR保护: 跌幅{}%已触及sl={}%但仍在{}xATR({}%)内, 判定插针不扫损",
                                        user.getUsername(), sym0, String.format("%.2f", breachPct), sl,
                                        ATR_PROTECT_MULT, String.format("%.2f", atrPct * ATR_PROTECT_MULT));
                            }
                        }
                    } catch (Exception atrErr) {
                        log.warn("[auto-close:{}] {} ATR计算失败, 退固定止损: {}", user.getUsername(), sym0, atrErr.getMessage());
                    }
                }
                if (!atrProtectHit) {
                    log.info("[auto-close:{}] {} 止损 ratio={}% <= sl={}", user.getUsername(), sym0, String.format("%.2f", ratio), sl);
                    shouldClose = true;
                    reason = "sl";
                }
            }

            // 持仓超时检查（最长持仓48小时）
            if (pos.getOpenedAt() != null) {
                long holdHours = java.time.Duration.between(pos.getOpenedAt(), LocalDateTime.now()).toHours();
                if (holdHours >= 48) {
                    log.info("[auto-close:{}] {} 持仓超时{}h, 自动平仓", user.getUsername(), sym0, holdHours);
                    shouldClose = true;
                    reason = "timeout";
                }
            }

            // ============ G策略持仓风控升级状态机 (risk_escalation) ============
            // 仅在未触发平仓信号时评估, 多单: NONE->DEFENSE(破EMA20)->RISK(破EMA60); 空单对称
            // 目的: 复现人工研判的"多单防守/多单风险变大需保护"盘中升级提示
            if (!shouldClose && pos.getStrategy() != null
                    && "G".equalsIgnoreCase(pos.getStrategy())) {
                try {
                    Map<String, Object> sp = params.get("G");
                    boolean escalationOn = sp == null || getParamDouble(sp, "risk_escalation") != 0;
                    if (escalationOn) {
                        JsonNode kl = fapi.klines(sym0, "1h", 80);
                        if (kl != null && kl.isArray() && kl.size() >= 60) {
                            double[] closes = new double[kl.size()];
                            for (int i = 0; i < kl.size(); i++) {
                                closes[i] = kl.get(i).get(4).asDouble();
                            }
                            double e20 = emaVal(closes, 20);
                            double e60 = emaVal(closes, 60);
                            String curRisk = pos.getRiskState() == null ? "NONE" : pos.getRiskState();
                            String newRisk = curRisk;
                            String op = "";
                            if (pos.getDirection() != null && "LONG".equalsIgnoreCase(pos.getDirection())) {
                                // 多单: 破EMA60=风险变大; 破EMA20=防守
                                if (last < e60) { newRisk = "RISK"; op = "多单风险变大需注意保护"; }
                                else if (last < e20) { newRisk = "DEFENSE"; op = "多单防守"; }
                                else { newRisk = "NONE"; }
                            } else {
                                // 空单对称: 站上EMA60=风险变大; 站上EMA20=防守
                                if (last > e60) { newRisk = "RISK"; op = "空单风险变大需注意保护"; }
                                else if (last > e20) { newRisk = "DEFENSE"; op = "空单防守"; }
                                else { newRisk = "NONE"; }
                            }
                            // 状态升级/跳变时记录并推送(写入operations_log), 避免每轮重复刷
                            if (!newRisk.equals(curRisk)) {
                                pos.setRiskState(newRisk);
                                openPositionMapper.updateById(pos);
                                String actionTxt = op.isEmpty() ? ("风控状态复位 " + curRisk + "->NONE") : ("风控升级 " + curRisk + "->" + newRisk + " " + op);
                                log.warn("[风控:{}] {} {} EMA20={} EMA60={} 现价={} | {}",
                                        user.getUsername(), sym0, pos.getDirection(),
                                        String.format("%.4g", e20), String.format("%.4g", e60),
                                        String.format("%.4g", last), actionTxt);
                                try {
                                    OperationLog ol = new OperationLog();
                                    ol.setOperatorId(userId);
                                    ol.setOperator("yaob-engine");
                                    ol.setAction("RISK_ESCALATION");
                                    ol.setTargetUsername(user.getUsername());
                                    ol.setDetail(sym0 + " " + pos.getDirection() + " | " + actionTxt
                                            + " | EMA20=" + String.format("%.4g", e20)
                                            + " EMA60=" + String.format("%.4g", e60)
                                            + " 现价=" + String.format("%.4g", last)
                                            + " 开仓=" + String.format("%.4g", entry));
                                    ol.setCreatedAt(LocalDateTime.now());
                                    operationLogMapper.insert(ol);
                                } catch (Exception logErr) {
                                    log.warn("[风控:{}] 记录操作日志失败: {}", user.getUsername(), logErr.getMessage());
                                }
                            }
                        }
                    }
                } catch (Exception escErr) {
                    log.warn("[风控:{}] {} 状态机评估失败: {}", user.getUsername(), sym0, escErr.getMessage());
                }
            }
            // ============ 风控状态机结束 ============

            if (shouldClose) {
                try {
                    fapi.closePosition(sym0, qty, side, positionSide, keys[0], keys[1]);
                    log.info("[auto-close:{}] {} 已平 {} ({})", user.getUsername(), sym0, qty, side);
                    
                    // 部分成交处理：平仓后重新查询实际持仓，判断是否完全平仓
                    boolean fullyClosed = true;
                    double remainingQty = 0;
                    try {
                        JsonNode acctAfter = fapi.account(keys[0], keys[1]);
                        JsonNode posAfter = acctAfter.get("positions");
                        if (posAfter != null && posAfter.isArray()) {
                            for (JsonNode p : posAfter) {
                                if (sym0.equals(p.get("symbol").asText())) {
                                    double amtAfter = p.get("positionAmt").asDouble();
                                    if (Math.abs(amtAfter) > 0.0001) {
                                        fullyClosed = false;
                                        remainingQty = Math.abs(amtAfter);
                                    }
                                    break;
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.warn("[auto-close:{}] {} 平仓后查询持仓失败，按已平处理: {}", user.getUsername(), sym0, e.getMessage());
                    }
                    
                    if (fullyClosed) {
                        // 完全平仓，归档记录
                        // [止损冷却] 止损平仓后记录该币冷却截止时间, 短期内禁止再次开仓(避免同一币反复止损)
                        if ("sl".equals(reason)) {
                            slCooldownEnds.put(slKey(userId, sym0), System.currentTimeMillis() + SL_COOLDOWN_MS);
                            log.info("[auto-close:{}] {} 止损冷却计时 {} 分钟(按用户隔离)", user.getUsername(), sym0, SL_COOLDOWN_MS / 60000);

                            // [v3.14 P1-假突破过滤] 记录本次止损时间戳, 统计近窗口内高频止损次数
                            recordSlFreq(userId, sym0, System.currentTimeMillis());
                        }
                        closePositionRecord(pos, BigDecimal.valueOf(last), reason,
                                BigDecimal.valueOf(pnl), BigDecimal.valueOf(ratio), userId);
                    } else {
                        // 部分成交：更新持仓数量，保持 OPEN 状态，下次扫描继续处理
                        log.warn("[auto-close:{}] {} 部分成交, 剩余 {} 张, 保持持仓", user.getUsername(), sym0, remainingQty);
                        pos.setQty(BigDecimal.valueOf(remainingQty));
                        openPositionMapper.updateById(pos);
                    }
                } catch (Exception e) {
                    log.error("[auto-close:{}] {} 平仓失败: {}", user.getUsername(), sym0, e.getMessage());
                }
            }
        }
    }

    @Transactional
    private void closePositionRecord(OpenPosition pos, BigDecimal closePrice, String reason,
                                      BigDecimal pnl, BigDecimal pnlRatio, Long userId) {
        // 委托给独立的 PositionCloseService：其 @Transactional 能被 Spring 代理正确拦截，
        // 保证关闭持仓 + 归档流水 + 更新统计三者原子性（自调用不生效，故拆出）。
        positionCloseService.closePositionRecord(pos, closePrice, reason, pnl, pnlRatio, userId);
    }

    public void updateStrategyStats(Long userId, String strategy, String reason, BigDecimal pnl) {
        positionCloseService.updateStrategyStats(userId, strategy, reason, pnl);
    }

    // ==================== Auto Open Positions ====================

    private double getDailyLoss(User user, RuntimeState rt) {
        Long userId = user.getId();
        double realized = 0;
        try {
            LocalDateTime todayStart = LocalDateTime.now().withHour(0).withMinute(0).withSecond(0).withNano(0);
            // 由数据库直接聚合当日已实现盈亏，避免全部历史流水拉回内存过滤
            BigDecimal sum = tradeHistoryMapper.sumRealizedPnlSince(userId, todayStart);
            if (sum != null) {
                realized = sum.doubleValue();
            }
        } catch (Exception e) {
            log.warn("查询当日已实现亏损失败: {}", e.getMessage());
        }
        // 当前实盘持仓的浮动盈亏（unrealizedProfit）
        double unrealized = 0;
        try {
            String[] keys = apiKeysOf(user);
            if (keys != null) {
                JsonNode acct = fapi.account(keys[0], keys[1]);
                if (acct != null && acct.has("positions") && acct.get("positions").isArray()) {
                    for (JsonNode p : acct.get("positions")) {
                        double amt = p.has("positionAmt") ? p.get("positionAmt").asDouble() : 0;
                        if (amt == 0) continue;
                        double upnl = p.has("unrealizedProfit") && !p.get("unrealizedProfit").isNull()
                                ? p.get("unrealizedProfit").asDouble() : 0;
                        unrealized += upnl;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("查询当日浮动盈亏失败: {}", e.getMessage());
        }
        if (rt != null) {
            rt.realizedPnl = realized;
            rt.unrealizedPnl = unrealized;
        }
        return realized + unrealized;
    }

    // 是否双向持仓模式(Hedge): 用户 positionMode=hedge 时启用 LONG/SHORT 方向单
    private boolean isHedge(User user) {
        return user != null && "hedge".equalsIgnoreCase(user.getPositionMode());
    }

    @SuppressWarnings("unchecked")
    private void autoOpenPositions(User user, RuntimeState rt,
                                    List<Map<String, Object>> pool,
                                    Map<String, Map<String, Object>> params,
                                    Map<String, Boolean> states) {
        Long userId = user.getId();
        String[] keys = apiKeysOf(user);
        if (keys == null) return;

        // 单日亏损熔断检查
        double dailyLoss = getDailyLoss(user, rt);
        double totalAssets = rt.accountTotalAssets != null ? rt.accountTotalAssets.doubleValue() : 0;
        double maxDailyLoss = totalAssets * DAILY_LOSS_CIRCUIT_BREAKER_RATIO; // 5% 熔断(与 DAILY_LOSS_CIRCUIT_BREAKER_RATIO=0.05 一致)
        // [v3.6] 手动熔断解除开关 circuit_breaker_override：管理员可临时强制解除熔断恢复交易（1=恢复）。
        boolean breakerOverride = Boolean.TRUE.equals(user.getCircuitBreakerOverride());
        if (!breakerOverride && totalAssets > 0 && dailyLoss <= -maxDailyLoss) {
            log.warn("[auto-trade:{}] 单日亏损 {}U 超过熔断线 {}U, 停止开仓", user.getUsername(), String.format("%.2f", dailyLoss), String.format("%.2f", -maxDailyLoss));
            return;
        }

        // [v3.12] 二级熔断: 周亏损检查(近7日已实现盈亏, 相对当前总资产)
        if (!breakerOverride && totalAssets > 0) {
            try {
                LocalDateTime weekStart = LocalDateTime.now().minusDays(7);
                BigDecimal weekPnl = tradeHistoryMapper.sumRealizedPnlSince(userId, weekStart);
                if (weekPnl != null) {
                    double weekLoss = weekPnl.doubleValue();
                    if (weekLoss <= -(totalAssets * WEEKLY_LOSS_CIRCUIT_BREAKER_RATIO)) {
                        log.warn("[auto-trade:{}] 近7日亏损 {}U 超过周熔断线 {}U, 停止开仓",
                                user.getUsername(), String.format("%.2f", weekLoss),
                                String.format("%.2f", -(totalAssets * WEEKLY_LOSS_CIRCUIT_BREAKER_RATIO)));
                        return;
                    }
                }
            } catch (Exception e) {
                log.warn("[auto-trade:{}] 周熔断检查失败: {}", user.getUsername(), e.getMessage());
            }
        }

        // [v3.12] 三级熔断: 账户历史峰值回撤检查(Redis 持久化账户峰值, 较峰值最大回撤20%停开仓)
        if (!breakerOverride && totalAssets > 0) {
            try {
                String peakKey = "yaob:peak:acc:" + userId;
                String peakStr = redisTemplate.opsForValue().get(peakKey);
                double peak = 0;
                if (peakStr != null && !peakStr.isBlank()) {
                    peak = Double.parseDouble(peakStr);
                }
                if (totalAssets > peak) {
                    peak = totalAssets;
                    redisTemplate.opsForValue().set(peakKey, String.valueOf(peak));
                } else if (peak > 0) {
                    double dd = (peak - totalAssets) / peak; // 回撤比例 0..1
                    if (dd >= DRAWDOWN_CIRCUIT_BREAKER_RATIO) {
                        log.warn("[auto-trade:{}] 账户回撤 {}% >= {}%, 峰值 {}U 现 {}U, 停止开仓",
                                user.getUsername(), String.format("%.1f", dd * 100), String.format("%.1f", DRAWDOWN_CIRCUIT_BREAKER_RATIO * 100),
                                String.format("%.2f", peak), String.format("%.2f", totalAssets));
                        return;
                    }
                }
            } catch (Exception e) {
                log.warn("[auto-trade:{}] 回撤熔断检查失败: {}", user.getUsername(), e.getMessage());
            }
        }

        // 总持仓上限检查
        int currentPositions = openPositionMapper.findOpenByUserId(userId).size();
        int maxTotalPositions = 15; // 最大同时持仓15个

        // 当前持仓币种集合
        Set<String> held = new HashSet<>();
        boolean accountOk2 = false;
        try {
            JsonNode acct = fapi.account(keys[0], keys[1]);
            accountOk2 = true;
            JsonNode positionsNode = acct.get("positions");
            if (positionsNode != null && positionsNode.isArray()) {
                for (JsonNode p : positionsNode) {
                    if (p.get("positionAmt").asDouble() != 0) {
                        held.add(p.get("symbol").asText());
                    }
                }
            }
        } catch (Exception e) {
            // account 拉取失败时不阻断开仓，但 held 为空可能导致重复开仓
            // 补充：从数据库 open_positions 获取已持仓币种作为兜底
            log.warn("[auto-trade:{}] 获取实盘持仓失败, 从数据库补全: {}", user.getUsername(), e.getMessage());
        }
        // account 拉取失败时从数据库补全已持仓币种，防止重复开仓
        if (!accountOk2) {
            for (OpenPosition op : openPositionMapper.findOpenByUserId(userId)) {
                held.add(rawSymbol(op.getSymbol()));
            }
        }

        double avail = rt.availableMargin != null ? rt.availableMargin.doubleValue() : 0;
        double openMargin = user.getOpenMargin() != null ? user.getOpenMargin().doubleValue() : 5.0;
        int leverage = user.getLeverage() != null ? user.getLeverage() : 5;
        // [v3.7.1 H策略专属] 账户总资产(币安 totalMarginBalance)用于 H 保证金计算
        double accountTotal = rt.accountTotalAssets != null ? rt.accountTotalAssets.doubleValue() : 0;

        // [v3.15 组合层敞口] 以「当前已占用保证金」为预算起点，所有策略共用同一份额度。
        // 统计失败时按 0 处理：宁可少拦（此时 avail 的逐笔扣减仍然有效），也不要因统计异常导致完全不开仓。
        double usedMargin = 0;
        try {
            for (OpenPosition op0 : openPositionMapper.findOpenByUserId(userId)) {
                usedMargin += marginOf(op0);
            }
        } catch (Exception e) {
            log.warn("[auto-trade:{}] 统计已用保证金失败, 按 0 处理: {}", user.getUsername(), e.getMessage());
        }
        double marginCap = resolveMarginCap(accountTotal);
        double addedMargin = 0;

        List<String> opened = new ArrayList<>();
        // [v3.14 参数防呆] 记录本轮已告警过的非法参数策略，避免同一策略的多个候选重复刷日志
        Set<String> invalidParamStrategies = new HashSet<>();
        int maxOpen = Math.min(5, Math.min(pool.size(), maxTotalPositions - currentPositions)); // [扩量] 每轮开仓5 更激进
        if (currentPositions >= maxTotalPositions) {
            log.info("[auto-trade:{}] 已达最大持仓数{}, 跳过开仓", user.getUsername(), maxTotalPositions);
            return;
        }
        for (int i = 0; i < maxOpen; i++) {
            Map<String, Object> cand = pool.get(i);
            String sym0 = rawSymbol(cand.get("symbol").toString());

            // [v3.7.1 H策略专属杠杆/保证金] H 策略每笔仓位 = 账户总资产 × 25%，杠杆固定 150x
            boolean isH = cand.get("strategy") != null
                    && "H".equalsIgnoreCase(cand.get("strategy").toString());
            double effOpenMargin = isH ? accountTotal * 0.25 : openMargin;
            int effLeverage = isH ? 150 : leverage;

            // [v3.13.1 P0-G杠杆封顶] G策略(日内多空)高配杠杆20x会导致价格仅跌~5%即爆仓, 止损形同虚设。
            //   G 是价格口径止损(固定 -5%~-15%), 杠杆必须与止损带宽匹配: 封顶 5x, 保证价格跌到止损位前
            //   账户保证金仍有充足缓冲(5x 下价格反向 20% 才爆仓, 远大于 sl 带宽)。仅作用于 G, 不影响 H(150x) 与其他策略。
            boolean isGStratLev = cand.get("strategy") != null
                    && "G".equalsIgnoreCase(cand.get("strategy").toString());
            if (isGStratLev && effLeverage > G_LEVERAGE_CAP) {
                log.info("[auto-trade:{}] {} G策略杠杆封顶 {}x -> {}x (防价格止损前爆仓)",
                        user.getUsername(), rawSymbol(cand.get("symbol").toString()), effLeverage, G_LEVERAGE_CAP);
                effLeverage = G_LEVERAGE_CAP;
            }

            if (held.contains(sym0)) continue;

            // [v3.14 参数防呆] 止盈止损参数非法时，跳过该策略本轮全部开仓，绝不静默替换。
            // 旧逻辑是在「已下单之后」把 sl=-86 悄悄改成 -2.5 写入 open_positions，造成两个后果：
            //   ① 界面显示的止损(-86%) ≠ 实际执行的止损(-2.5%)，用户按前者评估风险，按后者被平仓；
            //   ② 该值还参与下方「单笔风险上限」计算（thisRisk = margin × |sl|），参数一错风控判断同样失真。
            // 现在把校验前移到下单之前：宁可不开仓，也不能用一套用户没同意过的参数开仓。
            String candSk = cand.get("strategy") == null
                    ? "" : cand.get("strategy").toString().toUpperCase();
            Map<String, Object> candParams = params.get(candSk);
            if (candParams != null) {
                double cTp = getParamDouble(candParams, "tp_ratio");
                double cSl = getParamDouble(candParams, "sl_ratio");
                boolean slBad = !(cSl < 0 && cSl >= -60.0);
                boolean tpBad = !(cTp > 0);
                if (slBad || tpBad) {
                    cand.put("unopen_reason", String.format("参数非法(tp=%s, sl=%s)", fmt(cTp), fmt(cSl)));
                    if (invalidParamStrategies.add(candSk)) {
                        log.error("[auto-trade:{}] 策略{} 止盈止损参数非法(tp={}, sl={})，"
                                        + "已跳过该策略本轮全部开仓。请到「策略配置」页修正（止损须在 -60% ~ -0.1% 之间）。",
                                user.getUsername(), candSk, cTp, cSl);
                    }
                    continue;
                }
            }

            // [止损冷却] 该币止损平仓后处于冷却期内, 跳过开仓(避免同一币反复止损)[H2] 按用户隔离
            Long end = slCooldownEnds.get(slKey(userId, sym0));
            if (end != null && end > System.currentTimeMillis()) {
                cand.put("unopen_reason", String.format("止损冷却中(剩%d分)", (end - System.currentTimeMillis()) / 60000 + 1));
                log.info("[auto-trade:{}] {} 止损冷却中, 跳过开仓", user.getUsername(), sym0);
                continue;
            }

            // 保证金门槛 (H策略用专属保证金=总资产×25%, 其他用用户 openMargin)
            if (avail < effOpenMargin) {
                cand.put("unopen_reason", String.format("保证金不足(%.2f<%.2f)", avail, effOpenMargin));
                continue;
            }

            // [v3.15 组合层敞口] 所有策略共用一份保证金预算：
            // 已用(存量持仓) + 本轮已开 + 本笔 若超过「总资产 × 比例上限」则停止本轮开仓。
            // 空仓时强制放行第一笔，避免账户较小时比例上限把开仓彻底卡死。
            if (marginCap > 0) {
                double committed = usedMargin + addedMargin;
                boolean isFirstPosition = committed <= 1e-9;
                if (!isFirstPosition && committed + effOpenMargin > marginCap) {
                    cand.put("unopen_reason", String.format("组合敞口上限(已用%.2f+本轮%.2f+本笔%.2f>上限%.2f)",
                            usedMargin, addedMargin, effOpenMargin, marginCap));
                    log.info("[auto-trade:{}] 组合敞口已达上限: 已用 {}+本轮 {}+本笔 {} > 上限 {}"
                                    + "（总资产 {} × {}），停止本轮后续开仓",
                            user.getUsername(), fmt(usedMargin), fmt(addedMargin),
                            fmt(effOpenMargin), fmt(marginCap), fmt(accountTotal), maxTotalMarginRatio);
                    break;
                }
            }

            // [v3.4 单笔风险上限] 本仓最大止损额 = effOpenMargin * |sl_ratio|% 
            // 方案B：上限 = max(总资产*1%, effOpenMargin档位对应风险) —— 保证单仓能按用户设定的开仓档位正常开，
            // 仅当 effOpenMargin 档位远超账户承受能力(总资产过小)时才拦截，避免小账户被 1% 上限误伤导致永不开仓。
            double totalAssetsNow = rt.accountTotalAssets != null ? rt.accountTotalAssets.doubleValue() : 0;
            String riskStrat = String.valueOf(cand.get("strategy"));
            Map<String, Object> riskP = params.get(riskStrat.toUpperCase());
            double riskSlRatio = 0;
            if (riskP != null) riskSlRatio = getParamDouble(riskP, "sl_ratio");
            double thisRisk = effOpenMargin * Math.abs(riskSlRatio) / 100.0;
            // [C5-3修复] 原 minRiskFloor 与 thisRisk 表达式完全相同，导致 max(...) >= thisRisk 恒成立、判断永 false。
            // 新口径：单笔风险上限 = min(账户总资产×1%, 用户风险档位×总资产)，并设正数下限 0.01U；
            // 用户档位当前无独立配置字段，沿用产品既定 1%（USER_RISK_PCT_CAP），小账户按此硬上限保护。
            double userRiskPctCap = USER_RISK_PCT_CAP;
            double maxSingleRisk = calcMaxSingleRisk(totalAssetsNow, userRiskPctCap);
            if (isSingleRiskExceeded(thisRisk, totalAssetsNow, userRiskPctCap)) {
                cand.put("unopen_reason", String.format("单笔风险超限(%s>%s)", fmt(thisRisk), fmt(maxSingleRisk)));
                log.warn("[auto-trade:{}] {} 单笔风险超限 止损额={} > 上限={}, 跳过", user.getUsername(), sym0, fmt(thisRisk), fmt(maxSingleRisk));
                continue;
            }

            String side = "SHORT".equals(cand.get("direction")) ? "SELL" : "BUY";            double price = getDouble(cand, "current_price");

            try {
                // 资金费率过滤：费率绝对值超过0.1%跳过（避免极端费率）
                try {
                    JsonNode fr = fapi.fundingRate(sym0);
                    if (fr != null && fr.has("lastFundingRate")) {
                        double rate = Double.parseDouble(fr.get("lastFundingRate").asText());
                        if (Math.abs(rate) > 0.003) { // [v3.4 放宽费率门槛 0.1%->0.3%]
                            log.info("[auto-trade:{}] {} 资金费率过高, 跳过", user.getUsername(), sym0);
                            cand.put("unopen_reason", String.format("资金费率过高(%.4f)", rate));
                            continue;
                        }
                    }
                } catch (Exception e) {
                    // 获取费率失败不阻断
                }

                // 设置杠杆: 若配置/固定杠杆超过该币种最大杠杆上限, 自动降级到上限(避免 FAPI 400 "Leverage N is not valid")
                // [v3.7.1 H策略专属] effLeverage 已在循环开头定义 (H=150x, 其他=用户杠杆)
                try {
                    int maxLev = fapi.getMaxLeverage(sym0, keys[0], keys[1]);
                    if (maxLev > 0 && effLeverage > maxLev) {
                        effLeverage = maxLev;
                        log.info("[auto-trade:{}] {} 配置杠杆{}x超上限{}x, 自动降级为{}x", user.getUsername(), sym0, effLeverage > maxLev ? effLeverage : leverage, maxLev, maxLev);
                    }
                } catch (Exception e) {
                    log.warn("[auto-trade:{}] 查询 {} 最大杠杆失败: {}", user.getUsername(), sym0, e.getMessage());
                }
                // 按实际生效杠杆计算数量, 保证保证金占用与 effOpenMargin 一致
                double qty = price > 0 ? effOpenMargin * effLeverage / price : 0;
                if (qty <= 0) continue;
                fapi.setLeverage(sym0, effLeverage, keys[0], keys[1]);
                // 双向持仓模式(Hedge): 开仓必须带对应的 positionSide (LONG/SHORT); 单向传 BOTH
                String posSide = isHedge(user) ? ("SHORT".equals(cand.get("direction")) ? "SHORT" : "LONG") : "BOTH";
                JsonNode orderResult = fapi.newOrder(sym0, side, qty, posSide, keys[0], keys[1]);
                // 尝试从订单响应获取实际成交价
                double actualPrice = price;
                if (orderResult != null && orderResult.has("avgPrice")) {
                    try {
                        actualPrice = Double.parseDouble(orderResult.get("avgPrice").asText());
                        if (actualPrice <= 0) actualPrice = price;
                    } catch (Exception e) { /* 用ticker价格兜底 */ }
                }
                opened.add(sym0);
                avail -= effOpenMargin;
                rt.availableMargin = BigDecimal.valueOf(avail);
                addedMargin += effOpenMargin; // [v3.15] 同步累加本轮已占用，供后续候选做预算判断

                // 记录持仓
                String strategy = cand.get("strategy").toString();
                String sk = strategy.toUpperCase();
                Map<String, Object> sp = params.get(sk);
                double tpRatio = sp != null ? getParamDouble(sp, "tp_ratio") : 0;
                double slRatio = sp != null ? getParamDouble(sp, "sl_ratio") : 0;

                // [v3.14 参数防呆] 原先此处会在参数非法时"强制兜底"成 -2.5 / +8 再写库，造成两个问题：
                //   ① 界面显示的止损(-86%) 与 实际执行的止损(-2.5%) 不是同一个数；
                //   ② 兜底值 -2.5% 对趋势回踩类策略过窄（5x 杠杆下价格反向 0.5% 即止损），开出来就是送。
                // 现在非法参数已在开仓前（见 invalidParamStrategies）拦下并跳过，此处只保留一致性断言：
                // 若仍走到这里，说明参数在校验之后被并发修改，按用户原值记录，绝不再替换。
                if (!(slRatio < 0 && slRatio >= -60.0) || !(tpRatio > 0)) {
                    log.error("[auto-trade:{}] {} 策略{} 参数在校验后被修改(tp={}, sl={})，"
                                    + "按原值记录不做替换，请核查策略配置是否有并发改动",
                            user.getUsername(), sym0, sk, tpRatio, slRatio);
                }

                OpenPosition op = new OpenPosition();
                op.setUserId(userId);
                op.setSymbol(sym0);
                op.setStrategy(strategy);
                op.setDirection(cand.get("direction").toString());
                op.setQty(BigDecimal.valueOf(qty));
                op.setEntryPrice(BigDecimal.valueOf(actualPrice));
                op.setLeverage(effLeverage);
                op.setTpRatio(BigDecimal.valueOf(tpRatio));
                op.setSlRatio(BigDecimal.valueOf(slRatio));
                op.setStatus("OPEN");
                op.setOpenedAt(LocalDateTime.now());

                // [v3.6 G策略动态参考位] 仅G策略开仓时持久化 signal 计算出的参考位：
                //   防守位(defense)=结构性止损；目标位(target)=结构性止盈；
                //   保护位(protect)=入场保本移动止损基准；回踩减仓位(reduce)=减仓观察位。
                //   参考位缺失/无效时该字段写 null，引擎会退回固定 tp_ratio/sl_ratio。
                if ("G".equalsIgnoreCase(strategy)) {
                    op.setDefensePrice(optDec(cand, "defense_price"));
                    op.setTargetPrice(optDec(cand, "target_price"));
                    op.setProtectPrice(optDec(cand, "protect_price"));
                    op.setReducePrice(optDec(cand, "reduce_price"));
                    // [v3.13 P0-3] ATR 自适应止损：持久化信号侧计算的 ATR 与 ATR 缓冲止损价
                    op.setAtr(optDec(cand, "atr"));
                    op.setAtrStopPrice(optDec(cand, "atr_stop_price"));
                }
                openPositionMapper.insert(op);

                held.add(sym0);
                currentPositions++;
            } catch (Exception e) {
                log.error("[auto-trade:{}] {} 开仓失败: {}", user.getUsername(), sym0, e.getMessage());
            }
        }
        if (!opened.isEmpty()) {
            log.info("[auto-trade:{}] 开仓 {}", user.getUsername(), opened);
        }
    }

    // ==================== Update Account & Positions ====================

    @SuppressWarnings("unchecked")
    private void updateAccountAndPositions(RuntimeState rt, User user) {
        String[] keys = apiKeysOf(user);
        if (keys == null) return;
        try {
            JsonNode acct = fapi.account(keys[0], keys[1]);
            rt.accountTotalAssets = new BigDecimal(acct.get("totalMarginBalance").asText());
            rt.availableMargin = new BigDecimal(acct.get("availableBalance").asText());

            // 拉取实时行情，用于更新持仓当前价
            Map<String, Double> priceMap = new HashMap<>();
            try {
                List<Map<String, Object>> tickers = fapi.allTickers();
                for (Map<String, Object> t : tickers) {
                    Object sym = t.get("symbol");
                    Object price = t.get("lastPrice");
                    if (sym != null && price != null) {
                        priceMap.put(sym.toString(), Double.parseDouble(price.toString()));
                    }
                }
            } catch (Exception e) {
                // ticker 拉取失败不影响持仓展示，用 entryPrice 兜底
            }

            List<Map<String, Object>> posList = new ArrayList<>();
            JsonNode positionsNode = acct.get("positions");
            if (positionsNode != null && positionsNode.isArray()) {
                for (JsonNode p : positionsNode) {
                    double amt = p.get("positionAmt").asDouble();
                    if (amt == 0) continue;
                    String rawSym = p.get("symbol").asText();
                    String sym = normSymbol(rawSym);
                    double mg = p.get("initialMargin").asDouble();
                    double pnl = p.get("unrealizedProfit").asDouble();
                    // 实时当前价：优先用 ticker lastPrice，兜底用 entryPrice
                    double curPrice = priceMap.getOrDefault(rawSym, p.get("entryPrice").asDouble());
                    Map<String, Object> pos = new LinkedHashMap<>();
                    pos.put("symbol", sym);
                    pos.put("direction", amt > 0 ? "LONG" : "SHORT");
                    pos.put("amount", Math.abs(amt));
                    pos.put("margin", mg);
                    pos.put("leverage", p.get("leverage").asInt());
                    pos.put("open_time", "");
                    pos.put("open_reason", "");
                    pos.put("entry_price", p.get("entryPrice").asDouble());
                    pos.put("current_price", curPrice);
                    pos.put("pnl", pnl);
                    pos.put("pnl_ratio", mg != 0 ? pnl / mg * 100 : 0);
                    posList.add(pos);
                }
            }
            rt.positions = posList;
        } catch (Exception e) {
            log.warn("[scan:{}] 更新账户失败: {}", user.getUsername(), e.getMessage());
        }
    }

    // ==================== Helpers ====================

    /** [v3.6] 从 signal map 安全读取参考位(decimal), 缺失/无效返回 null(引擎退回固定比例) */
    private BigDecimal optDec(Map<String, Object> m, String key) {
        try {
            Object v = m.get(key);
            if (v == null) return null;
            double d = Double.parseDouble(v.toString());
            if (!Double.isFinite(d) || d <= 0) return null;
            return BigDecimal.valueOf(d);
        } catch (Exception e) {
            return null;
        }
    }

    /** 保留两位小数的金额格式化 */
    private static String fmt(double v) {
        return String.format("%.2f", v);
    }

    /**
     * [C5-3] 单笔风险上限（纯函数，供开仓风控与单测共用）：
     * maxSingleRisk = min(总资产×1%, 用户风险档位×总资产)，并保留 0.01U 正数下限。
     * 原实现用 max(总资产×1%, thisRisk)，因下限与本次风险完全相同导致判断恒 false。
     */
    static double calcMaxSingleRisk(double totalAssets, double userRiskPctCap) {
        if (totalAssets <= 0) return MIN_RISK_FLOOR_USDT;
        double effectivePct = Math.min(USER_RISK_PCT_CAP, Math.max(0.0, userRiskPctCap));
        return Math.max(MIN_RISK_FLOOR_USDT,
                Math.min(totalAssets * USER_RISK_PCT_CAP, totalAssets * effectivePct));
    }

    /** [C5-3] 本次止损额是否超过单笔风险上限；总资产无效时不拦截（由其他门槛兜底）。 */
    static boolean isSingleRiskExceeded(double thisRisk, double totalAssets, double userRiskPctCap) {
        return totalAssets > 0 && thisRisk > calcMaxSingleRisk(totalAssets, userRiskPctCap);
    }

    /**
     * 获取用户黑名单，按分类拆分：
     * - manual（手动黑名单）：用户手动添加，无条件排除，不受开关控制
     * - large_cap（自动黑名单）：市值>阈值自动过滤，受 excludeLargeCap 开关控制
     */
    private Set<String> getExcludedSet(User user) {
        List<ExcludedSymbol> excluded = excludedSymbolMapper.findByUserId(user.getId());
        Set<String> set = new HashSet<>();
        // [fix v3.9.2] 自动+手动黑名单统一由 excludeLargeCap 总开关控制:
        // 开关开(排除黑名单) -> 自动(large_cap)和手动(manual)都进入过滤集合;
        // 开关关 -> 都不生效(允许黑名单内币开仓, 如模拟盘测试)。
        if (!Boolean.TRUE.equals(user.getExcludeLargeCap())) {
            return set;
        }
        for (ExcludedSymbol e : excluded) {
            // 统一归一化为币安全原始无斜杠大写格式(如 ANTHROPIC/USDT -> ANTHROPICUSDT),
            // 与 candidates 里 ticker 的 sym 精确匹配, 避免带斜杠脏数据导致黑名单失效
            set.add(rawSymbol(e.getSymbol()));
        }
        return set;
    }

}
