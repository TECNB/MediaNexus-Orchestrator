FROM mcr.microsoft.com/playwright/python:v1.65.3-noble AS browser
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 BOOKS_READ_ONLY=true HOME=/tmp/home
COPY browser_runtime/requirements.txt /app/requirements.txt
RUN --network=none --mount=type=bind,from=wheels,target=/wheels \
    python3 -m pip --isolated install --disable-pip-version-check --no-cache-dir --no-index --no-compile --no-deps --only-binary=:all: --require-hashes --find-links=/wheels -r requirements.txt
COPY browser_runtime/bridge.py browser_runtime/runtime.py browser_runtime/egress.py browser_runtime/checks.py integrations/books/browser_runtime/
COPY manga/__init__.py manga/catalog.py manga/inventory.py manga/ownership.py integrations/books/manga/
COPY novels/__init__.py novels/browser.py novels/owner.py integrations/books/novels/
USER 1001:1001
HEALTHCHECK --interval=30s --timeout=8s --start-period=30s --retries=3 CMD ["python3", "-m", "integrations.books.browser_runtime.runtime", "health"]
ENTRYPOINT ["python3", "-m", "integrations.books.browser_runtime.runtime"]
CMD ["preflight"]

FROM browser AS kxo-desktop
USER root
RUN --network=none --mount=type=bind,from=wheels,target=/inputs --mount=type=tmpfs,target=/extract \
    set -eu; cd /inputs/desktop; sha256sum --strict -c SHA256SUMS; \
    test "$(dpkg --print-architecture)" = arm64; \
    for package in ./*.deb; do dpkg-deb -x "$package" /extract; done; \
    install -m 0755 /extract/usr/bin/x11vnc /usr/bin/x11vnc; \
    for lib in libvncserver libvncclient; do \
        install -m 0644 "/extract/usr/lib/aarch64-linux-gnu/$lib.so.0.9.14" "/usr/lib/aarch64-linux-gnu/$lib.so.1"; \
    done; \
    for package in x11vnc libvncserver1 libvncclient1; do \
        install -Dm 0644 "/extract/usr/share/doc/$package/copyright" "/usr/share/doc/$package/copyright"; \
    done; \
    ldd /usr/bin/x11vnc > /extract/linked; if grep -q 'not found' /extract/linked; then exit 1; fi; \
    /usr/bin/x11vnc -norc -version
COPY browser_runtime/manual_control.py browser_runtime/maintenance_control.py integrations/books/browser_runtime/
USER 1001:1001
