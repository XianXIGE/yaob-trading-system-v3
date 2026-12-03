package com.yaob.telegram.engine;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 开发期占位；集成日由 M0 的 CircuitBreakerServiceAdapter 替换，替换前禁止 LIVE。
 */
@Component
@Primary
public class StubCircuitBreaker implements CircuitBreakerPort {

    @Override
    public boolean allowTrade(Long userId) {
        return true;
    }

    @Override
    public String lastReason() {
        return "stub circuit breaker: always allow (dev only)";
    }
}
