package com.yaob.telegram.engine;

import java.math.BigDecimal;

import lombok.Data;

/**
 * D6 风控闸口输入上下文。
 *
 * <p>纯 Java 可变对象，不依赖 MyBatis / JPA 实体；由 D2 编排层或 D7 执行层填充。
 */
@Data
public class RuleContext {

    private Long userId;

    /** 信号源订阅是否启用 */
    private boolean sourceEnabled;
    /** VIP 资格是否有效 */
    private boolean vipValid;
    /** 信号源是否处于暂停状态 */
    private boolean sourcePaused;

    /** 解析器状态字符串，只有 "PARSED" 可执行 */
    private String parseStatus;
    /** 当前快照是否通过新鲜度与完整性校验 */
    private boolean currentSnapshotValid;

    private int currentFollowPositions;
    private int maxPositions;

    private BigDecimal followPct;
    private BigDecimal followPctMax;

    private int leverage;
    private int maxLeverage;

    private boolean symbolAllowed;
    private boolean balanceEnough;
    private boolean cooldownOk;

    /** 差异动作：OPEN / CLOSE / CLOSE_ALL / REVERSE；HOLD 为无交易动作 */
    private String action;
    private boolean allowOpen;
    private boolean allowClose;
    private boolean allowReverse;

    private Long snapshotId;
    private String symbol;

    /** 幂等键；为空时跳过内存幂等预检，生产由 DB 唯一键 uk_idem 兜底 */
    private String idemKey;
}
