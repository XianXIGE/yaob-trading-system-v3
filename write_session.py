#!/usr/bin/env python3
"""把 login.py 打印的 session 写进 .env 的 TG_SESSION（整体用单引号包裹）。

在 /opt/yaob-trading-system-v3 目录下执行：
    python3 write_session.py

直接粘贴 login.py 打印的那一整行即可（带不带 TG_SESSION= 前缀都行）。
用脚本而不是 sed，是因为字符串 session 里可能出现 / + = 等字符，
用 sed 替换容易被解释错，而且会出现在 shell 历史里。
"""
import pathlib
import re
import sys

ENV = pathlib.Path(".env")


def main():
    if not ENV.exists():
        print("当前目录没有 .env，请先 cd /opt/yaob-trading-system-v3")
        return 1

    raw = input("粘贴 login.py 打印的 session：").strip()
    if raw.startswith("TG_SESSION="):
        raw = raw.split("=", 1)[1].strip()
    session = raw.strip("'\"")

    if len(session) < 100:
        print("不像字符串 session（长度 %d），已中止，未修改 .env" % len(session))
        return 1

    text = ENV.read_text(encoding="utf-8")
    line = "TG_SESSION='%s'" % session
    if re.search(r"^TG_SESSION=", text, flags=re.M):
        # 用 lambda 而非字符串模板：替换内容里的反斜杠不会被当成转义序列
        text = re.sub(r"^TG_SESSION=.*$", lambda _m: line, text, flags=re.M)
    else:
        text = text.rstrip("\n") + "\n" + line + "\n"

    ENV.write_text(text, encoding="utf-8")
    print("已写入 TG_SESSION（长度 %d），文件权限建议保持 600" % len(session))
    return 0


if __name__ == "__main__":
    sys.exit(main())
