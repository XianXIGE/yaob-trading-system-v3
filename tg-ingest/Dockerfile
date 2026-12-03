# Telegram 消息采集器（MTProto / Telethon），只读。
# 运行用户非 root，/data 卷用于 spool 落盘与心跳文件。
FROM python:3.11-slim

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    TZ=Asia/Shanghai

WORKDIR /app

# 国内拉 PyPI 很慢，默认走清华镜像；境外机器可 --build-arg 覆盖为官方源
ARG PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple

COPY requirements.txt ./
RUN pip install --no-cache-dir -i "$PIP_INDEX_URL" -r requirements.txt

COPY ingest.py login.py ./

RUN useradd -r -u 10001 -g root tgingest \
    && mkdir -p /data \
    && chown -R 10001:root /data

USER 10001

VOLUME ["/data"]

# 心跳文件 3 分钟未更新即判定采集器失联（Telethon 内部重连也覆盖不到时才会发生）
HEALTHCHECK --interval=60s --timeout=5s --start-period=60s --retries=3 \
  CMD python -c "import time,pathlib,sys; p=pathlib.Path('/data/heartbeat'); sys.exit(0 if p.exists() and time.time()-float(p.read_text())<180 else 1)"

CMD ["python", "-u", "ingest.py"]
