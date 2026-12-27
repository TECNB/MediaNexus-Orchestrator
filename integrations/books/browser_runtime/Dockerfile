FROM mcr.microsoft.com/playwright/python:v1.65.3-noble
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
