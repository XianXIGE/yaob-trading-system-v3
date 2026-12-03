package com.yaob.telegram.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yaob.telegram.entity.TgSignalSource;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 信号源 Mapper。
 *
 * <p>使用 @Mapper 保证在 YaobApplication 的 @MapperScan("com.yaob.mapper") 之外也能被扫描到。
 */
@Mapper
public interface TgSignalSourceMapper extends BaseMapper<TgSignalSource> {

    @Select("SELECT * FROM tg_signal_source WHERE enabled = 1 AND paused = 0 ORDER BY id")
    List<TgSignalSource> findEnabledSources();

    @Select("SELECT * FROM tg_signal_source WHERE id = #{id}")
    TgSignalSource findById(@Param("id") Long id);
}
