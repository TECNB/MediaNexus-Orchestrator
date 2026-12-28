import base64
import fcntl
import os
import re
import time
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import quote, urlsplit

from ..browser_runtime import checks


ZLIB = 'ZLIBRARY'
LIGHT = 'LIGHT_NOVEL'
ORIGINS = {ZLIB: 'https://zh.z-library.sk', LIGHT: 'https://lnovel.animes.garden'}


class Unavailable(Exception):
    pass


class LibraryUnavailable(Unavailable):
    def __init__(self, failure):
        self.reason = 'HTTP_503' if failure.status == 503 else failure.code
        super().__init__('书库本次访问 Z-Library 收到 HTTP 503，暂时无法完成查询，请稍后再试。'
                         if failure.status == 503 else str(failure))


@contextmanager
def session(source):
    if source == ZLIB:
        from .owner import OwnerClient
        yield OwnerClient()
        return
    directory = os.environ.get('BOOKS_NOVELS_PROFILE_ROOT')
    if source not in ORIGINS or not directory or not Path(directory).is_absolute() or not (Path(directory) / source).is_dir():
        raise Unavailable('尚未配置独立浏览器，请联系管理员。')
    profile = Path(directory) / source
    if profile.is_symlink() or profile.resolve() != profile:
        raise Unavailable('浏览器目录不可用。')
    from playwright.sync_api import sync_playwright
    with (profile / '.worker.lock').open('a') as lock, sync_playwright() as playwright:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        context = playwright.chromium.launch_persistent_context(
            str(profile), accept_downloads=True, service_workers='block', chromium_sandbox=True)
        try:
            with private_page(context, source) as page:
                yield page
        finally:
            context.close()


@contextmanager
def private_page(context, source):
    page = context.new_page()
    try:
        page.set_default_timeout(12000)
        host = urlsplit(ORIGINS[source]).netloc
        assets = set(os.environ.get('BOOKS_NOVELS_ASSET_HOSTS', '').split(',')) - {''}

        def restrict(route):
            request = route.request
            url = urlsplit(request.url)
            if url.scheme == 'https' and (url.netloc == host or (
                    url.netloc in assets and request.resource_type in ('image', 'font', 'stylesheet'))):
                route.continue_()
            else:
                route.abort()

        page.route('**/*', restrict)
        yield page
    finally:
        page.close()


def check_library(page):
    from .owner import OwnerClient
    if isinstance(page, OwnerClient):
        return page.call('status')
    visit(page, ZLIB, '/')
    page.locator('#searchFieldx').first.wait_for(state='attached')
    checks.guard(page, ORIGINS[ZLIB])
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
        raise Unavailable('请在独立浏览器完成登录或验证，再重新搜索。')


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
    from .owner import OwnerClient
    if isinstance(page, OwnerClient):
        return page.call('search', query)
    responses = loaded_images(page) if os.environ.get('BOOKS_READ_ONLY', 'false') == 'false' else None
    deadline = time.monotonic() + 12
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
                                 cover=image(card.locator('img'), responses) if responses is not None else None))
    checks.guard(page, ORIGINS[ZLIB])
    if not recognized:
        raise checks.Failure('SEARCH_PARSE')
    return [(name, author, rows) for (name, author, _), rows in grouped.items()]


def catalog(page, path):
    result = page.request.get(ORIGINS[LIGHT] + '/api/bili/' + path, max_redirects=0, timeout=10000)
    if not result.ok:
        raise Unavailable('轻小说书目暂时无法访问。')
    body = result.json()
    if body.get('ok') is not True:
        raise Unavailable('未能核实轻小说书目，请检查编号或稍后再试。')
    return body['data']


def volumes(page, nid):
    data = catalog(page, 'novel/' + nid)
    title = text(data.get('name'))
    author = '、'.join(filter(None, (text(entry.get('name')) for entry in data.get('authors') or [])))
    rows = []
    for volume in data.get('volumes') or []:
        vid = str(volume.get('vid') or volume.get('id') or '')
        label = text(volume.get('name') or volume.get('title') or volume.get('volume'))
        if label and re.fullmatch('[0-9]{1,16}', vid):
            rows.append(dict(ref=nid + ':' + vid, label=label, language='', size='', cover=None))
    if not title or not rows or len({row['ref'] for row in rows}) != len(rows):
        raise Unavailable('分卷信息不完整或编号有歧义，暂时不能选择。')
    return title, author, rows


RANKINGS = {'weekvisit': '周访问榜', 'monthvisit': '月访问榜', 'weekvote': '周票榜'}


def ranking(page, kind):
    entries = catalog(page, 'top/' + kind)
    if isinstance(entries, dict):
        entries = entries.get('novels', entries.get('items'))
    if not isinstance(entries, list):
        raise Unavailable('榜单结构无法识别。')
    records = []
    for entry in entries:
        nid = str(entry.get('nid') or entry.get('id'))
        title = text(entry.get('name') or entry.get('title'))
        authors = entry.get('authors') or [entry.get('author')]
        if not isinstance(authors, list):
            authors = [authors]
        names = [text(author.get('name') if isinstance(author, dict) else author) for author in authors]
        if title and re.fullmatch('[0-9]{1,12}', nid):
            records.append((nid, title, '、'.join(filter(None, names))))
    if entries and not records:
        raise Unavailable('榜单条目无法识别。')
    return records


def matches(query, title, author):
    return query.casefold() in (title + ' ' + author).casefold()


def light_books(page, query, indexed):
    responses = loaded_images(page)
    direct = re.fullmatch('[0-9]{1,12}', query)
    if direct:
        ids = [query]
        message = '已按轻小说书目编号直查。'
    else:
        ids = [nid for nid, title, author in indexed if matches(query, title, author)
               and re.fullmatch('[0-9]{1,12}', nid)]
        searched, failed = [], []
        for kind, name in RANKINGS.items():
            try:
                entries = ranking(page, kind)
            except Exception:
                failed.append(name)
                continue
            searched.append(name)
            for nid, title, author in entries:
                if matches(query, title, author) and nid not in ids:
                    ids.append(nid)
        if not searched and not ids:
            raise Unavailable('榜单暂不可用，本地书目未匹配。可输入书目编号直查。')
        message = '检索范围：' + '、'.join(['本站已查书目', *searched]) + '。最多显示 5 部，非全站搜索。'
        if failed:
            message += '、'.join(failed) + '暂不可用。'
    books = []
    for nid in ids[:5]:
        title, author, rows = volumes(page, nid)
        if not direct and not matches(query, title, author):
            continue
        visit(page, LIGHT, '/bili/novel/' + nid)
        for row in rows:
            row['cover'] = image(page.locator('img').and_(page.get_by_alt_text(row['label'], exact=True)), responses)
        books.append((title, author, rows))
    return books, message


def verify_volumes(page, selections):
    nid = selections[0][0].split(':')[0]
    current_title, current_author, rows = volumes(page, nid)
    for ref, title, author, label in selections:
        if (title, author) != (current_title, current_author) or [row['ref'] for row in rows if row['label'] == label] != [ref]:
            raise Unavailable('分卷已变化，请重新选择。')
    return nid


def verify_edition(page, selection):
    from .owner import OwnerClient
    if isinstance(page, OwnerClient):
        return page.call('verify', selection)
    ref, title, author, label = selection
    visit(page, ZLIB, ref)
    path = urlsplit(page.url).path
    if not path.startswith(ref + '/') and path != ref:
        raise Unavailable('版本地址已变化，请重新选择。')
    if not page.get_by_text(label, exact=True).count() or (author and not page.get_by_text(author, exact=True).count()):
        raise Unavailable('未能核实版本信息。')


def acquire(page, source, selection, destination, register):
    from .owner import OwnerClient
    if isinstance(page, OwnerClient):
        return page.download(selection, destination, register)
    label = selection[3]
    if source == LIGHT:
        nid = verify_volumes(page, [selection])
        visit(page, LIGHT, '/bili/novel/' + nid)
        group = page.get_by_text(label, exact=True).locator('xpath=ancestor::*[.//button[contains(.,"EPUB")]][1]')
        group.first.wait_for(state='visible')
        if group.count() != 1 or group.locator('button').filter(has_text=re.compile('EPUB', re.I)).count() != 1:
            raise Unavailable('无法确认分卷下载按钮。')
        button = group.get_by_role('button', name=re.compile(r'EPUB\s*下载|下载\s*EPUB', re.I))
    else:
        verify_edition(page, selection)
        button = page.locator('a[href^="/dl/"], button').filter(has_text=re.compile('EPUB', re.I))
    button.first.wait_for(state='visible')
    if button.count() != 1 or not button.is_enabled():
        raise Unavailable('未能确认唯一可用的 EPUB 下载入口。')
    with page.expect_download(timeout=90000) as pending:
        register()
        button.click()
    download = pending.value
    if not download.suggested_filename.lower().endswith('.epub'):
        raise Unavailable('来源未返回 EPUB。')
    download.save_as(destination)
