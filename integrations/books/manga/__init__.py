import base64
import ipaddress
import json
import os
import re
import socket
import subprocess
import tempfile
import time
import zipfile
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import urlsplit

from ..browser_runtime import checks
from .catalog import book_id, parse_rows, remaining_bytes, require, text
from .inventory import identifiers, inventory as read_inventory
from .ownership import exclusive_profile


ORIGIN = 'https://kxo.moe'


@contextmanager
def session():
    with exclusive_profile() as profile:
        from playwright.sync_api import sync_playwright
        with sync_playwright() as engine, browser_page(engine, profile) as page:
            yield page


@contextmanager
def browser_page(engine, profile):
    proxy = {'server': 'http://books-egress:3128'} if os.environ.get('BOOKS_BROWSER_SOURCE') == 'KXO' else None
    with engine.chromium.launch_persistent_context(str(profile), accept_downloads=False,
                                                    service_workers='block', chromium_sandbox=True, proxy=proxy) as context:
        def route_request(route):
            request = route.request
            parts = urlsplit(request.url)
            if (parts.scheme == 'https' and parts.netloc == 'kxo.moe'
                    and parts.path != '/getdownurl.php' and request.resource_type not in ('image', 'media')):
                route.continue_()
            else:
                route.abort()
        context.route('**/*', route_request)
        page = context.new_page()
        page.set_default_timeout(10000)
        yield page


def visit(page, path):
    response = page.goto(ORIGIN + path, wait_until='domcontentloaded')
    require(response and response.ok and page.url.startswith(ORIGIN + '/'))
    require(not re.search('驗證碼|验证码|人機驗證|Just a moment', page.title(), re.I))


PAGE_STATE = r'''() => {
    const controls = document.querySelectorAll('a,button,[role="link"],[role="button"],input[type="submit"],input[type="button"]');
    for (const control of controls) {
        if (!control.getClientRects().length || getComputedStyle(control).visibility === 'hidden') continue;
        const labels = [control.innerText, control.getAttribute('aria-label'), control.getAttribute('value'), control.title];
        if (labels.some(label => /^(登入|登錄|登录)$/.test((label || '').replace(/\s/g, '')))) return 'login';
    }
'''

CONTROL_STATE = PAGE_STATE + 'return true; }'
PAGE_STATE += "if (document.readyState !== 'complete' || !document.body) return false;"
HOME_STATE = PAGE_STATE + 'return true; }'
ACCOUNT_STATE = PAGE_STATE + r'''
    const visible = document.body.innerText;
    if (new TextEncoder().encode(visible).length > 256 * 1024) return 'ambiguous';
    const body = visible.normalize('NFKC').replace(/\s/g, '');
    const labels = ['VIP開通日期', 'VIP期限至', 'VIP額度:每月', 'VIP每月額度:'];
    let previous = -1;
    for (const label of labels) {
        const position = body.indexOf(label);
        if (position !== body.lastIndexOf(label)) return 'ambiguous';
        if (position < 0) return false;
        if (position <= previous) return 'ambiguous';
        previous = position;
    }
    const quota = body.slice(previous).split(/免費每月額度:|額外額度剩餘:/, 1)[0];
    if (quota.indexOf('剩餘:') !== quota.lastIndexOf('剩餘:')) return 'ambiguous';
    const pair = /^VIP每月額度:([0-9]{1,8}\.[0-9])M[|,;。·、.()\[\]/-]*剩餘:([0-9]{1,8}\.[0-9])M(?![a-zA-Z0-9])/.exec(quota);
    if (!pair) return /[0-9]M[a-zA-Z0-9]/.test(quota) ? 'ambiguous' : false;
    const tenths = value => Number(value.replace('.', ''));
    const total = tenths(pair[1]);
    const left = tenths(pair[2]);
    if (left > total) return 'ambiguous';
    if (body.includes('用VIP額度:')) {
        const used = /本月已[|,;。·、.()\[\]/-]*用VIP額度:([0-9]{1,8}\.[0-9])M(?=VIP每月額度:|[^a-zA-Z0-9]|$)/.exec(body);
        if (!used || used.index >= previous || body.indexOf('用VIP額度:') !== body.lastIndexOf('用VIP額度:')
            || tenths(used[1]) + left !== total) return 'ambiguous';
    }
    return true;
}'''


def page_ready(page, path, script):
    if page.url != ORIGIN + path:
        raise checks.Failure('LOGIN_UNKNOWN')
    state = page.evaluate(script)
    if state == 'login':
        raise checks.Failure('LOGIN_REQUIRED')
    if state == 'ambiguous' or page.url != ORIGIN + path:
        raise checks.Failure('LOGIN_UNKNOWN')
    return state is True


def remaining_ms(deadline):
    remaining = int((deadline - time.monotonic()) * 1000)
    if remaining <= 0:
        raise checks.Failure('LOGIN_TIMEOUT')
    return remaining


def guard_results(page):
    checks.guard(page, ORIGIN)
    if page.evaluate(CONTROL_STATE) is not True:
        raise checks.Failure('LOGIN_REQUIRED')


def check_login(page):
    checks.authenticated(page, ORIGIN, '/my.php', 10000,
                         lambda current: page_ready(current, '/my.php', ACCOUNT_STATE))


def search(page, query):
    require(isinstance(query, str) and 0 < len(query.strip()) <= 80)
    deadline = time.monotonic() + 10
    check_login(page)
    checks.authenticated(page, ORIGIN, '/', remaining_ms(deadline),
                         lambda current: page_ready(current, '/', HOME_STATE))
    field = page.locator('input[type=search]:visible, input[name=key]:visible, input[name=keyword]:visible, input[placeholder*=搜]:visible')
    field.fill(query.strip(), timeout=remaining_ms(deadline))
    checks.guard(page, ORIGIN)
    if not page_ready(page, '/', HOME_STATE):
        raise checks.Failure('LOGIN_UNKNOWN')
    with page.expect_navigation(wait_until='domcontentloaded') as navigation:
        field.press('Enter', timeout=remaining_ms(deadline))
    checks.response_ok(page, navigation.value, ORIGIN)
    guard_results(page)
    require(page.url.startswith(ORIGIN + '/') and urlsplit(page.url).path != '/getdownurl.php')
    page.wait_for_function(r'''() => document.querySelector('a[href*="/c/"]') || /沒有找到|没有找到|查無結果/.test(document.body.innerText)''')
    anchors = page.locator('a[href*="/c/"]').evaluate_all('''links => links.map(link => ({
        href:link.href, title:link.innerText.trim() || link.title || link.querySelector('img')?.alt
    }))''')
    books = {}
    for anchor in anchors:
        match = re.fullmatch(r'https://kxo\.moe/c/([1-9][0-9]{0,11})\.htm', anchor['href'])
        if match and anchor.get('title'):
            book = match[1]
            books.setdefault(book, dict(bookId=book, title=text(anchor['title'])))
    guard_results(page)
    if not books and (anchors or not re.search('沒有找到|没有找到|查無結果', page.locator('body').inner_text())):
        raise checks.Failure('SEARCH_PARSE')
    return {'books': list(books.values())}


def detail(page, book):
    path = f'/c/{book_id(book)}.htm'
    visit(page, path)
    require(urlsplit(page.url).path == path)
    epub = page.get_by_role('tab', name='EPUB', exact=True)
    if epub.count() == 1 and epub.is_visible():
        epub.click()
    links = page.locator('a[href*="getdownurl.php"][href*="mobi=2"]')
    links.first.wait_for(state='attached')
    rows = links.evaluate_all(r'''links => links.flatMap(link => {
        const row = link.closest('tr,li'); if (!row) return [{href:link.href, label:'', description:''}];
        const cells = Array.from(row.querySelectorAll('td,span,strong')).map(cell => cell.textContent.trim());
        const label = cells.find(value => /^(第?\s*\d+\s*卷|卷\s*\d+)$|番外|特別篇|特别篇|外傳|外传|[話话]/.test(value));
        return [{href:link.href, label:label || '', description:row.textContent}];
    })''')
    stock = read_inventory(book)
    volumes = parse_rows(book, rows, stock)
    remaining = remaining_bytes(page.locator('body').inner_text())
    if remaining is None:
        account = page.get_by_role('link', name=re.compile('我的額度|下載額度|账户额度|帳戶額度|個人設定|个人设置'))
        if account.count() == 1:
            parts = urlsplit(account.evaluate('link => link.href'))
            if (parts.scheme == 'https' and parts.netloc == 'kxo.moe'
                    and re.fullmatch(r'/(?:user|my|account|setting|settings|vip|quota)(?:/|\.php|\.htm)?', parts.path)):
                visit(page, parts.path)
                remaining = remaining_bytes(page.locator('body').inner_text())
    return dict(volumes=volumes, remainingBytes=remaining,
                automaticEligible=stock is not None and not stock.manual_only)


def transfer(url, target, limit):
    require(isinstance(url, str) and not re.search(r'[\x00-\x20"\\\x7f]', url))
    parts = urlsplit(url)
    require(parts.scheme == 'https' and parts.hostname and parts.port in (None, 443)
            and parts.username is None and re.fullmatch('[a-z0-9.-]+', parts.hostname))
    address = socket.gethostbyname(parts.hostname)
    require(ipaddress.ip_address(address).is_global)
    command = ['curl', '-q', '--config', '-', '--globoff', '--fail', '--silent', '--proto', '=https',
               '--resolve', f'{parts.hostname}:443:{address}', '--connect-timeout', '10', '--max-time', '135',
               '--max-filesize', str(limit), '--noproxy', '*']
    subprocess.run(command, input=f'url = "{url}"\n'.encode(), stdout=target,
                   stderr=subprocess.DEVNULL, timeout=140, check=True)
    require(0 < target.tell() <= limit)
    target.seek(0)


def cover(page, book):
    path = f'/c/{book_id(book)}.htm'
    visit(page, path)
    require(urlsplit(page.url).path == path)
    url = page.locator('meta[property="og:image"]').get_attribute('content')
    with tempfile.TemporaryFile() as target:
        transfer(url, target, 1024**2)
        image = target.read()
    require(image.startswith((b'\xff\xd8\xff', b'\x89PNG\r\n\x1a\n')))
    return {'base64': base64.b64encode(image).decode('ascii')}


def identity(payload):
    source, book, volume = payload['itemId'].split(':')
    require(source == payload['source'] == 'KXO')
    return book_id(book), book_id(volume)


def selection(page, payload):
    book, volume = identity(payload)
    catalog = detail(page, book)
    selected, = [row for row in catalog['volumes'] if row['itemId'] == payload['itemId']]
    expected = 'OTHER' if payload.get('replaceExisting') is True else 'MISSING'
    require(selected['stock'] == expected)
    return book, volume


def staged(payload):
    task = payload['taskId']
    require(re.fullmatch('[a-zA-Z0-9_-]{1,80}', task))
    book, volume = identity(payload)
    root = Path(os.environ['BOOKS_STAGING_ROOT'])
    require(root.is_absolute() and root.is_dir() and not root.is_symlink())
    directory = root / task
    require(not directory.is_symlink() and directory.resolve().parent == root.resolve())
    return directory / f'KXO-{book}-{volume}.epub'


def receipt(payload):
    artifact = staged(payload)
    marker = artifact.with_suffix('.sent')
    require(artifact.is_file() and not artifact.is_symlink() and marker.is_file() and not marker.is_symlink())
    return dict(artifactId=artifact.name, sizeBytes=artifact.stat().st_size)


def download(page, payload):
    artifact = staged(payload)
    directory = artifact.parent
    directory.mkdir(mode=0o700, exist_ok=True)
    marker = artifact.with_suffix('.sent')
    if artifact.is_file():
        return receipt(payload)
    require(not artifact.exists() and not artifact.is_symlink())
    if marker.exists():
        raise RuntimeError('下载结果待核实，请勿重复申请')
    book, volume = selection(page, payload)
    require(re.search('登出|退出登录|退出登錄', page.locator('body').inner_text()))
    with tempfile.NamedTemporaryFile(dir=directory, delete=False) as target:
        marker.touch(exist_ok=False)
        try:
            response = page.request.get(f'{ORIGIN}/getdownurl.php?b={book}&v={volume}&mobi=2&vip=0&json=1',
                                        max_redirects=0, timeout=35000)
            require(response.status == 200 and len(response.body()) <= 32768)
            transfer(json.loads(response.body())['url'], target, 300 * 1024**2)
            with zipfile.ZipFile(target) as archive:
                require(archive.getinfo('mimetype').file_size == 20 and archive.read('mimetype') == b'application/epub+zip')
                require(identifiers(archive) == ((book, volume), 'OWNED'))
            os.link(target.name, artifact)
        finally:
            Path(target.name).unlink(missing_ok=True)
    return dict(artifactId=artifact.name, sizeBytes=artifact.stat().st_size)


def handle(action, payload):
    require(action in ('status', 'search', 'volumes', 'cover', 'validate', 'download', 'receipt'))
    try:
        if action == 'receipt':
            return receipt(payload)
        with session() as page:
            if action == 'status':
                check_login(page)
                return dict(available=True, message='已连接')
            if action == 'search':
                return search(page, payload['query'])
            if action == 'cover':
                return cover(page, payload['bookId'])
            if action == 'volumes':
                return detail(page, payload['bookId'])
            if action == 'validate':
                selection(page, payload)
                return dict(available=True, message='已核实卷次和库存')
            return download(page, payload)
    except Exception:
        if action in ('status', 'validate'):
            return dict(available=False, message='请检查漫画来源、登录状态和库存')
        if action == 'download':
            raise RuntimeError('下载未确认，请核实后再操作') from None
        raise ValueError('漫画来源暂不可用，请检查登录状态或稍后重试') from None
