import base64
import http.client
import ipaddress
import os
import re
import socket
import ssl
import time
from contextlib import contextmanager, suppress
from pathlib import Path
from urllib.parse import quote, urljoin, urlsplit

from ..browser import BrowserUnavailable, checks, novnc_hint, open_tab


ZLIB = 'ZLIBRARY'
LIGHT = 'LIGHT_NOVEL'
ORIGINS = {ZLIB: 'https://zh.z-library.sk', LIGHT: 'https://lnovel.animes.garden'}
ZLIB_ASSET_SUFFIXES = ('.cdn-zlib.sk', '.z-library.sk', '.zlibcdn.com')
ALLOWED_IMAGE_TYPES = ('image/jpeg', 'image/png', 'image/webp')
MAX_EPUB_BYTES = 150 * 1024 * 1024
MAX_DOWNLOAD_REDIRECTS = 5
ZIP_MAGIC = b'PK\x03\x04'
HTML_CONTENT_TYPES = ('text/html', 'application/xhtml+xml')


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


def _resolve_public_ip(hostname):
    if not hostname:
        return None
    host = hostname.rstrip('.').lower()
    if host == 'localhost' or host.endswith(('.local', '.internal', '.localhost')):
        return None
    try:
        ip = ipaddress.ip_address(host)
        return str(ip) if (ip.is_global and not ip.is_multicast) else None
    except ValueError:
        pass
    if '.' not in host:
        return None
    try:
        infos = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
    except OSError:
        return None
    if not infos:
        return None
    resolved = None
    for *_, sockaddr in infos:
        try:
            ip = ipaddress.ip_address(sockaddr[0])
        except ValueError:
            return None
        if not (ip.is_global and not ip.is_multicast):
            return None
        if resolved is None:
            resolved = str(ip)
    return resolved


def _is_public_host(hostname, cache=None):
    if not hostname:
        return False
    host = hostname.rstrip('.').lower()
    if cache is not None and host in cache:
        return cache[host]
    result = _resolve_public_ip(host) is not None
    if cache is not None:
        cache[host] = result
    return result


def _is_zlib_asset_host(hostname):
    host = (hostname or '').rstrip('.').lower()
    return host == 'cdn-zlib.sk' or host.endswith(ZLIB_ASSET_SUFFIXES)


def _route_filter(source):
    host = urlsplit(ORIGINS[source]).netloc
    assets = {entry.strip().lower() for entry in os.environ.get('BOOKS_NOVELS_ASSET_HOSTS', '').split(',') if entry.strip()}
    public_cache = {}

    def restrict(route):
        request = route.request
        url = urlsplit(request.url)
        if url.scheme != 'https' or url.port not in (None, 443):
            route.abort()
            return
        if url.netloc == host:
            route.continue_()
            return
        hostname = (url.hostname or '').lower()
        if (request.resource_type in ('image', 'font', 'stylesheet', 'script')
                and (url.netloc.lower() in assets or (source == ZLIB and _is_zlib_asset_host(hostname)))
                and _is_public_host(hostname, public_cache)):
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


def _valid_image_bytes(content_type, pixels):
    if content_type == 'image/jpeg':
        return pixels.startswith(b'\xff\xd8') and pixels.endswith(b'\xff\xd9')
    if content_type == 'image/png':
        return pixels.startswith(b'\x89PNG\r\n\x1a\n') and pixels.endswith(b'IEND\xaeB`\x82')
    if content_type == 'image/webp':
        return len(pixels) >= 12 and pixels.startswith(b'RIFF') and pixels[8:12] == b'WEBP'
    return False


def image(locator, responses):
    if not locator.count():
        return None
    try:
        element = locator.first
        value = element.evaluate('''async img => {
            let src = img.currentSrc || ''
            if (!src) {
                const lazy = img.getAttribute('data-src') || ''
                if (lazy.startsWith('https://') && !lazy.includes('cover-not-exists')) {
                    img.src = lazy
                    src = lazy
                }
            }
            if (!src.startsWith('https://') || src.includes('cover-not-exists')) return null
            await img.decode()
            if (img.naturalWidth < 60 || img.naturalHeight < 80) return null
            const canvas = document.createElement('canvas')
            const scale = Math.min(1, 360/img.naturalWidth, 540/img.naturalHeight)
            canvas.width = img.naturalWidth * scale
            canvas.height = img.naturalHeight * scale
            canvas.getContext('2d').drawImage(img, 0, 0, canvas.width, canvas.height)
            try { return canvas.toDataURL('image/jpeg', .88) } catch { return img.currentSrc || src }
        }''', timeout=3000)
        if value in responses:
            response = responses[value]
            content_type = response.headers.get('content-type', '').split(';')[0].strip().lower()
            if content_type not in ALLOWED_IMAGE_TYPES:
                return None
            pixels = response.body()
            if 0 < len(pixels) <= 300000 and _valid_image_bytes(content_type, pixels):
                return f'data:{content_type};base64,' + base64.b64encode(pixels).decode('ascii')
        if value and re.fullmatch(r'data:image/(?:jpeg|png|webp);base64,[A-Za-z0-9+/=]{1,400000}', value):
            return value
    except Exception:
        return None
    return None


def text(value):
    result = ' '.join(str(value or '').split())[:160]
    if re.search(r'[/\\@]|https?:|cookie|token|signature|password|[a-z0-9]{28,}', result, re.I):
        return ''
    return result


def _book_identity(path):
    legacy = re.fullmatch(r'/book/(\d+)/([a-zA-Z0-9]+)(?:/[^?#/]*)?/?', path or '')
    if legacy:
        return '/book/' + '/'.join(legacy.groups())
    modern = re.fullmatch(r'/book/([a-zA-Z0-9_-]{4,64})(?:/[^?#/]*)?/?', path or '')
    if modern:
        return '/book/' + modern.group(1)
    return None


def _dl_path_valid(ref, path):
    if re.fullmatch(r'/dl/[a-zA-Z0-9_-]{4,64}', path or ''):
        return True
    parts = (ref or '').split('/')
    return len(parts) >= 3 and bool(re.fullmatch('/dl/' + re.escape(parts[2]) + '/[a-zA-Z0-9_-]+', path or ''))


def _validate_https_url(url):
    if not isinstance(url, str) or re.search(r'[\x00-\x1f"\\\x7f]', url):
        raise Unavailable('下载目标地址无效或不安全，已拒绝下载。')
    parts = urlsplit(url)
    if (parts.scheme != 'https' or not parts.hostname or parts.port not in (None, 443)
            or parts.username is not None or parts.password is not None
            or not parts.path.startswith('/') or parts.path.startswith('//')):
        raise Unavailable('下载目标地址无效或不安全，已拒绝下载。')
    return parts


def _encode_http_target(parts):
    path = quote(parts.path, safe="/:@!$&'()*+,;=-._~%")
    query = quote(parts.query, safe="=&+/:@!$'()*,;-._~%?")
    return path + ('?' + query if query else '')


class _PublicHTTPSConnection(http.client.HTTPSConnection):
    def __init__(self, host, resolved_ip, timeout=60):
        super().__init__(host, port=443, timeout=timeout)
        self._resolved_ip = resolved_ip

    def connect(self):
        raw = socket.create_connection((self._resolved_ip, 443), timeout=15)
        try:
            self.sock = ssl.create_default_context().wrap_socket(raw, server_hostname=self.host)
            self.sock.settimeout(self.timeout)
        except BaseException:
            raw.close()
            raise


def _check_epub_headers(status, headers):
    if status != 200:
        raise Unavailable(f'来源下载失败（HTTP {status}），请稍后重试。')
    content_type = (headers.get('content-type') or '').split(';')[0].strip().lower()
    if content_type in HTML_CONTENT_TYPES:
        raise Unavailable('来源返回了网页而非 EPUB 文件，请检查登录状态或每日下载额度。')
    raw_length = headers.get('content-length')
    if raw_length is None:
        return None
    try:
        length = int(raw_length)
    except ValueError:
        raise Unavailable('来源返回了无效的文件长度。') from None
    if length <= 0:
        raise Unavailable('来源返回了空的 EPUB 文件。')
    if length > MAX_EPUB_BYTES:
        raise Unavailable('EPUB 文件超过 150 MiB 上限，已拒绝下载。')
    return length


def _write_bytes_to_destination(data, destination):
    if not data:
        raise Unavailable('来源返回了空的 EPUB 文件。')
    if len(data) > MAX_EPUB_BYTES:
        raise Unavailable('EPUB 文件超过 150 MiB 上限，已拒绝下载。')
    if not data.startswith(ZIP_MAGIC):
        raise Unavailable('下载内容不是有效的 EPUB 文件。')
    try:
        with open(destination, 'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
    except Exception:
        with suppress(OSError):
            Path(destination).unlink(missing_ok=True)
        raise


def _stream_epub_https(url, destination, *, user_agent='', max_redirects=MAX_DOWNLOAD_REDIRECTS):
    current_url = url
    for hop in range(max_redirects + 1):
        parts = _validate_https_url(current_url)
        resolved_ip = _resolve_public_ip(parts.hostname)
        if not resolved_ip:
            raise Unavailable('下载目标地址未通过公网安全校验，已拒绝下载。')
        headers = {'Accept': 'application/epub+zip, application/octet-stream;q=0.9, */*;q=0.8'}
        if user_agent:
            headers['User-Agent'] = user_agent
        target = _encode_http_target(parts)
        connection = _PublicHTTPSConnection(parts.hostname, resolved_ip, timeout=60)
        try:
            connection.request('GET', target, headers=headers)
            with connection.getresponse() as response:
                if response.status in (301, 302, 303, 307, 308):
                    location = (response.getheader('Location') or '').strip()
                    if not location:
                        raise Unavailable('下载跳转缺少目标地址。')
                    if hop >= max_redirects:
                        raise Unavailable('下载跳转次数过多，已中止下载。')
                    current_url = urljoin(current_url, location)
                    continue
                resp_headers = {key.lower(): value for key, value in response.getheaders()}
                expected_length = _check_epub_headers(response.status, resp_headers)
                written = 0
                magic = bytearray()
                try:
                    with open(destination, 'wb') as stream:
                        while True:
                            chunk = response.read(65536)
                            if not chunk:
                                break
                            if len(magic) < len(ZIP_MAGIC):
                                magic.extend(chunk[:len(ZIP_MAGIC) - len(magic)])
                                if len(magic) == len(ZIP_MAGIC) and bytes(magic) != ZIP_MAGIC:
                                    raise Unavailable('下载内容不是有效的 EPUB 文件。')
                            written += len(chunk)
                            if written > MAX_EPUB_BYTES:
                                raise Unavailable('EPUB 文件超过 150 MiB 上限，已拒绝下载。')
                            stream.write(chunk)
                        if written == 0:
                            raise Unavailable('来源返回了空的 EPUB 文件。')
                        if bytes(magic) != ZIP_MAGIC:
                            raise Unavailable('下载内容不是有效的 EPUB 文件。')
                        if expected_length is not None and written != expected_length:
                            raise Unavailable('下载文件未完整接收，请稍后重试。')
                        stream.flush()
                        os.fsync(stream.fileno())
                except Exception:
                    with suppress(OSError):
                        Path(destination).unlink(missing_ok=True)
                    raise
                return
        finally:
            connection.close()
    raise Unavailable('下载跳转次数过多，已中止下载。')


def _browser_user_agent(page):
    with suppress(Exception):
        value = page.evaluate('() => navigator.userAgent')
        if isinstance(value, str) and value and not re.search(r'[\r\n\x00]', value):
            return value
    return ''


def _fetch_zlib_hop(page, url):
    cdp = page.context.new_cdp_session(page)
    captured = {}

    def on_paused(event):
        request_id = event['requestId']
        try:
            status = event.get('responseStatusCode')
            headers = {
                item['name'].lower(): item['value']
                for item in (event.get('responseHeaders') or [])
                if isinstance(item, dict) and 'name' in item
            }
            body = None
            if status == 200:
                content_type = (headers.get('content-type') or '').split(';')[0].strip().lower()
                raw_length = headers.get('content-length')
                within_limit = True
                if raw_length is not None:
                    try:
                        length = int(raw_length)
                        within_limit = 0 < length <= MAX_EPUB_BYTES
                    except ValueError:
                        within_limit = False
                if content_type not in HTML_CONTENT_TYPES and within_limit:
                    payload = cdp.send('Fetch.getResponseBody', {'requestId': request_id})
                    raw = payload.get('body', '')
                    body = base64.b64decode(raw) if payload.get('base64Encoded') else raw.encode('utf-8')
            captured['result'] = (status, headers, body)
        except Exception as error:
            captured['error'] = error
        finally:
            with suppress(Exception):
                cdp.send('Fetch.failRequest', {'requestId': request_id, 'errorReason': 'Aborted'})

    url_pattern = re.sub(r'([\\*?])', r'\\\1', url)
    cdp.on('Fetch.requestPaused', on_paused)
    try:
        cdp.send('Fetch.enable', {'patterns': [{'urlPattern': url_pattern, 'requestStage': 'Response'}]})
        page.evaluate(
            """async (target) => {
                try {
                    await fetch(target, {method: 'GET', credentials: 'include', redirect: 'manual'});
                } catch {}
            }""",
            url,
        )
    finally:
        with suppress(Exception):
            cdp.send('Fetch.disable')
        with suppress(Exception):
            cdp.detach()

    if 'error' in captured:
        raise captured['error']
    if 'result' not in captured or captured['result'][0] is None:
        raise Unavailable('未能从书库获取下载响应，请稍后重试。')
    return captured['result']


def _download_epub(page, dl_url, referer, user_agent, destination):
    zlib_host = urlsplit(ORIGINS[ZLIB]).netloc
    current_url = dl_url
    for hop in range(MAX_DOWNLOAD_REDIRECTS + 1):
        status, headers, body = _fetch_zlib_hop(page, current_url)
        if status in (301, 302, 303, 307, 308):
            location = (headers.get('location') or '').strip()
            if not location:
                raise Unavailable('下载跳转缺少目标地址。')
            if hop >= MAX_DOWNLOAD_REDIRECTS:
                raise Unavailable('下载跳转次数过多，已中止下载。')
            next_url = urljoin(current_url, location)
            parts = _validate_https_url(next_url)
            if parts.netloc == zlib_host:
                current_url = next_url
                continue
            _stream_epub_https(next_url, destination, user_agent=user_agent, max_redirects=MAX_DOWNLOAD_REDIRECTS - hop - 1)
            return
        _check_epub_headers(status, headers)
        _write_bytes_to_destination(body, destination)
        return
    raise Unavailable('下载跳转次数过多，已中止下载。')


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
        with suppress(Exception):
            page.evaluate('''async () => {
                const imgs = []
                for (const card of Array.from(document.querySelectorAll('z-bookcard')).slice(0, 30)) {
                    if ((card.getAttribute('extension') || '').trim().toLowerCase() !== 'epub') continue
                    const img = card.querySelector('img')
                    if (!img || img.currentSrc) continue
                    const lazy = img.getAttribute('data-src') || ''
                    if (lazy.startsWith('https://') && !lazy.includes('cover-not-exists')) {
                        img.src = lazy
                        imgs.push(img)
                    }
                }
                await Promise.race([
                    Promise.allSettled(imgs.map(item => item.decode ? item.decode() : Promise.resolve())),
                    new Promise(resolve => setTimeout(resolve, 4000)),
                ])
            }''')
        grouped = {}
        recognized = False
        for card in cards.all()[:30]:
            fields = card.evaluate('''card => {
                const field = key => card.getAttribute(key) || card.querySelector(`[slot="${key}"]`)?.textContent || ''
                return ['title','author','extension','href','language','filesize'].map(field)
            }''')
            title, author, extension, path, language, size = fields
            title, author = text(title), text(author)
            identity = _book_identity(path)
            recognized |= bool(title and extension.strip() and identity)
            if not title or extension.strip().lower() != 'epub' or not identity:
                continue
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
    if not _dl_path_valid(selection[0], path):
        raise Unavailable('无法确认当前版本的 EPUB 入口。')
    dl_url = ORIGINS[ZLIB] + path
    referer = page.url
    user_agent = _browser_user_agent(page)
    register()
    _download_epub(page, dl_url, referer, user_agent, destination)
