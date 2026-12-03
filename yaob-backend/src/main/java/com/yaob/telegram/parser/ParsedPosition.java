package com.yaob.telegram.parser;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 快照中的单条目标持仓。
 *
 * <p>只保留跟单所需字段；保证金、强平价、浮动收益等原文留档，不进入计算，
 * 避免照搬主账号金额口径。
 */
public final class ParsedPosition {

    private final String symbol;
    /** LONG / SHORT */
    private final String direction;
    private final BigDecimal qty;
    private final BigDecimal entryPrice;
    private final BigDecimal currentPrice;
    /** 币种行声明的配置杠杆（如 2x）；不是「实际杠杆」 */
    private final Integer leverage;
    /** cross=全仓 / isolated=逐仓 */
    private final String marginMode;

    public ParsedPosition(String symbol, String direction, BigDecimal qty, BigDecimal entryPrice,
                          BigDecimal currentPrice, Integer leverage, String marginMode) {
        this.symbol = symbol;
        this.direction = direction;
        this.qty = qty;
        this.entryPrice = entryPrice;
        this.currentPrice = currentPrice;
        this.leverage = leverage;
        this.marginMode = marginMode;
    }

    public String getSymbol() {
        return symbol;
    }

    public String getDirection() {
        return direction;
    }

    public BigDecimal getQty() {
        return qty;
    }

    public BigDecimal getEntryPrice() {
        return entryPrice;
    }

    public BigDecimal getCurrentPrice() {
        return currentPrice;
    }

    public Integer getLeverage() {
        return leverage;
    }

    public String getMarginMode() {
        return marginMode;
    }

    public boolean isShort() {
        return "SHORT".equals(direction);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ParsedPosition that = (ParsedPosition) o;
        return Objects.equals(symbol, that.symbol)
                && Objects.equals(direction, that.direction)
                && Objects.equals(qty, that.qty)
                && Objects.equals(entryPrice, that.entryPrice)
                && Objects.equals(currentPrice, that.currentPrice)
                && Objects.equals(leverage, that.leverage)
                && Objects.equals(marginMode, that.marginMode);
    }

    @Override
    public int hashCode() {
        return Objects.hash(symbol, direction, qty, entryPrice, currentPrice, leverage, marginMode);
    }

    @Override
    public String toString() {
        return "ParsedPosition{" + symbol + " " + direction + " qty=" + qty
                + " entry=" + entryPrice + " current=" + currentPrice
                + " leverage=" + leverage + " margin=" + marginMode + '}';
    }
}
