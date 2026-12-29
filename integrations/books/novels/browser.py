import base64
import os
import re
import time
from contextlib import contextmanager
from urllib.parse import quote, urlsplit

from ..browser import BrowserUnavailable, checks, novnc_hint, open_tab


ZLIB = 'ZLIBRARY'
LIGHT = 'LIGHT_NOVEL'
ORIGINS = {ZLIB: 'https://zh.z-library.sk', LIGHT: 'https://lnovel.animes.garden'}


class Unavailable(Exception):
    pass


class LibraryUnavailable(Unavailable):
    def __init__(self, failure):
        self.reason = 'HTTP_503' if failure.status == 503 else failure.code
        if failure.status == 503:
            message = '书库本次访问 Z-Library 收到 HTTP 503，暂时无法完成查询，请稍后再试。'
        elif failure.code in ('LOGIN_REQUIRED', 'LOGIN_TIMEOUT', 'CHALLENGE'):
            message = f'{failure}（{novnc_hint(ZLIB)}）'
        else:
            message = str(failure)
        super().__init__(message)


def _route_filter(source):
    host = urlsplit(ORIGINS[source]).netloc
    assets = set(os.environ.get('BOOKS_NOVELS_ASSET_HOSTS', '').split(',')) - {''}

    def restrict(route):
        request = route.request
        url = urlsplit(request.url)
        if url.scheme == 'https' and (
                url.netloc == host or (url.netloc in assets and request.resource_type in ('image', 'font', 'stylesheet'))):
            route.continue_()
        else:
            route.abort()

    return restrict


@contextmanager
def session(source):
    if source != ZLIB:
        raise Unavailable('当前来源不通过常驻浏览器访问。')
    try:
        with open_tab(ZLIB, timeout_ms=12000, route_filter=_route_filter(ZLIB)) as page:
            yield page
    except BrowserUnavailable as error:
        raise Unavailable(str(error)) from None


def check_library(page):
    try:
        visit(page, ZLIB, '/')
        page.locator('#searchFieldx').first.wait_for(state='attached')
        checks.guard(page, ORIGINS[ZLIB])
    except checks.Failure as failure:
        raise LibraryUnavailable(failure) from None
    return True


def visit(page, source, path):
    if source == ZLIB:
        checks.authenticated(page, ORIGINS[source], path, 12000, lambda current: current.locator(
            'a[href*="logout"], [data-action="logout"]').count(), diagnose=True)
        return
    response = page.goto(ORIGINS[source] + path, wait_until='domcontentloaded')
    if not response or not response.ok or not page.url.startswith(ORIGINS[source] + '/'):
        raise Unavailable('来源拒绝访问或暂时不可用，请稍后重新检查。')
    if page.locator('iframe[src*="captcha"], #challenge-form').count() or '/login' in page.url:
        raise Unavailable('请在常驻浏览器完成登录或验证，再重新搜索。')


def loaded_images(page):
    responses = {}

    def remember(response):
        if response.request.resource_type == 'image' and response.ok:
            responses[response.url] = response

    page.on('response', remember)
    return responses


def image(locator, responses):
    if not locator.count():
        return None
    try:
        element = locator.first
        value = element.evaluate('''async img => {
            if (!img.currentSrc || !img.currentSrc.startsWith('https://')) return null
            await img.decode()
            if (img.naturalWidth < 60 || img.naturalHeight < 80) return null
            const canvas = document.createElement('canvas')
            const scale = Math.min(1, 360/img.naturalWidth, 540/img.naturalHeight)
            canvas.width = img.naturalWidth * scale
            canvas.height = img.naturalHeight * scale
            canvas.getContext('2d').drawImage(img, 0, 0, canvas.width, canvas.height)
            try { return canvas.toDataURL('image/jpeg', .88) } catch { return img.currentSrc }
        }''', timeout=2000)
        if value in responses:
            response = responses[value]
            if response.headers.get('content-type', '').split(';')[0] != 'image/jpeg':
                return None
            pixels = response.body()
            if len(pixels) <= 300000 and pixels.startswith(b'\xff\xd8') and pixels.endswith(b'\xff\xd9'):
                return 'data:image/jpeg;base64,' + base64.b64encode(pixels).decode('ascii')
        if value and re.fullmatch(r'data:image/jpeg;base64,[A-Za-z0-9+/=]{1,400000}', value):
            return value
    except Exception:
        return None
    return None


def text(value):
    result = ' '.join(str(value or '').split())[:160]
    if re.search(r'[/\\@]|https?:|cookie|token|signature|password|[a-z0-9]{28,}', result, re.I):
        return ''
    return result


def z_books(page, query):
    responses = loaded_images(page)
    deadline = time.monotonic() + 12
    try:
        visit(page, ZLIB, '/s/' + quote(query, safe=''))
        page.locator('#searchFieldx').first.wait_for(state='attached')
        cards = page.locator('z-bookcard')
        empty = page.get_by_text(re.compile('未找到|没有找到|No results', re.I))
        while True:
            checks.guard(page, ORIGINS[ZLIB])
            if cards.count():
                break
            if empty.count() and empty.first.is_visible():
                checks.guard(page, ORIGINS[ZLIB])
                return []
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise checks.Failure('SEARCH_PARSE')
            page.wait_for_timeout(min(100, remaining * 1000))
        grouped = {}
        recognized = False
        for card in cards.all()[:30]:
            fields = card.evaluate('''card => {
                const field = key => card.getAttribute(key) || card.querySelector(`[slot="${key}"]`)?.textContent || ''
                return ['title','author','extension','href','language','filesize'].map(field)
            }''')
            title, author, extension, path, language, size = fields
            title, author = text(title), text(author)
            match = re.fullmatch(r'/book/(\d+)/([a-zA-Z0-9]+)(?:/[^?#/]*)?/?', path)
            recognized |= bool(title and extension.strip() and match)
            if not title or extension.strip().lower() != 'epub' or not match:
                continue
            identity = '/book/' + '/'.join(match.groups())
            name = re.sub(r'[【（\[(](?:精校|精排|完本|完结|全本|插画|插图|彩插|设定集?|完整版|含|版|[ ·+，、])+[】）\])]', '', title).strip()
            key = (name or title, author, '' if author else identity)
            editions = grouped.setdefault(key, [])
            if not any(row['ref'] == identity for row in editions):
                editions.append(dict(ref=identity, label=title, language=text(language), size=text(size),
                                     cover=image(card.locator('img'), responses)))
        checks.guard(page, ORIGINS[ZLIB])
        if not recognized:
            raise checks.Failure('SEARCH_PARSE')
        return [(name, author, rows) for (name, author, _), rows in grouped.items()]
    except checks.Failure as failure:
        raise LibraryUnavailable(failure) from None


def verify_edition(page, selection):
    ref, title, author, label = selection
    try:
        visit(page, ZLIB, ref)
    except checks.Failure as failure:
        raise LibraryUnavailable(failure) from None
    path = urlsplit(page.url).path
    if not path.startswith(ref + '/') and path != ref:
        raise Unavailable('版本地址已变化，请重新选择。')
    if not page.get_by_text(label, exact=True).count() or (author and not page.get_by_text(author, exact=True).count()):
        raise Unavailable('未能核实版本信息。')


def acquire(page, source, selection, destination, register):
    if source != ZLIB:
        raise Unavailable('当前仅支持 Z-Library 通过常驻浏览器下载。')
    verify_edition(page, selection)
    button = page.locator('a[href^="/dl/"]').filter(has_text=re.compile(r'\bEPUB\b', re.I))
    button.first.wait_for(state='visible')
    if button.count() != 1 or not button.is_enabled():
        raise Unavailable('未能确认唯一可用的 EPUB 下载入口。')
    path = button.get_attribute('href') or ''
    if not re.fullmatch('/dl/' + re.escape(selection[0].split('/')[2]) + '/[a-zA-Z0-9_-]+', path):
        raise Unavailable('无法确认当前版本的 EPUB 入口。')
    with page.expect_download(timeout=90000) as pending:
        register()
        page.route(ORIGINS[ZLIB] + path,
                   lambda route: route.continue_() if route.request.method == 'GET' else route.abort(), times=1)
        button.click()
    download = pending.value
    if not download.suggested_filename.lower().endswith('.epub'):
        raise Unavailable('来源未返回 EPUB。')
    download.save_as(destination)
