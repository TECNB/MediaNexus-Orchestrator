import base64
import http.client
import ipaddress
import json
import os
import re
import socket
import ssl
import sys
import tempfile
import time
import zipfile
from contextlib import contextmanager, suppress
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from ..browser import BrowserUnavailable, checks, novnc_hint, open_tab
from .catalog import apply_stock, book_id, parse_volumes, remaining_bytes, require, text
from .inventory import identifiers, inventory as read_inventory

try:
    from playwright.sync_api import Error as PlaywrightError
    from playwright.sync_api import TimeoutError as PlaywrightTimeout
except ModuleNotFoundError as missing:
    if missing.name != 'playwright':
        raise
    PlaywrightError = PlaywrightTimeout = ()


ORIGIN = 'https://kxo.moe'
COVER_URL = re.compile(
    r'https://kmimg\.moex\.ink/cover/sigl/[0-9a-fA-F]{3}/[0-9a-fA-F]{3}/[a-zA-Z0-9]{32}\.(?:jpg|jpeg|png|webp)!cover_l(?:\?sign=[A-Za-z0-9_-]{1,128})?'
)


def _route_kxo(route):
    request = route.request
    parts = urlsplit(request.url)
    if (parts.scheme == 'https' and parts.netloc == 'kxo.moe'
            and parts.path != '/getdownurl.php' and request.resource_type not in ('image', 'media')):
        route.continue_()
    else:
        route.abort()


@contextmanager
def session():
    with open_tab('KXO', timeout_ms=10000, route_filter=_route_kxo) as page:
        yield page


def visit(page, path):
    response = page.goto(ORIGIN + path, wait_until='domcontentloaded')
    require(response and response.ok and page.url.startswith(ORIGIN + '/'))
    require(not re.search('驗證碼|验证码|人機驗證|Just a moment', page.title(), re.I))


PAGE_STATE = r'''() => {
    let login = false;
    const controls = document.querySelectorAll('a,button,[role="link"],[role="button"],input[type="submit"],input[type="button"]');
    for (const control of controls) {
        if (!control.getClientRects().length || getComputedStyle(control).visibility === 'hidden') continue;
        const labels = [control.innerText, control.getAttribute('aria-label'), control.getAttribute('value'), control.title];
        if (!labels.some(label => /^(登入|登錄|登录)$/.test((label || '').replace(/\s/g, '')))) continue;
        if (control.form && control.type === 'submit' && ['BUTTON', 'INPUT'].includes(control.tagName)) return 'form';
        const navigation = control.tagName === 'A' && control.closest('nav,[role="navigation"]')
            && !control.closest('form,[role="form"],[role="dialog"],[role="button"]')
            && !control.hasAttribute('onclick') && !control.hasAttribute('aria-haspopup')
            && control.origin === location.origin && /^\/(login|signin|sign-in)$/i.test(control.pathname);
        if (!navigation) login = true;
    }
'''

CONTROL_STATE = PAGE_STATE + "return login ? 'login' : true; }"
PAGE_STATE += "if (document.readyState !== 'complete' || !document.body) return login ? 'login' : false;"
HOME_STATE = PAGE_STATE + "return login ? 'login' : true; }"
ACCOUNT_STATE = PAGE_STATE + r'''
    const evidence = (() => {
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
    if (body.includes('用VIP額度')) {
        const used = /本月已[|,;。·、.()\[\]/-]*用VIP額度:([0-9]{1,8}\.[0-9])M(?=VIP每月額度:|[^a-zA-Z0-9]|$)/.exec(body);
        if (body.indexOf('用VIP額度') !== body.lastIndexOf('用VIP額度')
            || (used && tenths(used[1]) + left !== total)) return 'ambiguous';
    }
    return true;
    })();
    if (login) return evidence === true ? 'conflict' : 'login';
    return evidence;
}'''


def page_ready(page, path, script):
    if page.url != ORIGIN + path:
        raise checks.Failure('LOGIN_UNKNOWN')
    state = page.evaluate(script)
    if state in ('login', 'conflict', 'form'):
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


def probe_page(page, path, budget, script):
    checks.authenticated(page, ORIGIN, path, budget, lambda current: page_ready(current, path, script))


def check_login(page):
    probe_page(page, '/my.php', 10000, ACCOUNT_STATE)


def is_candidate_id(value):
    return (isinstance(value, str) and re.fullmatch('[A-Za-z0-9]{2,128}', value) is not None
            and not value.isdigit() and not value.isalpha())


def is_result_url(url, query):
    target = urlsplit(url)
    return (url.startswith(ORIGIN + '/') and target.path == '/list.php'
            and parse_qs(target.query, keep_blank_values=True).get('s') == [query])


@contextmanager
def query_wait(page, deadline, code, known_url):
    timeout = int((deadline - time.monotonic()) * 1000)
    if timeout > 0:
        try:
            yield timeout
            return
        except PlaywrightTimeout:
            pass
    guard_results(page)
    if not known_url(page.url) or page.evaluate(HOME_STATE) is not True:
        raise checks.Failure('LOGIN_UNKNOWN')
    raise checks.Failure(code) from None


def search(page, query):
    require(isinstance(query, str) and 0 < len(query.strip()) <= 80)
    query = query.strip()
    deadline = time.monotonic() + 10
    check_login(page)
    probe_page(page, '/', remaining_ms(deadline), HOME_STATE)
    with query_wait(page, deadline, 'SEARCH_PARSE', lambda url: url == ORIGIN + '/') as timeout:
        field = page.locator('form[name="search2"] input[name="s"]:visible')
        if (field.count() != 1 or field.evaluate(
                "input => input.type === 'text' && input.form === input.closest('form')", timeout=timeout) is not True):
            guard_results(page)
            raise checks.Failure('SEARCH_PARSE')
    with query_wait(page, deadline, 'SEARCH_PARSE', lambda url: url == ORIGIN + '/') as timeout:
        field.fill(query, timeout=timeout)
    checks.guard(page, ORIGIN)
    if not page_ready(page, '/', HOME_STATE):
        raise checks.Failure('LOGIN_UNKNOWN')
    with query_wait(page, deadline, 'NAVIGATION', lambda url: url == ORIGIN + '/' or is_result_url(url, query)) as timeout:
        with page.expect_navigation(wait_until='domcontentloaded', timeout=timeout) as navigation:
            field.press('Enter', timeout=timeout)
        response = navigation.value
    checks.response_ok(page, response, ORIGIN)
    guard_results(page)
    result_url = page.url
    if response.url != result_url or urlsplit(result_url).path != '/list.php':
        raise checks.Failure('LOGIN_UNKNOWN')
    if response.request.method != 'GET' or not is_result_url(result_url, query):
        raise checks.Failure('SEARCH_PARSE')
    with query_wait(page, deadline, 'SEARCH_PARSE', lambda url: url == result_url) as timeout:
        snapshot = r'''() => {
            const titles = Array.from(document.querySelectorAll('div > a[href*="/c/"][href$=".htm"] > b'))
                .filter(title => title.getClientRects().length && getComputedStyle(title).visibility === 'visible');
            const empty = /沒有找到|没有找到|查無結果/.test(document.body.innerText);
            if (!titles.length && !empty) return false;
            const links = titles.map(title => title.parentElement);
            const byWork = new Map(links.map(link => [link.href, new Set()]));
            for (const box of document.querySelectorAll('a[href*="/c/"] div, a[href*="/c/"] img')) {
                const covers = byWork.get(box.closest('a[href]')?.href);
                if (!covers) continue;
                [box.style.backgroundImage, getComputedStyle(box).backgroundImage,
                    box.src, box.dataset?.original, box.dataset?.src, box.dataset?.background, box.dataset?.bg]
                    .filter(value => value && value.length <= 260)
                    .map(value => /^url\(["']?([^"'()]+)["']?\)$/.exec(value)?.[1] ?? value)
                    .map(value => value.startsWith('//') ? 'https:' + value : value)
                    .filter(value => value.split('?', 1)[0].endsWith('!cover_l') && value.length <= 240)
                    .forEach(value => covers.add(value));
            }
            return {empty, anchors: links.map(link => {
                const anchor = {href: link.href, title: link.innerText.trim()};
                const covers = byWork.get(link.href);
                if (covers.size) anchor.covers = Array.from(covers);
                return anchor;
            })};
        }'''
        results = page.wait_for_function(snapshot, timeout=timeout).json_value()
    known = {(row['href'], row['title']) for row in results['anchors']}
    pending = known.difference((row['href'], row['title']) for row in results['anchors'] if cover_urls(row.get('covers')))
    for delay in (150, 300, 500):
        if not pending or time.monotonic() + delay / 1000 >= deadline:
            break
        page.wait_for_timeout(delay)
        guard_results(page)
        if page.url != result_url:
            raise checks.Failure('LOGIN_UNKNOWN')
        try:
            current = page.evaluate(snapshot)
        except PlaywrightError:
            break
        if not current:
            continue
        found = [row for row in current['anchors']
                 if (row['href'], row['title']) in known and cover_urls(row.get('covers'))]
        results['anchors'].extend(found)
        pending.difference_update((row['href'], row['title']) for row in found)
    guard_results(page)
    anchors = results['anchors']
    if page.url != result_url:
        raise checks.Failure('LOGIN_UNKNOWN')
    if results['empty'] != (not anchors):
        raise checks.Failure('SEARCH_PARSE')
    books = {}
    covers = {}
    ambiguous = set()
    for anchor in anchors:
        match = re.fullmatch(r'https://kxo\.moe/c/([A-Za-z0-9]{1,128})\.htm', anchor['href'])
        if not match or not anchor.get('title'):
            continue
        key = match[1]
        if re.fullmatch('[1-9][0-9]{0,11}', key):
            reference = {'bookId': key}
        elif is_candidate_id(key):
            reference = {'candidateId': key}
        else:
            continue
        try:
            title = text(anchor['title'])
        except ValueError:
            continue
        if books.setdefault(key, dict(reference, title=title))['title'] != title:
            ambiguous.add(key)
        covers.setdefault(key, set()).update(cover_urls(anchor.get('covers')))
    for key in ambiguous:
        del books[key]
    for key, book in books.items():
        if len(covers[key]) == 1:
            book['coverUrl'], = covers[key]
    if anchors and not books:
        raise checks.Failure('SEARCH_PARSE')
    return {'books': list(books.values())}


def cover_urls(values):
    if not isinstance(values, list):
        return set()
    return {value for value in values if isinstance(value, str) and COVER_URL.fullmatch(value)}


def page_quota(page):
    guard_results(page)
    if page.url != ORIGIN + '/my.php':
        return None
    visible = page.locator('body').inner_text()
    guard_results(page)
    return remaining_bytes(visible, require_usage=True) if page.url == ORIGIN + '/my.php' else None


def candidate_detail(page, candidate):
    require(is_candidate_id(candidate))
    remaining = page_quota(page)
    target = f'{ORIGIN}/c/{candidate}.htm'
    with query_wait(page, time.monotonic() + 10, 'NAVIGATION', lambda url: url in (ORIGIN + '/my.php', target)) as timeout:
        response = page.goto(target, wait_until='domcontentloaded', timeout=timeout)
    checks.response_ok(page, response, ORIGIN)
    guard_results(page)
    if page.url != target or response.url != target or response.request.redirected_from is not None:
        raise checks.Failure('LOGIN_UNKNOWN')
    evidence = page.evaluate(r'''() => ({
        ids: Array.from(document.querySelectorAll('input[name="bookid"]'), input => input.value),
        references: Array.from(document.links, link => new URL(link.href))
            .filter(link => link.origin === location.origin)
            .map(link => /^\/(?:m|n)\/c\/([0-9]+)\.htm$/.exec(link.pathname)?.[1]).filter(Boolean)
    })''')
    guard_results(page)
    if page.url != target:
        raise checks.Failure('LOGIN_UNKNOWN')
    ids = evidence['ids']
    if (not ids or not isinstance(ids[0], str) or not re.fullmatch('[1-9][0-9]{0,11}', ids[0])
            or any(value != ids[0] for value in ids + evidence['references'])):
        raise checks.Failure('SEARCH_PARSE')
    book = ids[0]
    return dict(bookId=book, catalog=parse_open_detail(page, book, remaining=remaining))


def detail(page, book, *, for_charge=False):
    path = f'/c/{book_id(book)}.htm'
    remaining = page_quota(page) if page.url == ORIGIN + '/my.php' else None
    visit(page, path)
    return parse_open_detail(page, book, remaining=remaining, for_charge=for_charge)


def detail_snapshot(page):
    epub = page.get_by_role('tab', name='EPUB', exact=True)
    if epub.count() == 1 and epub.is_visible():
        epub.click()
    boxes = page.locator('input[name="checkbox_vol"]:visible')
    boxes.first.wait_for(state='visible')
    return boxes.evaluate_all(r'''boxes => ({
        books: Array.from(document.querySelectorAll('input[name="bookid"]'), input => input.value),
        references: Array.from(document.links, link => new URL(link.href))
            .filter(link => link.origin === location.origin)
            .map(link => /^\/(?:m|n)\/c\/([0-9]+)\.htm$/.exec(link.pathname)?.[1]).filter(Boolean),
        rows: boxes.map(box => {
            const selector = 'input[name="checkbox_vol"]';
            const download = 'a[href*="getdownurl.php"]';
            const cell = box.closest('td');
            const title = cell?.previousElementSibling;
            if (title?.matches('td')) {
                if (cell.querySelectorAll(selector).length !== 1 || title.querySelectorAll(selector).length) return null;
                const description = title.innerText.trim().replace(/\s+/g, ' ');
                const label = description.replace(/(?:^|\s+)\d{1,4}(?:\.\d{1,3})?\s*M(?:B)?(?:\s*[（(]\s*\d+\s*[頁页]\s*[）)])?(?:\s*[\[【（(][^\]】）)]{1,24}[\]】）)])*\s*$/i, '');
                const links = [title, cell].flatMap(part => Array.from(part.querySelectorAll(download), link => link.href));
                return {volume:box.value, label, description, links, disabled:box.matches(':disabled')};
            }
            if (cell && cell.closest('tr')?.querySelectorAll(selector).length !== 1) return null;
            for (let row = box.parentElement; row && row !== document.body; row = row.parentElement) {
                if (row.querySelectorAll(selector).length !== 1) break;
                const cells = Array.from(row.querySelectorAll('td,span,strong,label,div'), cell => cell.innerText.trim());
                const labels = [...new Set(cells.filter(value => /^(第?\s*\d+\s*卷|卷\s*\d+)$|番外|特別篇|特别篇|外傳|外传|[話话]/.test(value)))];
                if (!labels.length || (!row.matches('tr,li') && !/\d\s*M/i.test(row.innerText))) continue;
                const links = Array.from(row.querySelectorAll(download), link => link.href);
                return {volume:box.value, label:labels.length === 1 ? labels[0] : '', description:row.innerText,
                        links, disabled:box.matches(':disabled')};
            }
            return null;
        })
    })''')


def reject_detail(page, detail_url, code):
    guard_results(page)
    require(page.url == detail_url)
    try:
        check_login(page)
    except checks.Failure as failure:
        if failure.code == 'NAVIGATION':
            raise checks.Failure('LOGIN_UNKNOWN') from None
        raise
    raise checks.Failure(code) from None


def detail_covers(page):
    try:
        values = page.evaluate('''() => Array.from(document.querySelectorAll('meta[property="og:image"], img.img_book'),
            element => element.getAttribute(element.tagName === 'META' ? 'content' : 'src'))
            .map(value => value?.startsWith('//') ? 'https:' + value : value)
            .filter(value => value && value.split('?', 1)[0].endsWith('!cover_l') && value.length <= 240)''')
    except PlaywrightError:
        return set()
    return cover_urls(values)


def parse_open_detail(page, book, *, remaining=None, for_charge=False):
    book_id(book)
    guard_results(page)
    detail_url = page.url
    require(detail_url.startswith(ORIGIN + '/') and re.fullmatch(r'/c/[A-Za-z0-9]+\.htm', urlsplit(detail_url).path))
    try:
        from playwright.sync_api import TimeoutError as BrowserTimeout
    except ModuleNotFoundError:
        BrowserTimeout = TimeoutError
    try:
        snapshot = detail_snapshot(page)
    except (BrowserTimeout, TimeoutError):
        if for_charge:
            raise
        reject_detail(page, detail_url, 'NAVIGATION')
    guard_results(page)
    require(page.url == detail_url)
    try:
        require(isinstance(snapshot, dict) and isinstance(snapshot.get('books'), list) and snapshot['books']
                and all(value == book for value in snapshot['books']) and isinstance(snapshot.get('references'), list)
                and all(value == book for value in snapshot['references']))
        entries = parse_volumes(book, snapshot.get('rows'))
    except checks.Failure:
        raise
    except ValueError:
        if for_charge:
            raise
        reject_detail(page, detail_url, 'SEARCH_PARSE')
    stock = read_inventory(book)
    volumes = apply_stock(entries, stock)
    covers = set() if for_charge else detail_covers(page)
    guard_results(page)
    require(page.url == detail_url)
    if remaining is None:
        check_login(page)
        remaining = page_quota(page)
    catalog = dict(volumes=volumes, remainingBytes=remaining,
                   automaticEligible=stock is not None and not stock.manual_only)
    if len(covers) == 1:
        catalog['coverUrl'], = covers
    return catalog


class AssetConnection(http.client.HTTPSConnection):
    def connect(self):
        address = socket.gethostbyname(self.host)
        require(ipaddress.ip_address(address).is_global)
        raw = socket.create_connection((address, 443), timeout=10)
        try:
            self.sock = ssl.create_default_context().wrap_socket(raw, server_hostname=self.host)
            self.sock.settimeout(30)
        except BaseException:
            raw.close()
            raise


def transfer(url, target, limit):
    require(isinstance(url, str) and not re.search(r'[\x00-\x20"\\\x7f]', url))
    parts = urlsplit(url)
    require(parts.scheme == 'https' and parts.hostname and parts.port in (None, 443)
            and parts.username is None and re.fullmatch('[a-z0-9.-]+', parts.hostname))
    require(not parts.fragment and parts.path.startswith('/') and not parts.path.startswith('//'))
    connection = AssetConnection(parts.hostname)
    try:
        connection.request('GET', parts.path + ('?' + parts.query if parts.query else ''))
        with connection.getresponse() as response:
            require(response.status == 200 and (response.length is None or 0 < response.length <= limit))
            length = response.length
            while chunk := response.read(1024**2):
                require(target.tell() + len(chunk) <= limit)
                target.write(chunk)
            require(length is None or target.tell() == length)
    finally:
        connection.close()
    require(0 < target.tell() <= limit)
    target.seek(0)


def cover(url):
    require(isinstance(url, str) and COVER_URL.fullmatch(url))
    parts = urlsplit(url)
    address = socket.gethostbyname(parts.hostname)
    resolved = ipaddress.ip_address(address)
    require(resolved.is_global and not resolved.is_multicast)
    limit = 1024**2
    target = parts.path + ('?' + parts.query if parts.query else '')
    connection = http.client.HTTPSConnection(parts.hostname, timeout=4)
    try:
        with socket.create_connection((address, 443), timeout=4) as raw:
            connection.sock = ssl.create_default_context().wrap_socket(raw, server_hostname=parts.hostname)
            connection.request('GET', target, headers={'Accept': 'image/jpeg, image/png, image/webp'})
            with connection.getresponse() as response:
                content_type = response.headers.get_content_type()
                require(response.status == 200 and content_type in ('image/jpeg', 'image/png', 'image/webp')
                        and response.headers.get('Content-Encoding', 'identity') == 'identity')
                length = response.length
                require(length is None or 0 < length <= limit)
                image = response.read(limit + 1)
                require(0 < len(image) <= limit and (length is None or length == len(image)))
    finally:
        connection.close()
    if content_type == 'image/jpeg':
        require(image.startswith(b'\xff\xd8\xff') and image.endswith(b'\xff\xd9'))
    elif content_type == 'image/png':
        require(image.startswith(b'\x89PNG\r\n\x1a\n') and image.endswith(b'IEND\xaeB`\x82'))
    else:
        require(len(image) >= 12 and image.startswith(b'RIFF') and image[8:12] == b'WEBP')
    return {'base64': base64.b64encode(image).decode('ascii')}


def identity(payload):
    source, book, volume = payload['itemId'].split(':')
    require(source == payload['source'] == 'KXO')
    return book_id(book), book_id(volume)


def selection(page, payload, *, for_charge=False):
    book, volume = identity(payload)
    catalog = detail(page, book, for_charge=for_charge)
    selected, = [row for row in catalog['volumes'] if row['itemId'] == payload['itemId']]
    expected = 'OTHER' if payload.get('replaceExisting') is True else 'MISSING'
    require(selected['stock'] == expected)
    if for_charge:
        size = selected.get('sizeBytes')
        balance = catalog.get('remainingBytes')
        require(type(size) is int and type(balance) is int and 0 < size <= balance)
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


def authorize(page, payload, check_gate):
    stage = 'LOGIN'
    try:
        check_login(page)
        stage = 'SELECTION'
        book, volume = selection(page, payload, for_charge=True)
        guard_results(page)
        stage = 'GRANT'
        check_gate()
        stage = 'RESPONSE_UNKNOWN'
        response = page.request.get(f'{ORIGIN}/getdownurl.php?b={book}&v={volume}&mobi=2&vip=0&json=1',
                                    max_redirects=0, max_retries=0, timeout=35000)
        try:
            status = response.status
            stage = 'HTTP_REJECTED'
            require(status == 200)
            stage = 'RESPONSE_UNKNOWN'
            body = response.body()
            stage = 'RESPONSE_INVALID'
            require(len(body) <= 32768)
            url = json.loads(body)['url']
            require(isinstance(url, str) and 0 < len(url) <= 32768)
        except Exception:
            with suppress(Exception):
                response.dispose()
            raise
        stage = 'CLEANUP'
        response.dispose()
        print('KXO_AUTHORIZE RESPONSE_VALID', file=sys.stderr, flush=True)
        return url
    except Exception:
        print('KXO_AUTHORIZE_FAILED', stage, file=sys.stderr, flush=True)
        raise


def sync_directory(directory):
    descriptor = os.open(directory, os.O_DIRECTORY | os.O_RDONLY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def download(payload, authorize_volume):
    artifact = staged(payload)
    directory = artifact.parent
    directory.mkdir(mode=0o700, exist_ok=True)
    marker = artifact.with_suffix('.sent')
    if artifact.is_file():
        return receipt(payload)
    require(not artifact.exists() and not artifact.is_symlink())
    if marker.exists():
        raise RuntimeError('下载结果待核实，请勿重复申请')
    with tempfile.NamedTemporaryFile(dir=directory) as target:
        marker.touch(exist_ok=False)
        sync_directory(directory)
        sync_directory(directory.parent)
        return fetch_volume(payload, authorize_volume, target)


def fetch_volume(payload, authorize_volume, target):
    artifact = staged(payload)
    if artifact.exists():
        return receipt(payload)
    require(not artifact.is_symlink())
    book, volume = identity(payload)
    transfer(authorize_volume(payload['itemId']), target, 300 * 1024**2)
    with zipfile.ZipFile(target) as archive:
        require(archive.getinfo('mimetype').file_size == 20 and archive.read('mimetype') == b'application/epub+zip')
        require(identifiers(archive) == ((book, volume), 'OWNED'))
    os.fsync(target.fileno())
    os.link(target.name, artifact)
    sync_directory(artifact.parent)
    return dict(artifactId=artifact.name, sizeBytes=artifact.stat().st_size)


def authorize_volume_for(payload):
    def _authorize(item_id):
        require(item_id == payload['itemId'])
        with session() as page:
            return authorize(page, payload, lambda: None)
    return _authorize


def handle(action, payload):
    require(action in ('status', 'search', 'cover', 'volumes', 'validate', 'download', 'receipt'))
    try:
        if action == 'cover':
            require(set(payload) == {'coverUrl'})
            return cover(payload['coverUrl'])
        if action == 'receipt':
            return receipt(payload)
        if action == 'download':
            return download(payload, authorize_volume_for(payload))
        with session() as page:
            if action == 'status':
                check_login(page)
                return dict(available=True, message='已连接')
            if action == 'search':
                return search(page, payload['query'])
            if action == 'volumes':
                if 'candidateId' in payload:
                    require(set(payload) == {'candidateId'} and is_candidate_id(payload['candidateId']))
                    check_login(page)
                    return candidate_detail(page, payload['candidateId'])
                return detail(page, payload['bookId'])
            if action == 'validate':
                selection(page, payload, for_charge=True)
                return dict(available=True, message='已核实卷次和库存')
    except BrowserUnavailable as error:
        if action in ('status', 'validate'):
            return dict(available=False, message=str(error), reason=error.reason)
        raise ValueError(str(error)) from None
    except checks.Failure as error:
        message = f'{error}（{novnc_hint("KXO")}）' if error.code in ('LOGIN_REQUIRED', 'LOGIN_TIMEOUT', 'CHALLENGE') else str(error)
        if action in ('status', 'validate'):
            return dict(available=False, message=message, reason=error.code)
        raise ValueError(message) from None
    except Exception:
        if action in ('status', 'validate'):
            return dict(available=False, message=f'请检查漫画来源、登录状态和库存。{novnc_hint("KXO")}')
        raise ValueError(f'漫画来源暂不可用，请检查登录状态或稍后重试。{novnc_hint("KXO")}') from None
