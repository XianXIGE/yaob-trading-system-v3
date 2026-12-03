package com.yaob.telegram.service;

import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.parser.ParsedSnapshot;

/**
 * D7 执行层实现的快照处理器。
 *
 * <p>轮询层只负责把 PARSED 快照与对应信号源交给实现方，不包含任何交易逻辑。
 */
public interface SnapshotHandler {

    void handle(ParsedSnapshot snapshot, TgSignalSource source, Long snapshotId);
}
