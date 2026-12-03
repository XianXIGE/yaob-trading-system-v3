package com.yaob.telegram.engine;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 幂等键内存预检器（单测与 DRY 运行使用）。
 *
 * <p>生产环境必须由数据库唯一键 {@code uk_idem} 兜底；本实现只用于进程内快速去重，
 * 进程重启后状态丢失，不能作为最终一致性依据。
 */
@Component
public class IdempotencyGuard {

    private final Set<String> claimedKeys = ConcurrentHashMap.newKeySet();

    /**
     * 尝试占用一个幂等键，成功返回 {@code true}；键已存在或为空返回 {@code false}。
     */
    public boolean tryClaim(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        return claimedKeys.add(key);
    }

    /** 判断幂等键是否已被占用。 */
    public boolean isClaimed(String key) {
        return key != null && !key.isBlank() && claimedKeys.contains(key);
    }

    /** 已占用键数量，便于测试与观测。 */
    public int size() {
        return claimedKeys.size();
    }

    /** 清空内存状态，仅供测试使用。 */
    public void clear() {
        claimedKeys.clear();
    }
}
