package com.yaob.telegram.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.exception.TgErrorCode;
import com.yaob.telegram.exception.TgSourceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Telegram Bot API 客户端：只实现 getUpdates / sendMessage。
 *
 * <p>约束：
 * <ul>
 *   <li>HttpClient 在构造期初始化，避免懒加载竞态；</li>
 *   <li>Bot Token 由调用方逐次传入（来自 DB 解密结果），不作为 Bean 状态，不进日志；</li>
 *   <li>401/403/4xx 不重试；429 按 retry_after 退避；5xx 最多重试 2 次；</li>
 *   <li>异常 detail 只含固定文案或数字，绝不回传 Telegram description 原文。</li>
 * </ul>
 */
@Component
public class TelegramApiClient {

    private static final Logger log = LoggerFactory.getLogger(TelegramApiClient.class);
    private static final int MAX_ATTEMPTS = 3;
    private static final String ALLOWED_UPDATES = "[\"message\"]";

    private final ObjectMapper mapper;
    private final HttpClient httpClient;
    private final String apiBase;
    private final int pollTimeoutSec;

    public TelegramApiClient(TgProperties properties, ObjectMapper mapper) {
        this.mapper = mapper;
        this.apiBase = trimTrailingSlash(properties.getApiBase());
        this.pollTimeoutSec = properties.getPollTimeoutSec();

        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10));
        ProxySelector proxy = buildProxy(properties.getProxy());
        if (proxy != null) {
            builder.proxy(proxy);
        }
        this.httpClient = builder.build();
    }

    /** 长轮询拉取更新。offset 必须是 last_update_id + 1。 */
    public List<TgUpdate> getUpdates(String token, long offset) {
        return getUpdates(token, offset, pollTimeoutSec, 100);
    }

    public List<TgUpdate> getUpdates(String token, long offset, int timeoutSec, int limit) {
        Map<String, String> params = new LinkedHashMap<String, String>();
        params.put("offset", String.valueOf(offset));
        params.put("timeout", String.valueOf(timeoutSec));
        params.put("limit", String.valueOf(limit));
        params.put("allowed_updates", ALLOWED_UPDATES);

        JsonNode result = call(token, "getUpdates", params, timeoutSec + 10);
        List<TgUpdate> updates = new ArrayList<TgUpdate>();
        if (result == null || !result.isArray()) {
            return updates;
        }
        for (JsonNode node : result) {
            try {
                updates.add(mapper.treeToValue(node, TgUpdate.class));
            } catch (Exception e) {
                // 单条格式异常不影响其余消息；原文不入日志
                log.warn("Telegram update 反序列化失败，跳过该条");
            }
        }
        return updates;
    }

    /**
     * 启动跳过历史：offset=-1 只取最后一条更新且不确认，
     * 用其 update_id 推进游标，避免回放历史消息触发重复开平仓。
     */
    public long fetchCurrentMaxUpdateId(String token) {
        Map<String, String> params = new LinkedHashMap<String, String>();
        params.put("offset", "-1");
        params.put("limit", "1");
        params.put("timeout", "0");
        params.put("allowed_updates", ALLOWED_UPDATES);

        JsonNode result = call(token, "getUpdates", params, 10);
        if (result == null || !result.isArray() || result.isEmpty()) {
            return 0L;
        }
        return result.get(result.size() - 1).path("update_id").asLong(0L);
    }

    /** 私聊回执；不回原群。 */
    public void sendMessage(String token, String chatId, String text) {
        if (chatId == null || chatId.trim().isEmpty() || text == null || text.trim().isEmpty()) {
            return;
        }
        Map<String, String> params = new LinkedHashMap<String, String>();
        params.put("chat_id", chatId);
        params.put("text", text);
        call(token, "sendMessage", params, 10);
    }

    private JsonNode call(String token, String method, Map<String, String> params, int timeoutSec) {
        if (token == null || token.trim().isEmpty()) {
            throw new TgSourceException(TgErrorCode.TG_API_ERROR, "Bot Token 未配置");
        }
        String base = apiBase + "/bot" + token + "/" + method;
        StringBuilder url = new StringBuilder(base);
        boolean first = true;
        for (Map.Entry<String, String> e : params.entrySet()) {
            url.append(first ? '?' : '&');
            first = false;
            url.append(e.getKey()).append('=').append(encode(e.getValue()));
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            HttpRequest request;
            try {
                request = HttpRequest.newBuilder(URI.create(url.toString()))
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .GET()
                        .build();
            } catch (IllegalArgumentException e) {
                throw new TgSourceException(TgErrorCode.TG_API_ERROR, "请求地址非法", e);
            }

            try {
                HttpResponse<String> response = httpClient.send(request,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();

                if (status == 401 || status == 403) {
                    throw new TgSourceException(TgErrorCode.TG_API_ERROR, "Bot Token 无效或群权限不足");
                }

                JsonNode root = mapper.readTree(response.body());
                boolean ok = root != null && root.path("ok").asBoolean(false);

                if (ok) {
                    return root.path("result");
                }

                if (status == 429) {
                    long retryAfter = root == null ? 1L : root.path("parameters").path("retry_after").asLong(1L);
                    if (attempt == MAX_ATTEMPTS) {
                        throw new TgSourceException(TgErrorCode.TG_API_ERROR, "调用频率超限");
                    }
                    sleep(Math.min(retryAfter, 30L) * 1000L);
                    continue;
                }

                if (status >= 500 && attempt < MAX_ATTEMPTS) {
                    sleep(TgPollingCursor.retryDelayMs(attempt, 1000L, 30000L));
                    continue;
                }

                // 其余 4xx/业务错误不重试，也不回传 description 原文
                throw new TgSourceException(TgErrorCode.TG_API_ERROR, "请求被拒绝(" + status + ")");
            } catch (IOException e) {
                if (attempt == MAX_ATTEMPTS) {
                    throw new TgSourceException(TgErrorCode.TG_API_ERROR, "网络请求失败", e);
                }
                sleep(TgPollingCursor.retryDelayMs(attempt, 1000L, 30000L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TgSourceException(TgErrorCode.TG_API_ERROR, "请求被中断", e);
            }
        }
        throw new TgSourceException(TgErrorCode.TG_API_ERROR, "重试次数耗尽");
    }

    private static void sleep(long millis) {
        if (millis <= 0L) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 不可用", e);
        }
    }

    private static String trimTrailingSlash(String value) {
        if (value == null || value.trim().isEmpty()) {
            return "https://api.telegram.org";
        }
        String v = value.trim();
        return v.endsWith("/") ? v.substring(0, v.length() - 1) : v;
    }

    private static ProxySelector buildProxy(String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) {
            return null;
        }
        String value = proxy.trim();
        if (!value.contains("://")) {
            value = "http://" + value;
        }
        URI uri = URI.create(value);
        int port = uri.getPort() > 0 ? uri.getPort() : 80;
        return ProxySelector.of(new InetSocketAddress(uri.getHost(), port));
    }
}
