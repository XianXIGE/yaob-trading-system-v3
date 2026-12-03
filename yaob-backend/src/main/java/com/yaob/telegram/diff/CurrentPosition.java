package com.yaob.telegram.diff;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 差异引擎使用的当前持仓输入（不可变值对象）。
 *
 * <p>刻意不依赖 {@code com.yaob.entity.OpenPosition}：D4 只关心
 * (symbol, direction, qty) 与来源标识，保持纯函数边界。
 */
public final class CurrentPosition {

    private final String symbol;
    /** LONG / SHORT */
    private final String direction;
    private final BigDecimal qty;
    /** 例如 exchange / db，仅用于日志与重复键的确定性仲裁 */
    private final String source;

    public CurrentPosition(String symbol, String direction, BigDecimal qty, String source) {
        this.symbol = symbol;
        this.direction = direction;
        this.qty = qty;
        this.source = source;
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

    public String getSource() {
        return source;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        CurrentPosition that = (CurrentPosition) o;
        return Objects.equals(symbol, that.symbol)
                && Objects.equals(direction, that.direction)
                && Objects.equals(qty, that.qty)
                && Objects.equals(source, that.source);
    }

    @Override
    public int hashCode() {
        return Objects.hash(symbol, direction, qty, source);
    }

    @Override
    public String toString() {
        return "CurrentPosition{" + symbol + ' ' + direction + " qty=" + qty
                + " source=" + source + '}';
    }
}
