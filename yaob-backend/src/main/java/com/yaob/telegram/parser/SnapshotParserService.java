package com.yaob.telegram.parser;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

/**
 * 持仓快照纯函数解析器。
 *
 * <p>输入 Telegram 消息原文，输出 {@link ParsedSnapshot}。无 IO、无外部服务调用，
 * 可直接单测。解析失败一律返回非 PARSED 状态，绝不抛异常到调用链，
 * 由调用方按状态决定是否丢弃。
 *
 * <p>格式基准：需求文档第 7 章真实样本（熬鹰 ANTUSDT 做空快照）。
 *
 * <p>标注 {@code @Service} 仅为让轮询层通过构造器注入；逻辑本身保持无状态、无 Spring 依赖，
 * 单测仍可直接 {@code new SnapshotParserService()}。
 */
@Service
public class SnapshotParserService {

    /** 默认快照最大时效（秒），与 tg.max-age-sec 一致 */
    public static final int DEFAULT_MAX_AGE_SEC = 300;

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Pattern HEADER = Pattern.compile("^(.+?)\\s*当前全部持仓\\s*$");
    private static final Pattern COUNT = Pattern.compile("持仓数量\\s*[:：]\\s*(\\d+)");
    private static final Pattern ITEM_START =
            Pattern.compile("^(\\d+)\\s*[.．、]\\s*币种\\s*[:：]\\s*(.*)$");
    private static final Pattern TIME = Pattern.compile(
            "更新时间\\s*[:：]\\s*(\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2})(?:\\s*UTC\\+8)?");
    private static final Pattern SYMBOL_HEAD = Pattern.compile("^([A-Za-z0-9]+)");
    private static final Pattern VALID_SYMBOL = Pattern.compile("^[A-Z0-9]+USDT$");
    private static final Pattern COIN_LEVERAGE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*[xX×]");
    private static final Pattern DIRECTION = Pattern.compile(
            "方向\\s*[:：]\\s*(做多|做空|LONG|SHORT)", Pattern.CASE_INSENSITIVE);

    /**
     * 使用当前时间做时效校验。
     */
    public ParsedSnapshot parse(String rawText) {
        return parse(rawText, LocalDateTime.now(), DEFAULT_MAX_AGE_SEC);
    }

    /**
     * 可注入时钟的纯函数入口，便于构造过期样本做确定性单测。
     *
     * @param rawText    消息原文
     * @param now        参考时间
     * @param maxAgeSec  快照最大时效（秒），小于 0 视为不做时效校验
     */
    public ParsedSnapshot parse(String rawText, LocalDateTime now, int maxAgeSec) {
        if (rawText == null || rawText.trim().isEmpty()) {
            return ParsedSnapshot.ignored("空消息");
        }

        String[] lines = rawText.split("\\r?\\n", -1);
        String account = extractAccount(lines);
        if (account == null) {
            return ParsedSnapshot.ignored("未找到「当前全部持仓」快照头");
        }

        Integer expectedCount = extractCount(rawText);
        if (expectedCount == null) {
            return ParsedSnapshot.incomplete("缺少「持仓数量」字段", account, null);
        }

        List<List<String>> blocks = splitBlocks(lines);
        if (blocks.size() != expectedCount.intValue()) {
            return ParsedSnapshot.incomplete(
                    "解析条数 " + blocks.size() + " 与持仓数量 " + expectedCount + " 不符",
                    account, expectedCount);
        }

        List<ParsedPosition> positions = new ArrayList<ParsedPosition>();
        for (int i = 0; i < blocks.size(); i++) {
            try {
                positions.add(parsePosition(blocks.get(i)));
            } catch (IllegalArgumentException e) {
                return ParsedSnapshot.incomplete(
                        "第 " + (i + 1) + " 条持仓字段缺失：" + e.getMessage(), account, expectedCount);
            }
        }

        LocalDateTime messageTime = extractTime(rawText);
        if (messageTime == null) {
            return ParsedSnapshot.incomplete("缺少或无法解析「更新时间」", account, expectedCount);
        }
        if (maxAgeSec >= 0 && now != null) {
            long delta = Math.abs(Duration.between(messageTime, now).getSeconds());
            if (delta > maxAgeSec) {
                return ParsedSnapshot.stale(
                        "快照时间与当前时间相差 " + delta + " 秒，超过 " + maxAgeSec + " 秒",
                        account, expectedCount, messageTime, positions);
            }
        }

        return new ParsedSnapshot(ParseStatus.PARSED, null, account, expectedCount,
                messageTime, positions);
    }

    private String extractAccount(String[] lines) {
        for (String raw : lines) {
            String line = raw.trim();
            Matcher m = HEADER.matcher(line);
            if (m.matches()) {
                String account = m.group(1).trim();
                return account.isEmpty() ? null : account;
            }
        }
        return null;
    }

    private Integer extractCount(String rawText) {
        Matcher m = COUNT.matcher(rawText);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.valueOf(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 按「N. 币种：」分块；「更新时间」之后的内容属于汇总区，不计入持仓块。
     */
    private List<List<String>> splitBlocks(String[] lines) {
        List<List<String>> blocks = new ArrayList<List<String>>();
        List<String> current = null;
        for (String raw : lines) {
            String line = raw.trim();
            Matcher item = ITEM_START.matcher(line);
            if (item.matches()) {
                if (current != null) {
                    blocks.add(current);
                }
                current = new ArrayList<String>();
                current.add(item.group(2).trim());
                continue;
            }
            if (current == null) {
                continue;
            }
            if (line.startsWith("更新时间")) {
                blocks.add(current);
                current = null;
                continue;
            }
            if (!line.isEmpty()) {
                current.add(line);
            }
        }
        if (current != null) {
            blocks.add(current);
        }
        return blocks;
    }

    private ParsedPosition parsePosition(List<String> block) {
        if (block.isEmpty()) {
            throw new IllegalArgumentException("币种行缺失");
        }
        String coinLine = block.get(0);
        Matcher head = SYMBOL_HEAD.matcher(coinLine);
        if (!head.find()) {
            throw new IllegalArgumentException("币种缺失");
        }
        String symbol = head.group(1).toUpperCase(Locale.ROOT);
        if (!VALID_SYMBOL.matcher(symbol).matches()) {
            throw new IllegalArgumentException("非法币种 " + symbol);
        }

        StringBuilder all = new StringBuilder();
        for (String line : block) {
            all.append(line).append('\n');
        }
        String text = all.toString();

        String direction = extractDirection(text);
        BigDecimal qty = extractDecimal(text, "持仓量");
        BigDecimal entryPrice = extractDecimal(text, "开仓均价");
        BigDecimal currentPrice = extractDecimal(text, "当前价格");
        if (currentPrice == null || currentPrice.compareTo(BigDecimal.ZERO) <= 0) {
            // 数量口径按当前价格计算，必须有效且为正
            throw new IllegalArgumentException("当前价格缺失或非正数");
        }

        Integer leverage = null;
        Matcher lev = COIN_LEVERAGE.matcher(coinLine);
        if (lev.find()) {
            try {
                leverage = Integer.valueOf(lev.group(1));
            } catch (NumberFormatException ignored) {
                leverage = null;
            }
        }
        if (leverage == null || leverage.intValue() <= 0) {
            throw new IllegalArgumentException("币种行杠杆缺失（如 2x）");
        }

        String marginMode = null;
        if (coinLine.contains("全仓")) {
            marginMode = "cross";
        } else if (coinLine.contains("逐仓")) {
            marginMode = "isolated";
        }

        return new ParsedPosition(symbol, direction, qty, entryPrice,
                currentPrice, leverage, marginMode);
    }

    private String extractDirection(String text) {
        Matcher m = DIRECTION.matcher(text);
        if (!m.find()) {
            throw new IllegalArgumentException("方向缺失");
        }
        String value = m.group(1).toUpperCase(Locale.ROOT);
        if ("做多".equals(m.group(1)) || "LONG".equals(value)) {
            return "LONG";
        }
        if ("做空".equals(m.group(1)) || "SHORT".equals(value)) {
            return "SHORT";
        }
        throw new IllegalArgumentException("无法识别方向 " + m.group(1));
    }

    private BigDecimal extractDecimal(String text, String field) {
        Pattern p = Pattern.compile(field + "\\s*[:：]\\s*([0-9]+(?:\\.[0-9]+)?)");
        Matcher m = p.matcher(text);
        if (!m.find()) {
            throw new IllegalArgumentException(field + " 缺失");
        }
        try {
            return new BigDecimal(m.group(1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " 格式非法");
        }
    }

    private LocalDateTime extractTime(String rawText) {
        Matcher m = TIME.matcher(rawText);
        if (!m.find()) {
            return null;
        }
        try {
            return LocalDateTime.parse(m.group(1), TIME_FORMATTER);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
