#!/usr/bin/env python3
"""Telegram 私有群/频道消息采集器（MTProto / Telethon）。

定位：当信号群不是自己创建的、拿不到管理员权限，无法把 Bot 拉进群时，
改用「用户账号以普通成员身份被动读取」的方式取消息。

只读纪律（代码层面保证，不是靠自觉）：
  * 从不调用 send_message / forward / edit / delete；
  * 从不调用 get_history 翻历史，只挂 NewMessage 事件被动接收；
  * 断线重连由 Telethon 自动补收离线期间的 update，不算翻历史。

投递：把消息归一成与 Bot API getUpdates 完全一致的结构，POST 给后端
/api/internal/tg/ingest，由后端复用既有解析 / 白名单 / 幂等落库 / 差异 /
闸口 / 执行链路。归一化的意义是 Java 侧 ObjectMapper 能直接反序列化成
现有的 TgUpdate，不需要写任何适配层。

投递失败会退回重试，仍失败则落盘到 /data/spool.jsonl，下次启动自动补发，
避免因为后端重启或网络抖动而静默丢单。
"""
import asyncio
import json
import logging
import os
import signal
import sys
import time
from pathlib import Path
from urllib.parse import urlparse

import aiohttp
from telethon import TelegramClient, events
from telethon.sessions import StringSession
from telethon.tl.types import PeerChannel

logging.basicConfig(
    level=os.environ.get("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s %(levelname)s %(message)s",
    stream=sys.stdout,
)
log = logging.getLogger("tg-ingest")

DATA_DIR = Path(os.environ.get("TG_DATA_DIR", "/data"))
HEARTBEAT_FILE = DATA_DIR / "heartbeat"
SPOOL_FILE = DATA_DIR / "spool.jsonl"
REQUIRED_ENV = ("TG_API_ID", "TG_API_HASH", "TG_SESSION", "TG_CHAT_ID", "TG_INGEST_TOKEN")


class Config:
    pass


CFG = Config()


def required_env(name):
    value = os.environ.get(name, "").strip()
    if not value:
        log.error("missing required env: %s", name)
        sys.exit(2)
    return value


def load_config():
    missing = [n for n in REQUIRED_ENV if not os.environ.get(n, "").strip()]
    if missing:
        log.error("missing required env: %s", ",".join(missing))
        sys.exit(2)
    CFG.api_id = int(required_env("TG_API_ID"))
    CFG.api_hash = required_env("TG_API_HASH")
    CFG.session = required_env("TG_SESSION")
    CFG.chat_id = int(required_env("TG_CHAT_ID"))
    CFG.ingest_url = os.environ.get(
        "TG_INGEST_URL", "http://backend:8100/api/internal/tg/ingest"
    ).strip()
    CFG.ingest_token = required_env("TG_INGEST_TOKEN")
    CFG.timeout = float(os.environ.get("TG_INGEST_TIMEOUT", "10"))
    CFG.proxy = build_proxy(os.environ.get("TG_PROXY", ""))


def build_proxy(raw):
    """把 http://host:port 解析成 Telethon 需要的 (type, host, port)。

    Telethon 连的是 Telegram DC 的 IP:443，不是 api.telegram.org，所以走的是
    HTTP CONNECT 隧道（python-socks 提供），而不是普通 HTTP 代理请求。
    sing-box / Clash 这类混合端口都支持 CONNECT 到任意端口，实测可用。

    返回 None 表示直连。国内机房通常直连不通（DC 的 443 被封），必须配代理。
    """
    raw = (raw or "").strip()
    if not raw:
        return None
    if "://" not in raw:
        raw = "http://" + raw
    parsed = urlparse(raw)
    if not parsed.hostname:
        log.warning("TG_PROXY format invalid, falling back to direct connection")
        return None
    scheme = (parsed.scheme or "http").lower()
    ptype = "socks5" if scheme.startswith("socks5") else "http"
    port = parsed.port or (1080 if ptype == "socks5" else 8080)
    log.info("using %s proxy %s:%s", ptype, parsed.hostname, port)
    return (ptype, parsed.hostname, port)


def to_peer(chat_id):
    """-100xxxxxxxxxx 形式的超级群/频道 id 转成 PeerChannel。

    Telethon 的 get_entity 对裸负数有时会走 PeerUser 分支，显式转换更稳。
    """
    text = str(chat_id)
    if text.startswith("-100"):
        return PeerChannel(int(text[4:]))
    return chat_id


def sender_payload(sender):
    """对齐 Bot API 的 from 字段。

    频道消息的发送者是一个 Channel 实体，只有 title 没有 first_name；
    这里把 title 落到 first_name 上，后端的 TgUpdate.senderName() 才能
    按「username 优先、回退 first_name」的既有规则匹配白名单。
    """
    if sender is None:
        return None
    username = getattr(sender, "username", None)
    name = getattr(sender, "first_name", None) or getattr(sender, "title", None)
    return {
        "id": getattr(sender, "id", 0) or 0,
        "username": username,
        "first_name": name,
    }


def describe(sender):
    if sender is None:
        return "-"
    return (
        getattr(sender, "username", None)
        or getattr(sender, "title", None)
        or str(getattr(sender, "id", "-"))
    )


def build_payload(msg, sender, chat_title):
    """归一成 Bot API update 结构；update_id 直接用 message_id。

    后端按 update_id 递增推进游标，MTProto 的 message_id 在单个 chat 内
    单调递增，正好满足这个假设。
    """
    return {
        "update_id": msg.id,
        "message": {
            "message_id": msg.id,
            "date": int(msg.date.timestamp()) if msg.date else int(time.time()),
            "text": msg.text or "",
            "from": sender_payload(sender),
            "chat": {
                "id": CFG.chat_id,
                "title": chat_title,
                "username": None,
            },
        },
    }


async def deliver(http, payload):
    """投递单条消息，最多 5 次退避重试。

    401 / 404 / 503 属于配置错误（令牌不对、chat_id 未配信号源、接口未启用），
    重试没有意义，直接判失败让调用方落盘并打 ERROR 日志。
    """
    for attempt in range(1, 6):
        try:
            async with http.post(
                CFG.ingest_url,
                json=payload,
                headers={"X-Ingest-Token": CFG.ingest_token},
                timeout=aiohttp.ClientTimeout(total=CFG.timeout),
            ) as resp:
                if resp.status == 200:
                    return True
                if resp.status in (401, 404, 503):
                    log.error(
                        "ingest rejected http %s: check ingest token / chat_id / enabled source",
                        resp.status,
                    )
                    return False
                log.warning("ingest http %s, attempt %s", resp.status, attempt)
        except Exception as exc:
            log.warning("ingest error %s, attempt %s", type(exc).__name__, attempt)
        await asyncio.sleep(min(2 ** attempt, 30))
    return False


def spool(payload):
    try:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        with SPOOL_FILE.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(payload, ensure_ascii=False) + "\n")
    except Exception as exc:
        log.error("spool write failed: %s", type(exc).__name__)


async def replay(http):
    if not SPOOL_FILE.exists() or SPOOL_FILE.stat().st_size == 0:
        return
    lines = SPOOL_FILE.read_text(encoding="utf-8").splitlines()
    SPOOL_FILE.unlink(missing_ok=True)
    log.info("replaying %s spooled messages", len(lines))
    for line in lines:
        try:
            payload = json.loads(line)
        except Exception:
            continue
        if not await deliver(http, payload):
            spool(payload)


async def heartbeat():
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    while True:
        try:
            HEARTBEAT_FILE.write_text(str(int(time.time())), encoding="utf-8")
        except Exception:
            pass
        await asyncio.sleep(30)


async def main():
    load_config()
    DATA_DIR.mkdir(parents=True, exist_ok=True)

    client = TelegramClient(
        StringSession(CFG.session),
        CFG.api_id,
        CFG.api_hash,
        device_model="yaob-reader",
        system_version="Linux",
        app_version="1.0.0",
        proxy=CFG.proxy,
    )
    await client.connect()
    if not await client.is_user_authorized():
        log.error("session not authorized: regenerate TG_SESSION (see tg-ingest/README.md)")
        return 3

    me = await client.get_me()
    log.info("logged in: id=%s username=%s", me.id, me.username or "-")

    chat_title = None
    try:
        entity = await client.get_entity(to_peer(CFG.chat_id))
        chat_title = getattr(entity, "title", None)
        log.info("target chat resolved: %s", chat_title or CFG.chat_id)
    except Exception as exc:
        # 解析失败不致命：handler 里按 event.chat_id 精确比对，照样能收到消息
        log.warning(
            "cannot resolve chat entity now (%s); falling back to chat_id matching",
            type(exc).__name__,
        )

    stop = asyncio.Event()

    def on_signal(*_):
        stop.set()

    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, on_signal)
        except NotImplementedError:
            pass

    async with aiohttp.ClientSession() as http:
        await replay(http)
        hb_task = asyncio.create_task(heartbeat())

        @client.on(events.NewMessage)
        async def on_message(event):
            if event.chat_id is None or int(event.chat_id) != CFG.chat_id:
                return
            msg = event.message
            if not msg.text:
                return
            sender = await event.get_sender()
            payload = build_payload(msg, sender, chat_title)
            if await deliver(http, payload):
                log.info("delivered msg=%s sender=%s", msg.id, describe(sender))
            else:
                spool(payload)
                log.error("delivery failed, spooled msg=%s", msg.id)

        log.info("watching chat %s -> %s", CFG.chat_id, CFG.ingest_url)
        run_task = asyncio.create_task(client.run_until_disconnected())
        stop_task = asyncio.create_task(stop.wait())
        await asyncio.wait({run_task, stop_task}, return_when=asyncio.FIRST_COMPLETED)
        for task in (run_task, stop_task, hb_task):
            task.cancel()

    await client.disconnect()
    log.info("stopped")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(asyncio.run(main()))
    except KeyboardInterrupt:
        sys.exit(0)
