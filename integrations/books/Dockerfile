FROM python:3.12-slim
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    BOOKS_WORKER_BIND=0.0.0.0 \
    BOOKS_SMARTSTRM_HOST=oracle-smartstrm \
    BOOKS_MANGA_ROOT=/library/manga \
    BOOKS_NOVEL_ROOT=/library/novels \
    BOOKS_STAGING_ROOT=/stage \
    BOOKS_REFRESH_ROOT=/refresh \
    BOOKS_AUTH_ROOT=/run/books-shelf-auth \
    BOOKS_QUARK_STATE_ROOT=/catalog \
    BOOKS_NOVELS_STATE_ROOT=/novel-catalog \
    BOOKS_KXO_CDP_URL=http://oracle-kxo-browser:9223 \
    BOOKS_ZLIBRARY_CDP_URL=http://oracle-zlibrary-browser:9223
RUN pip install --no-cache-dir playwright==1.51.0
COPY worker.py probe.py integrations/books/
COPY browser/__init__.py browser/client.py browser/checks.py integrations/books/browser/
COPY novels/__init__.py novels/browser.py novels/public_catalog.py integrations/books/novels/
COPY quark/__init__.py quark/inventory.py quark/smartstrm.py integrations/books/quark/
COPY inspection/__init__.py inspection/cbz.py inspection/epub.py inspection/refresh.py inspection/shelf.py inspection/suwayomi.py integrations/books/inspection/
COPY manga/__init__.py manga/inventory.py manga/catalog.py manga/online.py integrations/books/manga/
USER 1001:1001
HEALTHCHECK --interval=30s --timeout=6s --start-period=10s --retries=3 CMD ["python", "-m", "integrations.books.probe"]
ENTRYPOINT ["python", "-m", "integrations.books.worker"]
