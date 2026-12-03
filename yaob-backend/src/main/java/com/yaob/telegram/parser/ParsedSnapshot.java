package com.yaob.telegram.parser;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 持仓快照解析结果（不可变）。
 *
 * <p>{@code status != PARSED} 时 positions 为空列表，调用方必须直接丢弃，
 * 不得进入差异引擎。
 */
public final class ParsedSnapshot {

    private final ParseStatus status;
    private final String reason;
    private final String account;
    private final Integer expectedCount;
    private final LocalDateTime messageTime;
    private final List<ParsedPosition> positions;

    public ParsedSnapshot(ParseStatus status, String reason, String account, Integer expectedCount,
                          LocalDateTime messageTime, List<ParsedPosition> positions) {
        this.status = status;
        this.reason = reason;
        this.account = account;
        this.expectedCount = expectedCount;
        this.messageTime = messageTime;
        this.positions = positions == null
                ? Collections.<ParsedPosition>emptyList()
                : Collections.unmodifiableList(new ArrayList<ParsedPosition>(positions));
    }

    public static ParsedSnapshot ignored(String reason) {
        return new ParsedSnapshot(ParseStatus.IGNORED, reason, null, null, null, null);
    }

    public static ParsedSnapshot incomplete(String reason, String account, Integer expectedCount) {
        return new ParsedSnapshot(ParseStatus.PARSE_INCOMPLETE, reason, account, expectedCount, null, null);
    }

    public static ParsedSnapshot stale(String reason, String account, Integer expectedCount,
                                       LocalDateTime messageTime, List<ParsedPosition> positions) {
        return new ParsedSnapshot(ParseStatus.STALE, reason, account, expectedCount, messageTime, positions);
    }

    public boolean isExecutable() {
        return status == ParseStatus.PARSED;
    }

    public ParseStatus getStatus() {
        return status;
    }

    public String getReason() {
        return reason;
    }

    public String getAccount() {
        return account;
    }

    public Integer getExpectedCount() {
        return expectedCount;
    }

    public LocalDateTime getMessageTime() {
        return messageTime;
    }

    public List<ParsedPosition> getPositions() {
        return positions;
    }

    @Override
    public String toString() {
        return "ParsedSnapshot{status=" + status + ", reason=" + reason
                + ", account=" + account + ", expectedCount=" + expectedCount
                + ", messageTime=" + messageTime + ", positions=" + positions + '}';
    }
}
