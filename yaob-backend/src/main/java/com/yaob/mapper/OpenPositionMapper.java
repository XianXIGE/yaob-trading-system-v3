package com.yaob.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yaob.entity.OpenPosition;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface OpenPositionMapper extends BaseMapper<OpenPosition> {

    @Select("SELECT * FROM open_positions WHERE user_id = #{userId} AND status = 'OPEN' ORDER BY opened_at DESC")
    List<OpenPosition> findOpenByUserId(@Param("userId") Long userId);

    @Select("SELECT * FROM open_positions WHERE user_id = #{userId} AND symbol = #{symbol} AND status = 'OPEN'")
    OpenPosition findOpenByUserIdAndSymbol(@Param("userId") Long userId, @Param("symbol") String symbol);

    /** 跟单专用：只读取 TELEGRAM_FOLLOW 来源的持仓，杜绝误平策略 A–H 或手动仓。 */
    @Select("SELECT * FROM open_positions WHERE user_id = #{userId} AND source = #{source} AND status = 'OPEN'")
    List<OpenPosition> findOpenByUserIdAndSource(@Param("userId") Long userId, @Param("source") String source);
}
