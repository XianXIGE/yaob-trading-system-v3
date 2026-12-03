package com.yaob.telegram.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yaob.telegram.entity.TgSnapshot;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 快照留痕 Mapper；insertIgnore 对应唯一键 uk_source_message。 */
@Mapper
public interface TgSnapshotMapper extends BaseMapper<TgSnapshot> {

    @Insert("INSERT IGNORE INTO tg_snapshot "
            + "(source_id, message_id, sender, account_name, raw_text, parsed_json, "
            + " positions_json, expected_count, parse_status, message_time) "
            + "VALUES (#{sourceId}, #{messageId}, #{sender}, #{accountName}, #{rawText}, #{parsedJson}, "
            + "        #{positionsJson}, #{expectedCount}, #{parseStatus}, #{messageTime})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertIgnore(TgSnapshot snapshot);

    @Select("SELECT * FROM tg_snapshot WHERE source_id = #{sourceId} AND message_id = #{messageId}")
    TgSnapshot findBySourceAndMessage(@Param("sourceId") Long sourceId,
                                      @Param("messageId") Long messageId);
}
