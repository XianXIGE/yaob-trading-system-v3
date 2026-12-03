package com.yaob.config;

import com.yaob.entity.User;
import com.yaob.mapper.UserMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 管理员口令引导（C1 配套）：仓库内不再保存任何可用的管理员 BCrypt 哈希。
 *
 * <p>{@code db/schema.sql} 预置的管理员 {@code password_hash} 是无效占位符
 * {@link #PLACEHOLDER}，任何人都无法用它登录。部署时通过环境变量
 * {@code ADMIN_PASSWORD} 注入真实口令，本组件在应用就绪后把占位符替换为
 * BCrypt 哈希。
 *
 * <p>安全约束：
 * <ul>
 *   <li>只在哈希等于占位符时写入，<b>绝不覆盖</b>已设置的口令（避免重启把用户改过的口令重置）；</li>
 *   <li>口令不打印、不入日志、不写入任何文件；</li>
 *   <li>缺少 {@code ADMIN_PASSWORD} 时只告警不改库，不生成弱口令；</li>
 *   <li>数据库异常不阻断启动，仅记录错误。</li>
 * </ul>
 */
@Slf4j
@Component
public class AdminBootstrap {

    /** 与 db/schema.sql 中 users.password_hash 的占位值保持一致 */
    public static final String PLACEHOLDER = "__SET_BY_ADMIN_PASSWORD_ENV__";

    /** BCrypt 哈希固定 60 字符，占位符长度不足，matches() 必然失败 */
    private static final int MIN_PASSWORD_LENGTH = 12;

    private final UserMapper userMapper;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @Value("${admin.user}")
    private String adminUser;

    @Value("${ADMIN_PASSWORD:}")
    private String adminPassword;

    public AdminBootstrap(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void bootstrap() {
        try {
            User admin = userMapper.findByUsername(adminUser);
            if (admin == null) {
                log.warn("[admin-bootstrap] 管理员账号 {} 不存在，请先执行 db/schema.sql", adminUser);
                return;
            }
            if (!needsBootstrap(admin.getPasswordHash(), adminPassword)) {
                if (adminPassword != null && !adminPassword.isEmpty()) {
                    log.info("[admin-bootstrap] 管理员 {} 口令已设置，跳过注入（不覆盖现有口令）", adminUser);
                } else {
                    log.warn("[admin-bootstrap] 管理员 {} 口令为占位符且未提供 ADMIN_PASSWORD，无法登录；"
                            + "请设置环境变量 ADMIN_PASSWORD 后重启", adminUser);
                }
                return;
            }
            if (adminPassword.length() < MIN_PASSWORD_LENGTH) {
                log.error("[admin-bootstrap] ADMIN_PASSWORD 长度不足 {} 位，拒绝注入弱口令", MIN_PASSWORD_LENGTH);
                return;
            }
            admin.setPasswordHash(passwordEncoder.encode(adminPassword));
            userMapper.updateById(admin);
            log.info("[admin-bootstrap] 管理员 {} 初始口令已由 ADMIN_PASSWORD 注入（口令不回显）", adminUser);
        } catch (Exception e) {
            // 不阻断启动：数据库未就绪时由后续运维流程处理
            log.error("[admin-bootstrap] 管理员口令引导失败: {}", e.getMessage());
        }
    }

    /**
     * 是否需要用环境变量注入口令：仅当库中哈希为占位符（或为空）且提供了足够长的口令。
     * 纯函数，便于单测覆盖；不读取任何外部状态。
     */
    public static boolean needsBootstrap(String storedHash, String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            return false;
        }
        return storedHash == null || storedHash.isBlank() || PLACEHOLDER.equals(storedHash);
    }
}
