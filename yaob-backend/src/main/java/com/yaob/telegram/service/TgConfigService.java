package com.yaob.telegram.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yaob.common.BusinessException;
import com.yaob.config.CryptoUtil;
import com.yaob.entity.User;
import com.yaob.service.UserService;
import com.yaob.telegram.client.TelegramApiClient;
import com.yaob.telegram.client.TgPollingCursor;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.dto.TgFollowRequest;
import com.yaob.telegram.dto.TgFollowVO;
import com.yaob.telegram.dto.TgSourceRequest;
import com.yaob.telegram.dto.TgSourceVO;
import com.yaob.telegram.entity.TgFollowConfig;
import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.exception.TgErrorCode;
import com.yaob.telegram.exception.TgSourceException;
import com.yaob.telegram.mapper.TgFollowConfigMapper;
import com.yaob.telegram.mapper.TgSignalSourceMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 信号源与跟随配置的管理服务。 */
@Slf4j
@Service
public class TgConfigService {

    private final TgSignalSourceMapper sourceMapper;
    private final TgFollowConfigMapper followMapper;
    private final CryptoUtil cryptoUtil;
    private final ObjectMapper objectMapper;
    private final TelegramApiClient apiClient;
    private final UserService userService;
    private final TgProperties properties;
    private final TgApiGuard guard;

    public TgConfigService(TgSignalSourceMapper sourceMapper,
                           TgFollowConfigMapper followMapper,
                           CryptoUtil cryptoUtil,
                           ObjectMapper objectMapper,
                           TelegramApiClient apiClient,
                           UserService userService,
                           TgProperties properties,
                           TgApiGuard guard) {
        this.sourceMapper = sourceMapper;
        this.followMapper = followMapper;
        this.cryptoUtil = cryptoUtil;
        this.objectMapper = objectMapper;
        this.apiClient = apiClient;
        this.userService = userService;
        this.properties = properties;
        this.guard = guard;
    }

    // ---------------- 信号源（管理员） ----------------

    public TgSourceVO saveSource(TgSourceRequest req) {
        String token = req.getToken().trim();
        TgSignalSource source = sourceMapper.selectOne(Wrappers.<TgSignalSource>lambdaQuery()
                .eq(TgSignalSource::getChatId, req.getChatId())
                .eq(TgSignalSource::getAccountName, req.getAccountName()));

        boolean create = source == null;
        if (create) {
            source = new TgSignalSource();
            source.setStatus("DISCONNECTED");
            source.setLastUpdateId(0L);
            source.setPaused(false);
        }

        // 掩码哨兵 "****xxxx"：沿用库中已加密 Token，不解密回显、不覆盖
        if (!token.startsWith("****")) {
            source.setBotTokenEnc(cryptoUtil.encrypt(token));
        } else if (create) {
            throw new BusinessException(400, "首次配置必须提交真实 Bot Token");
        }

        source.setChatId(req.getChatId());
        source.setChatTitle(req.getChatTitle());
        source.setAccountName(req.getAccountName());
        source.setEnabled(Boolean.TRUE.equals(req.getEnabled()));
        try {
            source.setSenderWhitelist(objectMapper.writeValueAsString(
                    req.getSenderWhitelist() == null ? Collections.<String>emptyList() : req.getSenderWhitelist()));
        } catch (Exception e) {
            throw new BusinessException(400, "白名单格式错误");
        }

        if (create) {
            sourceMapper.insert(source);
        } else {
            sourceMapper.updateById(source);
        }
        log.info("[tg-source] 保存信号源 id={} chatId={} account={}", source.getId(), source.getChatId(), source.getAccountName());
        return toVO(source);
    }

    public List<TgSourceVO> listSources() {
        List<TgSourceVO> result = new ArrayList<TgSourceVO>();
        List<TgSignalSource> sources = sourceMapper.selectList(null);
        if (sources != null) {
            for (TgSignalSource source : sources) {
                result.add(toVO(source));
            }
        }
        return result;
    }

    public void pauseAll(boolean paused) {
        List<TgSignalSource> sources = sourceMapper.selectList(null);
        if (sources == null) return;
        for (TgSignalSource source : sources) {
            source.setPaused(paused);
            sourceMapper.updateById(source);
        }
        log.warn("[tg-source] 全局急停状态被更新为 paused={}", paused);
    }

    public String testSource() {
        List<TgSignalSource> sources = sourceMapper.findEnabledSources();
        if (sources == null || sources.isEmpty()) {
            throw new BusinessException(400, "没有已启用的信号源");
        }
        TgSignalSource source = sources.get(0);
        try {
            String token = cryptoUtil.decrypt(source.getBotTokenEnc());
            apiClient.fetchCurrentMaxUpdateId(token);
            source.setStatus("CONNECTED");
            sourceMapper.updateById(source);
            return "连接正常；请确认 Bot 已关闭隐私模式(/setprivacy)且已加入目标群";
        } catch (TgSourceException e) {
            source.setStatus("ERROR");
            sourceMapper.updateById(source);
            throw new BusinessException(TgErrorCode.TG_API_ERROR.getCode(), "Telegram 接口异常");
        } catch (Exception e) {
            source.setStatus("ERROR");
            sourceMapper.updateById(source);
            log.error("[tg-source] 连通性测试失败 sourceId={}", source.getId(), e);
            throw new BusinessException(TgErrorCode.TG_API_ERROR.getCode(), "Telegram 接口异常");
        }
    }

    private TgSourceVO toVO(TgSignalSource source) {
        TgSourceVO vo = new TgSourceVO();
        vo.setId(source.getId());
        vo.setChatId(source.getChatId());
        vo.setChatTitle(source.getChatTitle());
        vo.setAccountName(source.getAccountName());
        vo.setEnabled(source.getEnabled());
        vo.setStatus(source.getStatus());
        vo.setPaused(source.getPaused());
        String token = "";
        try {
            token = cryptoUtil.decrypt(source.getBotTokenEnc());
        } catch (Exception e) {
            log.warn("[tg-source] Token 解密失败 id={}", source.getId());
        }
        vo.setTokenMasked(TgPollingCursor.maskToken(token));
        try {
            vo.setSenderWhitelist(objectMapper.readValue(source.getSenderWhitelist(),
                    new TypeReference<List<String>>() {}));
        } catch (Exception e) {
            vo.setSenderWhitelist(Collections.<String>emptyList());
        }
        return vo;
    }

    // ---------------- 用户跟随配置 ----------------

    public TgFollowVO saveFollow(TgFollowRequest req, Long userId) {
        User user = userService.findById(userId);
        if (user == null) throw new BusinessException(401, "未登录");
        userService.checkVip(user);

        TgSignalSource source = sourceMapper.selectById(req.getSourceId());
        if (source == null) throw new BusinessException(404, "信号源不存在");

        String mode = guard.resolveExecutionMode(req.getExecutionMode(), req.getConfirmLive());
        BigDecimal pct = req.getFollowPct() == null ? properties.getFollowPctDefault() : req.getFollowPct();
        if (pct.compareTo(properties.getFollowPctMax()) > 0) {
            throw new BusinessException(400, "跟随比例上限 " + properties.getFollowPctMax() + "%");
        }

        TgFollowConfig cfg = followMapper.findByUserSourceAccount(userId, req.getSourceId(), req.getAccountName());
        boolean create = cfg == null;
        if (create) {
            cfg = new TgFollowConfig();
            cfg.setUserId(userId);
            cfg.setSourceId(req.getSourceId());
            cfg.setAccountName(req.getAccountName());
            cfg.setMaxAgeSec(properties.getMaxAgeSec());
        }
        cfg.setEnabled(Boolean.TRUE.equals(req.getEnabled()));
        cfg.setFollowPct(pct);
        cfg.setLeverage(req.getLeverage() == null ? 2 : req.getLeverage());
        cfg.setMaxPositions(req.getMaxPositions() == null ? properties.getMaxPositions() : req.getMaxPositions());
        cfg.setAllowOpen(Boolean.TRUE.equals(req.getAllowOpen()));
        cfg.setAllowClose(Boolean.TRUE.equals(req.getAllowClose()));
        cfg.setAllowReverse(Boolean.TRUE.equals(req.getAllowReverse()));
        cfg.setCooldownSec(req.getCooldownSec() == null ? properties.getCooldownSec() : req.getCooldownSec());
        cfg.setExecutionMode(mode);

        if (create) {
            followMapper.insert(cfg);
        } else {
            followMapper.updateById(cfg);
        }
        log.info("[tg-follow] userId={} 订阅 sourceId={} account={} mode={}",
                userId, req.getSourceId(), req.getAccountName(), mode);
        return toVO(cfg);
    }

    public void toggleFollow(Long sourceId, String accountName, boolean enabled, Long userId) {
        TgFollowConfig cfg = followMapper.findByUserSourceAccount(userId, sourceId, accountName);
        if (cfg == null) throw new BusinessException(404, "跟随配置不存在");
        if (enabled) {
            User user = userService.findById(userId);
            userService.checkVip(user);
        }
        cfg.setEnabled(enabled);
        followMapper.updateById(cfg);
    }

    public List<TgFollowVO> listFollow(Long userId) {
        List<TgFollowVO> result = new ArrayList<TgFollowVO>();
        List<TgFollowConfig> configs = followMapper.selectList(
                Wrappers.<TgFollowConfig>lambdaQuery().eq(TgFollowConfig::getUserId, userId));
        if (configs != null) {
            for (TgFollowConfig cfg : configs) result.add(toVO(cfg));
        }
        return result;
    }

    private TgFollowVO toVO(TgFollowConfig cfg) {
        TgFollowVO vo = new TgFollowVO();
        vo.setId(cfg.getId());
        vo.setSourceId(cfg.getSourceId());
        vo.setAccountName(cfg.getAccountName());
        vo.setEnabled(cfg.getEnabled());
        vo.setFollowPct(cfg.getFollowPct());
        vo.setLeverage(cfg.getLeverage());
        vo.setMaxPositions(cfg.getMaxPositions());
        vo.setAllowOpen(cfg.getAllowOpen());
        vo.setAllowClose(cfg.getAllowClose());
        vo.setAllowReverse(cfg.getAllowReverse());
        vo.setCooldownSec(cfg.getCooldownSec());
        vo.setExecutionMode(cfg.getExecutionMode());
        vo.setLastSyncAt(cfg.getLastSyncAt());
        return vo;
    }
}
