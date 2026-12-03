package com.yaob.telegram.engine;

/**
 * D5 熔断查询端口。
 *
 * <p>风控引擎只依赖该接口，不依赖任何数据库实体或服务实现，便于单测与后续替换。
 */
public interface CircuitBreakerPort {

    /**
     * 指定用户当前是否被允许交易。
     *
     * @param userId 跟单用户 ID
     * @return {@code true} 允许；{@code false} 触发熔断
     */
    boolean allowTrade(Long userId);

    /**
     * 最近一次熔断原因，仅用于日志/拒绝原因展示。
     *
     * @return 原因；可为 {@code null}
     */
    default String lastReason() {
        return null;
    }
}
