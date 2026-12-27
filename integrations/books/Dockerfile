FROM python:3.12-slim
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 BOOKS_READ_ONLY=true BOOKS_WORKER_BIND=books-ingress BOOKS_SMARTSTRM_HOST=oracle-smartstrm BOOKS_MANGA_ROOT=/library/manga BOOKS_NOVEL_ROOT=/library/novels BOOKS_STAGING_ROOT=/stage BOOKS_REFRESH_ROOT=/refresh BOOKS_QUARK_STATE_ROOT=/catalog
COPY worker.py probe.py integrations/books/
COPY novels/public_catalog.py integrations/books/novels/
COPY novels/__init__.py novels/browser.py novels/owner.py integrations/books/novels/
COPY browser_runtime/bridge.py browser_runtime/checks.py integrations/books/browser_runtime/
COPY quark/__init__.py quark/inventory.py quark/smartstrm.py integrations/books/quark/
COPY inspection/__init__.py inspection/epub.py inspection/refresh.py inspection/shelf.py integrations/books/inspection/
COPY manga/__init__.py manga/inventory.py manga/ownership.py manga/catalog.py integrations/books/manga/
USER 1001:1001
HEALTHCHECK --interval=30s --timeout=6s --start-period=10s --retries=3 CMD ["python", "-m", "integrations.books.probe"]
ENTRYPOINT ["python", "-m", "integrations.books.worker"]
