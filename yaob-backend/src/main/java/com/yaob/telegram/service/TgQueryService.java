package com.yaob.telegram.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.dto.TgHealthVO;
import com.yaob.telegram.dto.TgSnapshotVO;
import com.yaob.telegram.dto.TgSyncTaskVO;
import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.entity.TgSnapshot;
import com.yaob.telegram.entity.TgSyncTask;
import com.yaob.telegram.mapper.TgSignalSourceMapper;
import com.yaob.telegram.mapper.TgSnapshotMapper;
import com.yaob.telegram.mapper.TgSyncTaskMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 快照 / 任务 / 统计 / 健康检查查询；任务查询强制 user_id 过滤。 */
@Service
public class TgQueryService {

    private final TgSnapshotMapper snapshotMapper;
    private final TgSyncTaskMapper taskMapper;
    private final TgSignalSourceMapper sourceMapper;
    private final TgProperties properties;

    public TgQueryService(TgSnapshotMapper snapshotMapper,
                          TgSyncTaskMapper taskMapper,
                          TgSignalSourceMapper sourceMapper,
                          TgProperties properties) {
        this.snapshotMapper = snapshotMapper;
        this.taskMapper = taskMapper;
        this.sourceMapper = sourceMapper;
        this.properties = properties;
    }

    public Map<String, Object> listSnapshots(int page, int pageSize, String accountName, String parseStatus) {
        Page<TgSnapshot> pager = new Page<>(Math.max(1, page), Math.min(200, Math.max(1, pageSize)));
        IPage<TgSnapshot> result = snapshotMapper.selectPage(pager,
                Wrappers.<TgSnapshot>lambdaQuery()
                        .eq(accountName != null && !accountName.isBlank(), TgSnapshot::getAccountName, accountName)
                        .eq(parseStatus != null && !parseStatus.isBlank(), TgSnapshot::getParseStatus, parseStatus)
                        .orderByDesc(TgSnapshot::getReceivedAt));
        List<TgSnapshotVO> list = new ArrayList<TgSnapshotVO>();
        for (TgSnapshot s : result.getRecords()) {
            TgSnapshotVO vo = new TgSnapshotVO();
            vo.setId(s.getId());
            vo.setAccountName(s.getAccountName());
            vo.setParseStatus(s.getParseStatus());
            vo.setExpectedCount(s.getExpectedCount());
            vo.setMessageTime(s.getMessageTime());
            vo.setRawText(s.getRawText());
            vo.setReceivedAt(s.getReceivedAt());
            list.add(vo);
        }
        return pageResult(list, result.getTotal());
    }

    public Map<String, Object> listSyncTasks(Long userId, int page, int pageSize,
                                             String status, String symbol) {
        Page<TgSyncTask> pager = new Page<>(Math.max(1, page), Math.min(200, Math.max(1, pageSize)));
        IPage<TgSyncTask> result = taskMapper.selectPage(pager,
                Wrappers.<TgSyncTask>lambdaQuery()
                        .eq(TgSyncTask::getUserId, userId)
                        .eq(status != null && !status.isBlank(), TgSyncTask::getStatus, status)
                        .eq(symbol != null && !symbol.isBlank(), TgSyncTask::getSymbol, symbol)
                        .orderByDesc(TgSyncTask::getCreatedAt));
        List<TgSyncTaskVO> list = new ArrayList<TgSyncTaskVO>();
        for (TgSyncTask t : result.getRecords()) {
            TgSyncTaskVO vo = new TgSyncTaskVO();
            vo.setId(t.getId());
            vo.setAction(t.getAction());
            vo.setSymbol(t.getSymbol());
            vo.setDirection(t.getDirection());
            vo.setPlanQty(t.getPlanQty());
            vo.setLeverage(t.getLeverage());
            vo.setClientOrderId(t.getClientOrderId());
            vo.setExchangeOrderId(t.getExchangeOrderId());
            vo.setStatus(t.getStatus());
            vo.setRejectRule(t.getRejectRule());
            vo.setRejectReason(t.getRejectReason());
            vo.setCreatedAt(t.getCreatedAt());
            list.add(vo);
        }
        return pageResult(list, result.getTotal());
    }

    public Map<String, Object> stats(Long userId) {
        List<TgSyncTask> tasks = taskMapper.selectList(
                Wrappers.<TgSyncTask>lambdaQuery().eq(TgSyncTask::getUserId, userId));
        int total = tasks == null ? 0 : tasks.size();
        int dry = 0;
        int rejected = 0;
        Map<String, Integer> reasons = new LinkedHashMap<String, Integer>();
        if (tasks != null) {
            for (TgSyncTask t : tasks) {
                if ("DRY_RUN".equals(t.getStatus())) dry++;
                if ("REJECTED".equals(t.getStatus())) {
                    rejected++;
                    String key = t.getRejectRule() == null ? "UNKNOWN" : t.getRejectRule();
                    Integer count = reasons.get(key);
                    reasons.put(key, count == null ? 1 : count + 1);
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("total", total);
        result.put("dryRun", dry);
        result.put("rejected", rejected);
        result.put("rejectReasons", reasons);
        return result;
    }

    public TgHealthVO health() {
        TgHealthVO vo = new TgHealthVO();
        vo.setEnabled(properties.isEnabled());
        List<TgSignalSource> sources = sourceMapper.findEnabledSources();
        boolean connected = sources != null && !sources.isEmpty()
                && "CONNECTED".equalsIgnoreCase(sources.get(0).getStatus());
        vo.setPollerRunning(properties.isEnabled() && connected);
        vo.setLastError(connected ? null : "Bot 未连接或未启用");

        IPage<TgSnapshot> latest = snapshotMapper.selectPage(new Page<TgSnapshot>(1, 1),
                Wrappers.<TgSnapshot>lambdaQuery().orderByDesc(TgSnapshot::getReceivedAt));
        if (latest.getRecords() != null && !latest.getRecords().isEmpty()) {
            vo.setLastSnapshotAt(latest.getRecords().get(0).getReceivedAt());
        }
        return vo;
    }

    private Map<String, Object> pageResult(List<?> list, long total) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("list", list);
        result.put("total", total);
        return result;
    }
}
