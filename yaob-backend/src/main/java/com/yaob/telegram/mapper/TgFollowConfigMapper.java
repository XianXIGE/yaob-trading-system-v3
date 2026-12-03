package com.yaob.telegram.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yaob.telegram.entity.TgFollowConfig;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 用户跟随配置 Mapper。 */
@Mapper
public interface TgFollowConfigMapper extends BaseMapper<TgFollowConfig> {

    @Select("SELECT * FROM tg_follow_config WHERE source_id = #{sourceId} ORDER BY id")
    List<TgFollowConfig> findBySourceId(@Param("sourceId") Long sourceId);

    @Select("SELECT * FROM tg_follow_config WHERE source_id = #{sourceId} AND enabled = 1 ORDER BY id")
    List<TgFollowConfig> findEnabledBySourceId(@Param("sourceId") Long sourceId);

    @Select("SELECT * FROM tg_follow_config WHERE user_id = #{userId} AND source_id = #{sourceId} "
            + "AND account_name = #{accountName}")
    TgFollowConfig findByUserSourceAccount(@Param("userId") Long userId,
                                           @Param("sourceId") Long sourceId,
                                           @Param("accountName") String accountName);
}
