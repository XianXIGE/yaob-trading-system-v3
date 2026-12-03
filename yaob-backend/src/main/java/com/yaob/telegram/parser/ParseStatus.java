package com.yaob.telegram.parser;

/**
 * 持仓快照解析结果状态。
 *
 * <p>只有 {@link #PARSED} 允许进入后续差异计算；其余状态一律不执行交易。
 */
public enum ParseStatus {
    /** 非持仓快照消息，忽略且不计数 */
    IGNORED,
    /** 解析完整，可用于差异计算 */
    PARSED,
    /** 字段缺失或解析条数与「持仓数量」不符 */
    PARSE_INCOMPLETE,
    /** 快照已超过 max-age-sec */
    STALE
}
