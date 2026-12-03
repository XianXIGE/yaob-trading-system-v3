package com.yaob.telegram.diff;

import com.yaob.telegram.parser.ParsedPosition;
import com.yaob.telegram.parser.ParsedSnapshot;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * D4 差异引擎：目标快照与当前持仓对比，输出待执行动作。
 *
 * <p>纯函数：无 IO、无 Spring 依赖、不修改入参、不依赖实体类。
 * 输入顺序不影响输出顺序；输出按 symbol → direction → action 排序。
 */
public final class DiffEngine {

    public static final String ACTION_OPEN = "OPEN";
    public static final String ACTION_CLOSE = "CLOSE";
    public static final String ACTION_REVERSE = "REVERSE";
    public static final String ACTION_HOLD = "HOLD";
    public static final String ACTION_CLOSE_ALL = "CLOSE_ALL";

    public static final String REASON_TARGET_ONLY = "TARGET_ONLY";
    public static final String REASON_CURRENT_ONLY = "CURRENT_ONLY";
    public static final String REASON_OPPOSITE_DIRECTION = "OPPOSITE_DIRECTION";
    public static final String REASON_SAME_KEY = "SAME_KEY";
    public static final String REASON_EMPTY_TARGET = "EMPTY_TARGET";

    private static final Comparator<Key> KEY_COMPARATOR =
            Comparator.comparing(Key::getSymbol, Comparator.nullsFirst(String::compareTo))
                    .thenComparing(Key::getDirection, Comparator.nullsFirst(String::compareTo));

    private static final Comparator<SyncAction> ACTION_COMPARATOR =
            Comparator.comparing(SyncAction::getSymbol, Comparator.nullsFirst(String::compareTo))
                    .thenComparing(SyncAction::getDirection, Comparator.nullsFirst(String::compareTo))
                    .thenComparing(SyncAction::getAction, Comparator.nullsFirst(String::compareTo));

    private DiffEngine() {
    }

    /**
     * 计算目标持仓与当前持仓的差异。
     *
     * <p>语义优先级：先按 (symbol, direction) 精确匹配产生 HOLD；
     * 剩余目标与剩余当前持仓按同 symbol 反向配对产生 REVERSE；
     * 未配对的目标产生 OPEN，未配对的当前持仓产生 CLOSE。
     * 目标为空且当前非空时只产生一条 CLOSE_ALL。
     */
    public static List<SyncAction> diff(List<ParsedPosition> target, List<CurrentPosition> current) {
        List<ParsedPosition> safeTarget = target == null ? Collections.emptyList() : target;
        List<CurrentPosition> safeCurrent = current == null ? Collections.emptyList() : current;

        if (safeTarget.isEmpty()) {
            if (safeCurrent.isEmpty()) {
                return Collections.emptyList();
            }
            return Collections.singletonList(new SyncAction(
                    ACTION_CLOSE_ALL, null, null, null, null, null, REASON_EMPTY_TARGET));
        }

        TreeMap<Key, ParsedPosition> targetMap = new TreeMap<>(KEY_COMPARATOR);
        for (ParsedPosition position : safeTarget) {
            if (position == null) {
                continue;
            }
            Key key = new Key(position.getSymbol(), position.getDirection());
            ParsedPosition previous = targetMap.get(key);
            if (previous == null || compareTarget(position, previous) > 0) {
                targetMap.put(key, position);
            }
        }

        TreeMap<Key, CurrentPosition> currentMap = new TreeMap<>(KEY_COMPARATOR);
        for (CurrentPosition position : safeCurrent) {
            if (position == null) {
                continue;
            }
            Key key = new Key(position.getSymbol(), position.getDirection());
            CurrentPosition previous = currentMap.get(key);
            if (previous == null || compareCurrent(position, previous) > 0) {
                currentMap.put(key, position);
            }
        }

        List<SyncAction> actions = new ArrayList<>();
        Set<Key> consumedTargets = new HashSet<>();
        Set<Key> consumedCurrents = new HashSet<>();

        // 1) 精确同 key：HOLD（MVP 不做同向数量微调）
        for (Map.Entry<Key, ParsedPosition> entry : targetMap.entrySet()) {
            Key key = entry.getKey();
            if (currentMap.containsKey(key)) {
                actions.add(hold(entry.getValue()));
                consumedTargets.add(key);
                consumedCurrents.add(key);
            }
        }

        // 2) 剩余项按同 symbol 反向配对：REVERSE；否则 OPEN
        for (Map.Entry<Key, ParsedPosition> entry : targetMap.entrySet()) {
            Key key = entry.getKey();
            if (consumedTargets.contains(key)) {
                continue;
            }
            String oppositeDirection = opposite(key.getDirection());
            Key oppositeKey = oppositeDirection == null ? null : new Key(key.getSymbol(), oppositeDirection);
            CurrentPosition opposite = oppositeKey == null ? null : currentMap.get(oppositeKey);
            if (opposite != null && !consumedCurrents.contains(oppositeKey)) {
                actions.add(reverse(entry.getValue()));
                consumedTargets.add(key);
                consumedCurrents.add(oppositeKey);
            } else {
                actions.add(open(entry.getValue()));
                consumedTargets.add(key);
            }
        }

        // 3) 剩余当前持仓：CLOSE
        for (Map.Entry<Key, CurrentPosition> entry : currentMap.entrySet()) {
            Key key = entry.getKey();
            if (!consumedCurrents.contains(key)) {
                actions.add(close(entry.getValue()));
            }
        }

        actions.sort(ACTION_COMPARATOR);
        return Collections.unmodifiableList(actions);
    }

    /**
     * 从解析快照取目标持仓后调用 {@link #diff(List, List)}。
     *
     * <p>调用方需先确认 {@code snapshot.isExecutable()}；本方法不替调用方丢弃非可执行快照。
     */
    public static List<SyncAction> toActions(ParsedSnapshot snapshot, List<CurrentPosition> current) {
        Objects.requireNonNull(snapshot, "snapshot");
        return diff(snapshot.getPositions(), current);
    }

    private static SyncAction open(ParsedPosition position) {
        return new SyncAction(ACTION_OPEN, position.getSymbol(), position.getDirection(),
                position.getQty(), position.getLeverage(), position.getCurrentPrice(), REASON_TARGET_ONLY);
    }

    private static SyncAction close(CurrentPosition position) {
        return new SyncAction(ACTION_CLOSE, position.getSymbol(), position.getDirection(),
                position.getQty(), null, null, REASON_CURRENT_ONLY);
    }

    private static SyncAction reverse(ParsedPosition position) {
        return new SyncAction(ACTION_REVERSE, position.getSymbol(), position.getDirection(),
                position.getQty(), position.getLeverage(), position.getCurrentPrice(), REASON_OPPOSITE_DIRECTION);
    }

    private static SyncAction hold(ParsedPosition position) {
        return new SyncAction(ACTION_HOLD, position.getSymbol(), position.getDirection(),
                position.getQty(), position.getLeverage(), position.getCurrentPrice(), REASON_SAME_KEY);
    }

    private static String opposite(String direction) {
        if ("LONG".equals(direction)) {
            return "SHORT";
        }
        if ("SHORT".equals(direction)) {
            return "LONG";
        }
        return null;
    }

    /** 重复 key 时按确定性规则择一，避免输入顺序影响结果。 */
    private static int compareTarget(ParsedPosition a, ParsedPosition b) {
        int result = compareBigDecimal(a.getQty(), b.getQty());
        if (result != 0) return result;
        result = compareNullable(a.getLeverage(), b.getLeverage());
        if (result != 0) return result;
        result = compareBigDecimal(a.getCurrentPrice(), b.getCurrentPrice());
        if (result != 0) return result;
        result = compareBigDecimal(a.getEntryPrice(), b.getEntryPrice());
        if (result != 0) return result;
        return compareNullable(a.getMarginMode(), b.getMarginMode());
    }

    /** 重复 key 时按确定性规则择一，避免输入顺序影响结果。 */
    private static int compareCurrent(CurrentPosition a, CurrentPosition b) {
        int result = compareBigDecimal(a.getQty(), b.getQty());
        if (result != 0) return result;
        return compareNullable(a.getSource(), b.getSource());
    }

    private static int compareBigDecimal(BigDecimal a, BigDecimal b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        return a.compareTo(b);
    }

    private static <T extends Comparable<T>> int compareNullable(T a, T b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        return a.compareTo(b);
    }

    private static final class Key {
        private final String symbol;
        private final String direction;

        private Key(String symbol, String direction) {
            this.symbol = symbol;
            this.direction = direction;
        }

        private String getSymbol() {
            return symbol;
        }

        private String getDirection() {
            return direction;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            Key key = (Key) o;
            return Objects.equals(symbol, key.symbol) && Objects.equals(direction, key.direction);
        }

        @Override
        public int hashCode() {
            return Objects.hash(symbol, direction);
        }
    }
}
