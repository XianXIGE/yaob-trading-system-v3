package com.yaob.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yaob.config.CryptoUtil;
import com.yaob.entity.User;
import com.yaob.mapper.OpenPositionMapper;
import com.yaob.mapper.StrategyStatMapper;
import com.yaob.mapper.TradeHistoryMapper;
import com.yaob.mapper.UserMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * H8：Hedge 双向持仓逐腿平仓选择逻辑。
 * 覆盖：双持仓逐腿两笔下单、单腿仍一笔、Oneway 仍按 BOTH 净额。
 */
@ExtendWith(MockitoExtension.class)
class PositionServiceCloseLegTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Mock private OpenPositionMapper openPositionMapper;
    @Mock private TradeHistoryMapper tradeHistoryMapper;
    @Mock private StrategyStatMapper strategyStatMapper;
    @Mock private BinanceFapiService fapi;
    @Mock private TradeEngineService tradeEngine;
    @Mock private UserMapper userMapper;
    @Mock private CryptoUtil cryptoUtil;
    @InjectMocks private PositionService positionService;

    private void prepare(String mode, String positionsJson) throws Exception {
        User user = new User();
        user.setId(7L);
        user.setPositionMode(mode);
        user.setBinanceApiKey("encKey");
        user.setBinanceApiSecret("encSecret");
        when(userMapper.selectById(7L)).thenReturn(user);
        when(cryptoUtil.decrypt("encKey")).thenReturn("plainKey");
        when(cryptoUtil.decrypt("encSecret")).thenReturn("plainSecret");

        JsonNode acct = MAPPER.readTree("{\"positions\":" + positionsJson + "}");
        when(fapi.account("plainKey", "plainSecret")).thenReturn(acct);
        when(fapi.closePosition(anyString(), anyDouble(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(MAPPER.readTree("{\"avgPrice\":\"100\"}"));
        when(openPositionMapper.findOpenByUserId(7L)).thenReturn(List.of());
    }

    @Test
    @DisplayName("Hedge 双持仓：LONG/SHORT 各下一笔，各自 qty/side/positionSide")
    void hedgeDualPositionsCloseLegByLeg() throws Exception {
        prepare("hedge", """
                [
                  {"symbol":"BTCUSDT","positionSide":"LONG","positionAmt":"2"},
                  {"symbol":"BTCUSDT","positionSide":"SHORT","positionAmt":"-3"}
                ]
                """);

        positionService.closePositionBySymbol(7L, "BTC/USDT");

        verify(fapi).closePosition("BTCUSDT", 2.0, "SELL", "LONG", "plainKey", "plainSecret");
        verify(fapi).closePosition("BTCUSDT", 3.0, "BUY", "SHORT", "plainKey", "plainSecret");
        verify(fapi, never()).closePosition(eq("BTCUSDT"), anyDouble(), anyString(), eq("BOTH"), anyString(), anyString());
        verifyNoInteractions(tradeHistoryMapper, tradeEngine);
    }

    @Test
    @DisplayName("Hedge 单腿：只下一笔，不平另一侧")
    void hedgeSingleLegClosesOnce() throws Exception {
        prepare("hedge", """
                [{"symbol":"BTCUSDT","positionSide":"LONG","positionAmt":"1.5"}]
                """);

        positionService.closePositionBySymbol(7L, "BTCUSDT");

        verify(fapi, times(1)).closePosition("BTCUSDT", 1.5, "SELL", "LONG", "plainKey", "plainSecret");
        verify(fapi, never()).closePosition(eq("BTCUSDT"), anyDouble(), anyString(), eq("SHORT"), anyString(), anyString());
    }

    @Test
    @DisplayName("Oneway：仍按 BOTH 净额只下一笔")
    void onewayStillClosesNetAmount() throws Exception {
        prepare("oneway", """
                [
                  {"symbol":"BTCUSDT","positionSide":"BOTH","positionAmt":"2"},
                  {"symbol":"BTCUSDT","positionSide":"BOTH","positionAmt":"-1"}
                ]
                """);

        positionService.closePositionBySymbol(7L, "BTCUSDT");

        verify(fapi, times(1)).closePosition("BTCUSDT", 1.0, "SELL", "BOTH", "plainKey", "plainSecret");
        verify(fapi, never()).closePosition(eq("BTCUSDT"), anyDouble(), anyString(), eq("LONG"), anyString(), anyString());
        verify(fapi, never()).closePosition(eq("BTCUSDT"), anyDouble(), anyString(), eq("SHORT"), anyString(), anyString());
    }

    @Test
    @DisplayName("选择逻辑：零仓位与其它 symbol 被忽略，LONG/SHORT 固定顺序")
    void buildCloseLegsIgnoresZeroAndOtherSymbols() throws Exception {
        JsonNode positions = MAPPER.readTree("""
                {"positions":[
                  {"symbol":"BTCUSDT","positionSide":"SHORT","positionAmt":"-3"},
                  {"symbol":"BTCUSDT","positionSide":"LONG","positionAmt":"0"},
                  {"symbol":"ETHUSDT","positionSide":"LONG","positionAmt":"9"},
                  {"symbol":"BTCUSDT","positionSide":"LONG","positionAmt":"2"}
                ]}
                """).get("positions");

        List<PositionService.CloseLeg> legs = PositionService.buildCloseLegs(positions, "BTCUSDT", true);

        assertEquals(List.of(
                new PositionService.CloseLeg("LONG", "SELL", 2.0),
                new PositionService.CloseLeg("SHORT", "BUY", 3.0)), legs);
    }
}
