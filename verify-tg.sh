#!/usr/bin/env bash
# ==============================================================================
# verify-tg.sh —— Telegram 跟单模块上线自检（只读，不改数据）
#
# 用法（服务器代码目录，与 docker-compose.prod.yml 同级）：
#   bash verify-tg.sh
#
# 退出码：0 全部通过；1 存在失败项（详见输出 [FAIL]）
# ==============================================================================
set -uo pipefail

APP_DIR="${APP_DIR:-/opt/yaob-trading-system-v3}"
DOMAIN="${DOMAIN:-jarvis-wx.cloud}"
COMPOSE="docker compose -f ${APP_DIR}/docker-compose.prod.yml"
PASS=0; FAIL=0

ok()   { echo "  [OK]   $*"; PASS=$((PASS+1)); }
bad()  { echo "  [FAIL] $*"; FAIL=$((FAIL+1)); }
skip() { echo "  [SKIP] $*"; }

[ -f "${APP_DIR}/.env" ] || { echo "找不到 ${APP_DIR}/.env"; exit 1; }
RP=$(grep '^DB_ROOT_PASSWORD=' "${APP_DIR}/.env" | cut -d= -f2-)
q()  { docker exec yaob-mysql mysql --default-character-set=utf8mb4 -uroot -p"$RP" -N -e "$1" 2>/dev/null; }

echo "======== 1. 容器状态 ========"
for c in yaob-mysql yaob-redis yaob-backend yaob-web; do
  st=$(docker inspect --format '{{.State.Status}}' "$c" 2>/dev/null | head -1)
  [ -z "$st" ] && st="missing"
  [ "$st" = "running" ] && ok "$c running" || bad "$c 状态=$st"
done

echo "======== 2. 表结构（v3.14） ========"
for t in tg_signal_source tg_follow_config tg_snapshot tg_sync_task; do
  n=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='yaob_v3' AND table_name='$t';")
  [ "$n" = "1" ] && ok "$t 存在" || bad "$t 缺失（执行 db-init/04_tg_follow.sql）"
done
n=$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='yaob_v3' AND table_name='open_positions' AND column_name='source';")
[ "$n" = "1" ] && ok "open_positions.source 存在" || bad "open_positions.source 缺失（跟单仓隔离依赖此列）"
n=$(q "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='yaob_v3' AND table_name='open_positions' AND index_name='idx_user_source_status';")
[ "$n" -ge 1 ] && ok "idx_user_source_status 索引存在" || bad "idx_user_source_status 索引缺失"
n=$(q "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='yaob_v3' AND table_name='tg_snapshot' AND index_name='uk_source_message';")
[ "$n" -ge 1 ] && ok "tg_snapshot.uk_source_message 幂等唯一键存在" || bad "tg_snapshot 缺少 (source_id,message_id) 唯一键"

echo "======== 3. 信号源配置 ========"
CNT=$(q "SELECT COUNT(*) FROM yaob_v3.tg_signal_source;")
echo "  配置条数: ${CNT:-0}"
if [ "${CNT:-0}" = "0" ]; then
  skip "尚未配置信号源（后台「信号源配置」页提交 Bot Token / chat_id）"
else
  q "SELECT CONCAT('  启用=',enabled,' 状态=',status,' 群=',IFNULL(chat_title,chat_id),' 账号=',account_name,' 游标=',last_update_id) FROM yaob_v3.tg_signal_source;" | sed 's/^/  /'
  # Token 必须是密文形态 Base64(iv):Base64(ct)，出现明文特征直接判失败
  BAD=$(q "SELECT COUNT(*) FROM yaob_v3.tg_signal_source WHERE bot_token_enc NOT LIKE '%:%' OR bot_token_enc LIKE '%bot%';")
  [ "${BAD:-0}" = "0" ] && ok "Bot Token 为加密存储（未发现明文）" || bad "存在疑似明文 Token，立即停用并轮换"
  EN=$(q "SELECT COUNT(*) FROM yaob_v3.tg_signal_source WHERE enabled=1 AND paused=0;")
  [ "${EN:-0}" -ge 1 ] && ok "存在启用且未急停的信号源" || skip "信号源未启用或已全局急停"
fi

echo "======== 4. 跟随配置 ========"
FC=$(q "SELECT COUNT(*) FROM yaob_v3.tg_follow_config;")
echo "  跟随订阅条数: ${FC:-0}"
q "SELECT CONCAT('  user=',user_id,' source=',source_id,' 账号=',account_name,' 比例=',follow_pct,'% 启用=',enabled) FROM yaob_v3.tg_follow_config LIMIT 10;" | sed 's/^/  /' 2>/dev/null

echo "======== 5. 最近同步记录 ========"
q "SELECT CONCAT('  ',created_at,' ',status,' ',action,' ',IFNULL(symbol,''),' ',IFNULL(reject_rule,''),' ',IFNULL(reject_reason,'')) FROM yaob_v3.tg_sync_task ORDER BY id DESC LIMIT 8;" | sed 's/^/  /'
LAST=$(q "SELECT MAX(created_at) FROM yaob_v3.tg_sync_task;")
[ -n "${LAST:-}" ] && ok "最近同步时间 $LAST" || skip "暂无同步记录（TG_ENABLED=false 或尚未收到快照）"

echo "======== 6. 模块开关 ========"
TGE=$(docker exec yaob-backend printenv TG_ENABLED 2>/dev/null || echo unknown)
echo "  容器内 TG_ENABLED=${TGE}"
[ "$TGE" = "true" ] && ok "模块已开启长轮询" || skip "模块关闭（预期内；配置完成后再改 .env 开启）"
CODE=$(curl -s -m 5 -o /dev/null -w '%{http_code}' http://127.0.0.1:8101/api/ 2>/dev/null)
[ -z "$CODE" ] && CODE=000
[ "$CODE" != "000" ] && ok "后端 HTTP 可达（$CODE）" || bad "后端 8101 不可达"

echo "======== 7. 取消息模式与内部接口 ========"
MODE=$(docker exec yaob-backend printenv TG_MODE 2>/dev/null || echo unknown)
echo "  容器内 TG_MODE=${MODE}"
ITOK=$(docker exec yaob-backend printenv TG_INGEST_TOKEN 2>/dev/null || echo "")
[ -n "$ITOK" ] && ok "投递令牌已注入容器" || skip "TG_INGEST_TOKEN 为空（内部接口会返回 503）"

# 无令牌投递必须被拒；503 表示令牌为空或模块关闭
ICODE=$(curl -s -m 5 -o /dev/null -w '%{http_code}' -X POST \
  -H 'Content-Type: application/json' -d '{}' \
  http://127.0.0.1:8101/api/internal/tg/ingest 2>/dev/null)
ICODE=${ICODE:-000}
case "$ICODE" in
  401) ok "内部 ingest 拒绝无令牌请求（401）" ;;
  503) skip "内部 ingest 未启用（503：令牌为空或 tg.enabled=false）" ;;
  404) bad "内部 ingest 不存在（404）：后端镜像未包含该项改动" ;;
  000) bad "后端不可达，无法验证 ingest 接口" ;;
  *)   bad "内部 ingest 鉴权异常：返回 $ICODE（期望 401）" ;;
esac

# 外部必须打不到该路径
XCODE=$(curl -s -m 6 -k -o /dev/null -w '%{http_code}' -X POST \
  "https://${DOMAIN}/yaob/api/internal/tg/ingest" 2>/dev/null)
XCODE=${XCODE:-000}
case "$XCODE" in
  404) ok "外网访问 /api/internal 已被 nginx 拒绝（404）" ;;
  000) skip "外网自检跳过（HTTPS 不可达）" ;;
  *)   bad "外网可访问内部接口（$XCODE），应被 nginx 挡成 404" ;;
esac

if [ "$MODE" = "mtproto" ]; then
  TST=$(docker inspect --format '{{.State.Status}}' yaob-tg-ingest 2>/dev/null | head -1)
  [ -z "$TST" ] && TST="missing"
  if [ "$TST" = "running" ]; then
    ok "tg-ingest 采集器运行中"
    HB=$(docker exec yaob-tg-ingest sh -c 'cat /data/heartbeat 2>/dev/null' || echo "")
    [ -n "$HB" ] && ok "采集器心跳正常（epoch=$HB）" || skip "尚无心跳（启动不足 30 秒）"
  else
    skip "tg-ingest 未运行（$TST）：需 api_id/api_hash/session 后手动拉起"
  fi
else
  skip "当前为 bot 模式，不检查采集器"
fi

echo
echo "================ 结果: 通过 ${PASS} / 失败 ${FAIL} ================"
[ "$FAIL" -eq 0 ] || exit 1
