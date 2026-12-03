package com.yaob.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Autowired
    private ObjectMapper objectMapper;

    /** 允许的前端来源（逗号分隔）；默认仅生产域名，禁止通配端口的任意来源 */
    @Value("${yaob.cors.allowed-origins:https://jarvis-wx.cloud}")
    private String[] allowedOrigins;

    private final SecureRandom random = new SecureRandom();

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns(allowedOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 登录/注册限流拦截器
        registry.addInterceptor(new RateLimitInterceptor())
                .addPathPatterns("/api/login", "/api/register");

        // CSRF 防护（除登录/注册外的所有写请求）
        // /api/internal/** 放行：这是容器内采集器（tg-ingest）调用的机器接口，没有浏览器会话，
        // 无法携带 CSRF token；其鉴权由 X-Ingest-Token 承担，且 nginx 已拒绝外部访问该前缀。
        registry.addInterceptor(new CsrfInterceptor())
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/login", "/api/register", "/api/internal/**");

        // 认证拦截器
        registry.addInterceptor(new AuthInterceptor())
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/login",
                        "/api/register",
                        "/api/internal/**"
                );
    }

    /**
     * CSRF 防护：
     * 基于 Session 的 Token 校验。登录/注册成功后在 Session 中生成随机 token，
     * 前端通过 X-CSRF-Token 请求头携带。所有非安全写方法（POST/PUT/DELETE/PATCH）均校验，
     * 防止跨站请求伪造对用户状态/资金类操作发起越权请求（改API Key、开自动交易、删用户等）。
     */
    class CsrfInterceptor implements HandlerInterceptor {
        private static final String TOKEN_ATTR = "csrfToken";
        private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
        private final SecureRandom random = new SecureRandom();

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            if (SAFE_METHODS.contains(request.getMethod().toUpperCase())) {
                return true;
            }
            HttpSession session = request.getSession(false);
            if (session == null) {
                response.setStatus(401);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(objectMapper.writeValueAsString(
                        Map.of("code", 401, "msg", "会话不存在，请重新登录")));
                return false;
            }
            Object sessionToken = session.getAttribute(TOKEN_ATTR);
            if (sessionToken == null) {
                sessionToken = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(random.generateSeed(32));
                session.setAttribute(TOKEN_ATTR, sessionToken);
            }
            String headerToken = request.getHeader("X-CSRF-Token");
            if (headerToken == null || !sessionToken.equals(headerToken)) {
                response.setStatus(403);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(objectMapper.writeValueAsString(
                        Map.of("code", 403, "msg", "CSRF 校验失败，请刷新页面重试")));
                return false;
            }
            return true;
        }
    }

    /**
     * 获取（必要时签发）CSRF Token。幂等：session 中已存在则直接返回，
     * 避免 GET /me 每次调用都轮换 token 导致并发请求相互 403。
     */
    public String issueCsrfToken(HttpSession session) {
        Object existing = session.getAttribute("csrfToken");
        if (existing instanceof String s && !s.isBlank()) {
            return s;
        }
        String token = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(random.generateSeed(32));
        session.setAttribute("csrfToken", token);
        return token;
    }

    /**
     * 登录/注册限流: 每IP每分钟最多10次请求
     */
    class RateLimitInterceptor implements HandlerInterceptor {
        private static final int MAX_REQUESTS = 10;
        private static final long WINDOW_MS = 60_000L;
        private final ConcurrentHashMap<String, RateBucket> buckets = new ConcurrentHashMap<>();

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                return true;
            }
            String ip = getClientIp(request);
            long now = System.currentTimeMillis();

            RateBucket bucket = buckets.compute(ip, (k, v) -> {
                if (v == null || now - v.windowStart > WINDOW_MS) {
                    return new RateBucket(now);
                }
                v.count.incrementAndGet();
                return v;
            });

            if (bucket.count.get() > MAX_REQUESTS) {
                response.setStatus(429);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(objectMapper.writeValueAsString(Map.of("code", 429, "msg", "请求过于频繁，请稍后再试")));
                return false;
            }
            return true;
        }

        private String getClientIp(HttpServletRequest request) {
            String ip = request.getHeader("X-Forwarded-For");
            if (ip == null || ip.isEmpty()) {
                ip = request.getHeader("X-Real-IP");
            }
            if (ip == null || ip.isEmpty()) {
                ip = request.getRemoteAddr();
            }
            // 取第一个IP（多层代理时）
            if (ip != null && ip.contains(",")) {
                ip = ip.split(",")[0].trim();
            }
            return ip != null ? ip : "unknown";
        }
    }

    static class RateBucket {
        final long windowStart;
        final AtomicInteger count;
        RateBucket(long windowStart) {
            this.windowStart = windowStart;
            this.count = new AtomicInteger(1);
        }
    }

    class AuthInterceptor implements HandlerInterceptor {
        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                return true;
            }
            HttpSession session = request.getSession(false);
            if (session == null || session.getAttribute("userId") == null) {
                response.setStatus(401);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(objectMapper.writeValueAsString(Map.of("code", 401, "msg", "未登录")));
                return false;
            }
            return true;
        }
    }
}
