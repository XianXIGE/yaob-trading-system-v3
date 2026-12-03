package com.yaob.telegram.diff;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 差异引擎输出的一条同步动作（不可变值对象）。
 *
 * <p>动作类型由 {@link #action} 表示，取值见 {@code DiffEngine.ACTION_*}。
 * CLOSE_ALL 时 symbol/direction/planQty/leverage/currentPrice 均为 null。
 */
public final class SyncAction {

    private final String action;
    private final String symbol;
    private final String direction;
    private final BigDecimal planQty;
    private final Integer leverage;
    private final BigDecimal currentPrice;
    private final String reason;

    public SyncAction(String action, String symbol, String direction, BigDecimal planQty,
                      Integer leverage, BigDecimal currentPrice, String reason) {
        this.action = action;
        this.symbol = symbol;
        this.direction = direction;
        this.planQty = planQty;
        this.leverage = leverage;
        this.currentPrice = currentPrice;
        this.reason = reason;
    }

    public String getAction() {
        return action;
    }

    public String getSymbol() {
        return symbol;
    }

    public String getDirection() {
        return direction;
    }

    public BigDecimal getPlanQty() {
        return planQty;
    }

    public Integer getLeverage() {
        return leverage;
    }

    public BigDecimal getCurrentPrice() {
        return currentPrice;
    }

    public String getReason() {
        return reason;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        SyncAction that = (SyncAction) o;
        return Objects.equals(action, that.action)
                && Objects.equals(symbol, that.symbol)
                && Objects.equals(direction, that.direction)
                && Objects.equals(planQty, that.planQty)
                && Objects.equals(leverage, that.leverage)
                && Objects.equals(currentPrice, that.currentPrice)
                && Objects.equals(reason, that.reason);
    }

    @Override
    public int hashCode() {
        return Objects.hash(action, symbol, direction, planQty, leverage, currentPrice, reason);
    }

    @Override
    public String toString() {
        return "SyncAction{" + action + ' ' + symbol + ' ' + direction
                + " qty=" + planQty + " leverage=" + leverage
                + " current=" + currentPrice + " reason=" + reason + '}';
    }
}
