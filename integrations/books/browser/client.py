"""Shared CDP client for connecting oracle-books-worker to resident browsers."""

import logging
import os
import threading
from contextlib import contextmanager, suppress
from urllib.parse import urlsplit


logger = logging.getLogger(__name__)

BROWSER_CONFIG = {
    'KXO': ('BOOKS_KXO_CDP_URL', 'http://oracle-kxo-browser:9223', 16086),
    'ZLIBRARY': ('BOOKS_ZLIBRARY_CDP_URL', 'http://oracle-zlibrary-browser:9223', 16087),
}

_LOCKS = {source: threading.Lock() for source in BROWSER_CONFIG}


class BrowserUnavailable(RuntimeError):
    def __init__(self, message, reason='CDP_UNAVAILABLE'):
        self.reason = reason
        super().__init__(message)


def cdp_url(source):
    env_key, default_url, _ = BROWSER_CONFIG[source]
    value = os.environ.get(env_key, '').strip()
    if not value:
        return ''
    parsed = urlsplit(value)
    if parsed.scheme not in ('http', 'https') or not parsed.hostname or not parsed.port:
        raise BrowserUnavailable(f'常驻浏览器地址配置无效（{env_key}）', 'CDP_CONFIG')
    return value


def novnc_hint(source):
    _, _, port = BROWSER_CONFIG[source]
    return f'请通过 SSH 转发 noVNC（127.0.0.1:{port}）完成登录后重试。'


@contextmanager
def open_tab(source, *, timeout_ms=12000, route_filter=None):
    """Connect to the resident browser via CDP, open a temporary tab, and close only that tab."""
    url = cdp_url(source)
    if not url:
        raise BrowserUnavailable(f'未配置 {source} 常驻浏览器地址，{novnc_hint(source)}', 'CDP_UNCONFIGURED')
    lock = _LOCKS[source]
    with lock:
        from playwright.sync_api import sync_playwright
        playwright_cm = sync_playwright()
        engine = None
        browser = None
        page = None
        try:
            engine = playwright_cm.__enter__()
            browser = engine.chromium.connect_over_cdp(url, timeout=8000)
            contexts = browser.contexts
            if not contexts:
                raise BrowserUnavailable(f'常驻浏览器缺少默认登录上下文，{novnc_hint(source)}', 'CDP_NO_CONTEXT')
            page = contexts[0].new_page()
            page.set_default_timeout(timeout_ms)
            if route_filter is not None:
                page.route('**/*', route_filter)
        except BrowserUnavailable:
            with suppress(Exception):
                if page is not None:
                    page.close()
            with suppress(Exception):
                if browser is not None:
                    browser.close()
            if engine is not None:
                with suppress(Exception):
                    playwright_cm.__exit__(None, None, None)
            raise
        except Exception as exc:
            logger.warning('books CDP connect failed source=%s error=%s', source, type(exc).__name__)
            with suppress(Exception):
                if page is not None:
                    page.close()
            with suppress(Exception):
                if browser is not None:
                    browser.close()
            if engine is not None:
                with suppress(Exception):
                    playwright_cm.__exit__(None, None, None)
            raise BrowserUnavailable(f'无法连接 {source} 常驻浏览器，请检查浏览器容器状态。{novnc_hint(source)}', 'CDP_UNAVAILABLE') from None

        try:
            yield page
        finally:
            with suppress(Exception):
                page.close()
            with suppress(Exception):
                browser.close()
            with suppress(Exception):
                playwright_cm.__exit__(None, None, None)
