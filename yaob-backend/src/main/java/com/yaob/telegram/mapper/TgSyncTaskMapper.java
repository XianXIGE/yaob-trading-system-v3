package com.yaob.telegram.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yaob.telegram.entity.TgSyncTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 跟单差异动作/执行记录 Mapper。 */
@Mapper
public interface TgSyncTaskMapper extends BaseMapper<TgSyncTask> {

    @Select("SELECT * FROM tg_sync_task WHERE snapshot_id = #{snapshotId} ORDER BY id")
    List<TgSyncTask> findBySnapshotId(@Param("snapshotId") Long snapshotId);

    @Select("SELECT * FROM tg_sync_task WHERE snapshot_id = #{snapshotId} AND user_id = #{userId} ORDER BY id")
    List<TgSyncTask> findBySnapshotAndUser(@Param("snapshotId") Long snapshotId,
                                           @Param("userId") Long userId);

    @Select("SELECT * FROM tg_sync_task WHERE client_order_id = #{clientOrderId}")
    TgSyncTask findByClientOrderId(@Param("clientOrderId") String clientOrderId);
}
