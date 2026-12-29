FROM python:3.12-slim-bookworm
WORKDIR /app

ARG IMAGE_REVISION=unknown

ENV PYTHONUNBUFFERED=1 \
    PYTHONIOENCODING=utf-8 \
    HOST=0.0.0.0 \
    PORT=8000 \
    DATABASE_PATH=/app/data/norhaven.db \
    IMAGE_REVISION=${IMAGE_REVISION}

RUN apt-get update \
  && apt-get install -y --no-install-recommends ca-certificates libstdc++6 \
  && rm -rf /var/lib/apt/lists/*

COPY backend/requirements.lock ./backend/requirements.lock
RUN pip install --no-cache-dir --require-hashes -r ./backend/requirements.lock

COPY backend ./backend

RUN mkdir -p /app/data

WORKDIR /app/backend
EXPOSE 8000
HEALTHCHECK --interval=30s --timeout=8s --retries=3 --start-period=20s \
  CMD ["python", "-c", "from urllib.request import urlopen; [urlopen('http://127.0.0.1:8000' + path, timeout=3) for path in ('/health', '/health/sync')]"]

CMD ["python", "app/main.py"]
