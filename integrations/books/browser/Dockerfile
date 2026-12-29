FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    DISPLAY=:91 \
    LANG=C.UTF-8

RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates \
    chromium \
    dbus-x11 \
    fonts-noto-cjk \
    novnc \
    openbox \
    python3 \
    tigervnc-standalone-server \
    websockify \
    && rm -rf /var/lib/apt/lists/*

RUN useradd -m -u 1001 -s /bin/bash browser && mkdir -p /opt/books-browser /profile && chown -R 1001:1001 /opt/books-browser /profile

COPY browser/cdp_proxy.py browser/start.sh /opt/books-browser/
RUN chmod 0755 /opt/books-browser/start.sh /opt/books-browser/cdp_proxy.py

USER 1001:1001
WORKDIR /opt/books-browser

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD ["python3", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:9222/json/version', timeout=3).read()"]

ENTRYPOINT ["/opt/books-browser/start.sh"]
