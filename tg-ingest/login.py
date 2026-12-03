#!/usr/bin/env python3
"""首次登录，生成字符串 session。

只跑一次。执行为交互式：会让你输手机号（含国家码，如 +8613800138000）、
Telegram 发来的 5 位验证码，以及两步验证密码（如果开了）。

    docker run --rm -it \
      -e TG_API_ID=1234567 \
      -e TG_API_HASH=abcdef0123456789abcdef0123456789 \
      yaob-tg-ingest:1.0.0 python login.py

把最后打印的那一整行写进 .env 的 TG_SESSION（用单引号包住，避免特殊字符被 shell 吃掉）。
"""
import os
import sys
from urllib.parse import urlparse

from telethon.sessions import StringSession
from telethon.sync import TelegramClient


def build_proxy(raw):
    """登录同样要连 Telegram DC，国内机房必须走代理。"""
    raw = (raw or "").strip()
    if not raw:
        return None
    if "://" not in raw:
        raw = "http://" + raw
    parsed = urlparse(raw)
    if not parsed.hostname:
        return None
    ptype = "socks5" if (parsed.scheme or "").lower().startswith("socks5") else "http"
    return (ptype, parsed.hostname, parsed.port or (1080 if ptype == "socks5" else 8080))


def main():
    api_id = int(os.environ.get("TG_API_ID") or input("api_id: ").strip())
    api_hash = (os.environ.get("TG_API_HASH") or input("api_hash: ").strip()).strip()
    proxy = build_proxy(os.environ.get("TG_PROXY"))
    if proxy:
        print("using proxy %s:%s" % (proxy[1], proxy[2]))

    with TelegramClient(
        StringSession(),
        api_id,
        api_hash,
        device_model="yaob-reader",
        system_version="Linux",
        app_version="1.0.0",
        proxy=proxy,
    ) as client:
        me = client.get_me()
        print()
        print("logged in: id=%s username=%s" % (me.id, me.username or "-"))
        print()
        print("把下面这一整行写进 .env（单引号包住）：")
        print("TG_SESSION='%s'" % client.session.save())
    return 0


if __name__ == "__main__":
    sys.exit(main())
