package com.yaob.service;

import com.yaob.entity.OpenPosition;
import com.yaob.entity.TradeHistory;
import com.yaob.entity.StrategyStat;
import com.yaob.entity.User;
import com.yaob.mapper.OpenPositionMapper;
import com.yaob.mapper.TradeHistoryMapper;
import com.yaob.mapper.StrategyStatMapper;
import com.yaob.mapper.UserMapper;
import com.yaob.config.CryptoUtil;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Slf4j
@Service
public class PositionService {

    @Autowired
    private OpenPositionMapper openPositionMapper;
    @Autowired
    private TradeHistoryMapper tradeHistoryMapper;
    @Autowired
    private StrategyStatMapper strategyStatMapper;
    @Autowired
    private BinanceFapiService fapi;
    @Autowired
    private TradeEngineService tradeEngine;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private CryptoUtil cryptoUtil;

    public List<OpenPosition> getOpenPositions(Long userId) {
        return openPositionMapper.findOpenByUserId(userId);
    }

    /** 逐腿平仓单元：positionSide 仅用于下单，平仓方向由该腿净持仓符号决定。 */
    record CloseLeg(String positionSide, String side, double qty) {}

    /**
     * 从币安 account.positions 按 positionSide 聚合待平数量（H8）。
     * Hedge 返回 LONG/SHORT 两腿（固定顺序，便于日志/单测稳定）；Oneway 返回 BOTH 净额。
     * 包可见 static，便于单测直接覆盖选择逻辑。
     */
    static List<CloseLeg> buildCloseLegs(JsonNode positionsNode, String sym, boolean hedge) {
        Map<String, Double> amtBySide = new LinkedHashMap<>();
        if (hedge) {
            amtBySide.put("LONG", 0.0);
            amtBySide.put("SHORT", 0.0);
        } else {
            amtBySide.put("BOTH", 0.0);
        }
        if (positionsNode != null && positionsNode.isArray()) {
            for (JsonNode p : positionsNode) {
                if (p == null || !p.isObject()) continue;
                JsonNode symbolNode = p.get("symbol");
                if (symbolNode == null || !sym.equals(symbolNode.asText())) continue;
                JsonNode amtNode = p.get("positionAmt");
                if (amtNode == null || amtNode.isNull()) continue;
                double a;
                try {
                    a = Double.parseDouble(amtNode.asText());
                } catch (NumberFormatException ex) {
                    continue;
                }
                if (a == 0) continue;
                String ps;
                if (hedge) {
                    JsonNode sideNode = p.get("positionSide");
                    ps = sideNode == null || sideNode.isNull() || sideNode.asText().isBlank()
                            ? (a > 0 ? "LONG" : "SHORT")
                            : sideNode.asText().trim().toUpperCase();
                    // 异常/缺失 positionSide 时按持仓正负推断，避免把腿归错
                    if (!"LONG".equals(ps) && !"SHORT".equals(ps)) ps = a > 0 ? "LONG" : "SHORT";
                } else {
                    ps = "BOTH";
                }
                amtBySide.merge(ps, a, Double::sum);
            }
        }
        List<CloseLeg> legs = new ArrayList<>();
        for (Map.Entry<String, Double> e : amtBySide.entrySet()) {
            double net = e.getValue();
            if (Math.abs(net) < 1e-12) continue;
            legs.add(new CloseLeg(e.getKey(), net > 0 ? "SELL" : "BUY", Math.abs(net)));
        }
        return legs;
    }

    /** 从下单响应提取真实成交均价，解析失败按 0 处理（走行情兜底）。 */
    private static double extractFillPrice(JsonNode orderResult) {
        if (orderResult == null) return 0;
        try {
            if (orderResult.has("avgPrice") && !orderResult.get("avgPrice").isNull()) {
                String s = orderResult.get("avgPrice").asText();
                return s.isBlank() ? 0 : Double.parseDouble(s);
            }
            if (orderResult.has("price") && !orderResult.get("price").isNull()) {
                String s = orderResult.get("price").asText();
                return s.isBlank() ? 0 : Double.parseDouble(s);
            }
        } catch (NumberFormatException e) {
            return 0;
        }
        return 0;
    }

    /**
     * 按 symbol 平仓：优先从币安实时账户读取真实持仓直接下平仓单，
     * 不再依赖数据库 open_positions 记录（实盘可能有手动/其他来源的仓库中查不到）。
     * symbol 可能是 "ONG/USDT"(前端normSymbol)或 "ONGUSDT"，统一去掉斜杠对齐币安格式。
     *
     * <p>H8：Hedge 双向持仓按 positionSide=LONG/SHORT 逐腿聚合、逐腿下单，
     * 不再用净额把多空两腿抵消成一笔；Oneway 模式按 BOTH 净额平仓。
     *
     * <p>事务说明：本方法内 open_positions / trade_history / strategy_stat 的多次写入
     * 由 {@code @Transactional(rollbackFor = Exception.class)} 包裹，任一本地写入失败整体回滚。
     * 已知限制：币安实际下单是事务边界外的远程调用，远程已成交但本地写库失败时无法自动回滚
     * 链上成交；多腿场景下后一腿下单失败时前一腿成交同样需依赖对账/补偿任务处理。
     */
    @Transactional(rollbackFor = Exception.class)
    public void closePositionBySymbol(Long userId, String symbol) {
        String sym = symbol == null ? "" : symbol.replace("/", "").trim().toUpperCase();
        if (sym.isBlank()) {
            throw new RuntimeException("缺少交易对参数");
        }

        User user = userMapper.selectById(userId);
        if (user == null) throw new RuntimeException("用户不存在");

        String apiKey = null;
        String apiSecret = null;
        if (user.getBinanceApiKey() != null && !user.getBinanceApiKey().isBlank()) {
            try {
                apiKey = cryptoUtil.decrypt(user.getBinanceApiKey());
                apiSecret = cryptoUtil.decrypt(user.getBinanceApiSecret());
            } catch (Exception e) {
                throw new RuntimeException("API密钥解密失败: " + e.getMessage());
            }
        }
        if (apiKey == null || apiKey.isBlank() || apiSecret == null || apiSecret.isBlank()) {
            throw new RuntimeException("未配置有效的币安API密钥");
        }

        boolean hedge = "hedge".equalsIgnoreCase(user.getPositionMode());
        // 每条腿有自己的真实成交价；按 positionSide 存档，供对应方向的本地记录使用
        Map<String, Double> closePriceBySide = new HashMap<>();
        int legCount = 0;

        try {
            // 从币安实时账户读取真实持仓
            JsonNode acct = fapi.account(apiKey, apiSecret);
            JsonNode positionsNode = acct != null ? acct.get("positions") : null;
            List<CloseLeg> legs = buildCloseLegs(positionsNode, sym, hedge);
            if (legs.isEmpty()) {
                throw new RuntimeException("币安账户中无 " + sym + " 持仓");
            }
            for (CloseLeg leg : legs) {
                log.info("[close_position] userId={} symbol={} 逐腿平仓 side={} qty={} positionSide={}",
                        userId, sym, leg.side(), leg.qty(), leg.positionSide());
                JsonNode orderResult = fapi.closePosition(sym, leg.qty(), leg.side(), leg.positionSide(), apiKey, apiSecret);
                double fillPrice = extractFillPrice(orderResult);
                if (fillPrice > 0) closePriceBySide.put(leg.positionSide(), fillPrice);
                legCount++;
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("平仓失败: " + e.getMessage());
        }

        // 行情兜底价：仅当某腿没有真实成交价时才获取
        double lastPrice = 0;
        if (closePriceBySide.size() < legCount) {
            try {
                for (Map<String, Object> t : fapi.allTickers()) {
                    Object tsym = t.get("symbol");
                    if (tsym != null && sym.equals(tsym.toString())) {
                        Object lp = t.get("lastPrice");
                        if (lp != null) lastPrice = Double.parseDouble(lp.toString());
                        break;
                    }
                }
            } catch (Exception e) {
                log.warn("[close_position] 获取平仓价失败: {}", e.getMessage());
            }
        }

        // 清理/归档数据库里对应记录（若存在，多向持仓遍历清理），并补算 pnl
        List<OpenPosition> list = openPositionMapper.findOpenByUserId(userId);
        for (OpenPosition pos : list) {
            if (pos.getSymbol().equalsIgnoreCase(sym)) {
                double entry = pos.getEntryPrice() != null ? pos.getEntryPrice().doubleValue() : 0;
                String dir = pos.getDirection();
                double qtyD = pos.getQty() != null ? pos.getQty().doubleValue() : 0;
                // 按腿取真实成交价：Hedge 多/空腿分开，Oneway 统一用 BOTH 净额腿
                String legKey = hedge ? ("SHORT".equalsIgnoreCase(dir) ? "SHORT" : "LONG") : "BOTH";
                Double legPrice = closePriceBySide.get(legKey);
                double closePrice = (legPrice != null && legPrice > 0) ? legPrice : lastPrice;
                // 盈亏: SHORT(做空)平仓为买入, 跌了赚(entry-close); LONG(做多)涨了赚(close-entry)
                double pnl = (closePrice > 0 && entry > 0)
                        ? ("SHORT".equalsIgnoreCase(dir)
                            ? (entry - closePrice) * qtyD
                            : (closePrice - entry) * qtyD)
                        : 0;
                double margin = qtyD * entry / (pos.getLeverage() != null ? pos.getLeverage() : 1);
                double pnlRatio = (margin > 0) ? pnl / margin * 100 : 0;

                pos.setStatus("CLOSED");
                pos.setClosedAt(LocalDateTime.now());
                pos.setClosePrice(closePrice > 0 ? BigDecimal.valueOf(closePrice) : null);
                pos.setCloseReason("manual");
                pos.setPnl(BigDecimal.valueOf(pnl));
                pos.setPnlRatio(BigDecimal.valueOf(pnlRatio));
                openPositionMapper.updateById(pos);

                TradeHistory th = new TradeHistory();
                th.setUserId(userId);
                th.setPositionId(pos.getId());
                th.setSymbol(pos.getSymbol());
                th.setStrategy(pos.getStrategy());
                th.setDirection(pos.getDirection());
                th.setQty(pos.getQty());
                th.setEntryPrice(pos.getEntryPrice());
                th.setExitPrice(closePrice > 0 ? BigDecimal.valueOf(closePrice) : null);
                th.setLeverage(pos.getLeverage());
                th.setPnl(BigDecimal.valueOf(pnl));
                th.setPnlRatio(BigDecimal.valueOf(pnlRatio));
                th.setCloseReason("manual");
                th.setOpenedAt(pos.getOpenedAt());
                th.setClosedAt(LocalDateTime.now());
                tradeHistoryMapper.insert(th);

                // 更新策略统计（胜率对比图表数据源）
                tradeEngine.updateStrategyStats(userId, pos.getStrategy(), "manual", BigDecimal.valueOf(pnl));
            }
        }
    }

    /**
     * 按持仓ID平仓（校验持仓归属）。
     *
     * <p>事务说明：本地 open_positions / trade_history 写入由 {@code @Transactional(rollbackFor = Exception.class)} 包裹。
     * 已知限制：币安实际下单在事务边界外，远程成交后本地写库失败需对账补偿（不在本次范围）。
     * 自调用检查：本类中没有任何方法内部调用本方法（均由 Controller 通过 Spring 注入调用），
     * 因此 AOP 事务代理可正常生效；后续若新增同类内部调用，需改为注入自身代理以避免事务失效。
     */
    @Transactional(rollbackFor = Exception.class)
    public void closePosition(Long userId, Long positionId) {
        OpenPosition pos = openPositionMapper.selectById(positionId);
        if (pos == null || !pos.getUserId().equals(userId)) {
            throw new RuntimeException("持仓不存在");
        }
        if (!"OPEN".equals(pos.getStatus())) {
            throw new RuntimeException("该持仓已平仓");
        }

        // 调用币安 API 平仓
        String side = "LONG".equals(pos.getDirection()) ? "SELL" : "BUY";
        // 双向持仓模式(Hedge)平仓必须带对应 positionSide; 单向传 BOTH
        User user = userMapper.selectById(userId);
        boolean hedge = user != null && "hedge".equalsIgnoreCase(user.getPositionMode());
        String positionSide = hedge ? ("LONG".equals(pos.getDirection()) ? "LONG" : "SHORT") : "BOTH";
        double qty = pos.getQty().doubleValue();

        // 解密用户币安 API 密钥
        String apiKey = null;
        String apiSecret = null;
        if (user != null && user.getBinanceApiKey() != null && !user.getBinanceApiKey().isBlank()) {
            try {
                apiKey = cryptoUtil.decrypt(user.getBinanceApiKey());
                apiSecret = cryptoUtil.decrypt(user.getBinanceApiSecret());
            } catch (Exception e) {
                throw new RuntimeException("API密钥解密失败: " + e.getMessage());
            }
        }
        if (apiKey == null || apiKey.isBlank() || apiSecret == null || apiSecret.isBlank()) {
            throw new RuntimeException("未配置有效的币安API密钥");
        }

        try {
            fapi.closePosition(pos.getSymbol(), qty, side, positionSide, apiKey, apiSecret);
        } catch (Exception e) {
            throw new RuntimeException("平仓失败: " + e.getMessage());
        }

        // 更新记录
        pos.setStatus("CLOSED");
        pos.setClosedAt(LocalDateTime.now());
        pos.setCloseReason("manual");

        // 归档到 trade_history
        TradeHistory th = new TradeHistory();
        th.setUserId(userId);
        th.setPositionId(pos.getId());
        th.setSymbol(pos.getSymbol());
        th.setStrategy(pos.getStrategy());
        th.setDirection(pos.getDirection());
        th.setQty(pos.getQty());
        th.setEntryPrice(pos.getEntryPrice());
        th.setLeverage(pos.getLeverage());
        th.setCloseReason("manual");
        th.setOpenedAt(pos.getOpenedAt());
        th.setClosedAt(LocalDateTime.now());
        tradeHistoryMapper.insert(th);

        openPositionMapper.updateById(pos);
    }

    public List<TradeHistory> getTradeHistory(Long userId, int limit) {
        return tradeHistoryMapper.findByUserIdOrderByOpenedAtDesc(userId, limit);
    }

    public List<TradeHistory> getAllTradeHistory(Long userId) {
        return tradeHistoryMapper.findAllByUserIdOrderByOpenedAtDesc(userId);
    }

    public List<StrategyStat> getStrategyStats(Long userId) {
        return strategyStatMapper.findByUserId(userId);
    }

    public Map<String, Object> getTradeProfitStats(Long userId) {
        List<TradeHistory> all = tradeHistoryMapper.findAllByUserIdOrderByOpenedAtDesc(userId);

        // 按天分布
        Map<String, Map<String, Object>> daily = new LinkedHashMap<>();
        for (TradeHistory h : all) {
            if (h.getCloseReason() == null) continue;
            LocalDateTime closeTime = h.getClosedAt() != null ? h.getClosedAt() : h.getOpenedAt();
            if (closeTime == null) continue;
            String day = closeTime.toLocalDate().toString();
            Map<String, Object> d = daily.computeIfAbsent(day, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pnl", 0.0);
                m.put("trades", 0);
                m.put("wins", 0);
                return m;
            });
            d.put("trades", (int) d.get("trades") + 1);
            if (h.getPnl() != null) {
                // [v3.5 修复] 正确用 USDT 金额 pnl 累加(而非 pnlRatio 百分比)，与历史列表/缓存表口径统一
                double pnl = (double) d.get("pnl") + h.getPnl().doubleValue();
                d.put("pnl", pnl);
                if (h.getPnl().compareTo(BigDecimal.ZERO) > 0) {
                    d.put("wins", (int) d.get("wins") + 1);
                }
            }
        }

        List<Map<String, Object>> dailyList = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : daily.entrySet()) {
            Map<String, Object> d = e.getValue();
            int trades = (int) d.get("trades");
            int wins = (int) d.get("wins");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("day", e.getKey());
            out.put("pnl", Math.round((double) d.get("pnl") * 100.0) / 100.0);
            out.put("trades", trades);
            out.put("win_rate", trades > 0 ? Math.round(wins * 1000.0 / trades) / 10.0 : 0);
            dailyList.add(out);
        }
        dailyList.sort((a, b) -> b.get("day").toString().compareTo(a.get("day").toString()));

        // 按标的分布
        Map<String, Map<String, Object>> bySymbol = new LinkedHashMap<>();
        for (TradeHistory h : all) {
            if (h.getCloseReason() == null) continue;
            Map<String, Object> b = bySymbol.computeIfAbsent(h.getSymbol(), k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("trades", 0);
                m.put("pnl", 0.0);
                m.put("wins", 0);
                return m;
            });
            b.put("trades", (int) b.get("trades") + 1);
            if (h.getPnl() != null) {
                // [v3.5 修复] pnlRatio 百分比 -> pnl 金额
                double pnl = (double) b.get("pnl") + h.getPnl().doubleValue();
                b.put("pnl", pnl);
                if (h.getPnl().compareTo(BigDecimal.ZERO) > 0) {
                    b.put("wins", (int) b.get("wins") + 1);
                }
            }
        }

        List<Map<String, Object>> symbolList = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : bySymbol.entrySet()) {
            Map<String, Object> b = e.getValue();
            int trades = (int) b.get("trades");
            int wins = (int) b.get("wins");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("symbol", e.getKey());
            out.put("trades", trades);
            out.put("pnl", Math.round((double) b.get("pnl") * 100.0) / 100.0);
            out.put("win_rate", trades > 0 ? Math.round(wins * 1000.0 / trades) / 10.0 : 0);
            symbolList.add(out);
        }
        symbolList.sort((a, b) -> Double.compare((double) b.get("pnl"), (double) a.get("pnl")));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("daily", dailyList);
        result.put("by_symbol", symbolList);
        return result;
    }
}
