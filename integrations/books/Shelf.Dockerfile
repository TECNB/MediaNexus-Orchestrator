FROM python:3.12-slim
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 BOOKS_AUTH_ROOT=/authorization BOOKS_MANGA_ROOT=/library/manga BOOKS_NOVEL_ROOT=/library/novels BOOKS_REFRESH_ROOT=/refresh BOOKS_KOMGA_ALLOW_SCAN=false BOOKS_GRIMMORY_ALLOW_SCAN=false
COPY inspection/__init__.py inspection/epub.py inspection/shelf.py inspection/refresh.py inspection/authorization.py inspection/broker.py integrations/books/inspection/
USER 29161:29161
HEALTHCHECK --interval=60s --timeout=6s --start-period=15s --retries=3 CMD ["python", "-m", "integrations.books.inspection.broker", "health"]
ENTRYPOINT ["python", "-m", "integrations.books.inspection.broker"]
CMD ["serve"]
