package com.yaob.telegram.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 跟单数量口径（纯函数）：按跟随用户自身资金重算，绝不照搬主账号数量。
 *
 * <pre>
 * targetMargin = accountEquity × followPct / 100
 * qty          = targetMargin × leverage / currentPrice
 * </pre>
 */
public final class TgPositionSizing {

    /** DRY 模式的虚拟权益；不调用交易所，仅用于生成可核对的计划数量 */
    public static final BigDecimal DRY_EQUITY = new BigDecimal("10000");

    private TgPositionSizing() {
    }

    public static BigDecimal planQty(BigDecimal accountEquity, BigDecimal followPct,
                                     int leverage, BigDecimal currentPrice) {
        if (accountEquity == null || followPct == null || currentPrice == null
                || leverage <= 0 || currentPrice.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        BigDecimal margin = accountEquity.multiply(followPct)
                .divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP);
        return margin.multiply(BigDecimal.valueOf(leverage))
                .divide(currentPrice, 8, RoundingMode.HALF_UP);
    }
}
