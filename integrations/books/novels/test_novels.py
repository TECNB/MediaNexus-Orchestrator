import base64
import io
import os
import socket
import tempfile
import unittest
import zipfile
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import Mock, patch

from . import LIGHT, ZLIB, browser, claims, handle


class NovelTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        settings = patch.dict(os.environ, BOOKS_STAGING_ROOT=str(self.root),
                              BOOKS_NOVELS_PROFILE_ROOT=str(self.root))
        settings.start()
        self.addCleanup(settings.stop)
        session = patch.object(browser, 'session', return_value=nullcontext(Mock()))
        session.start()
        self.addCleanup(session.stop)

    def search(self):
        rows = [dict(ref=str(index), label=name, language='中文', size=size, cover=None)
                for index, (name, size) in enumerate([('精校 插画', '90 MB'), ('完本 精校', '50 MB'),
                                                      ('完本 精校 插画 含设定', '1 MB')])]
        with patch.object(browser, 'z_books', return_value=[('星河', '作者', rows)]):
            return handle('search', dict(source=ZLIB, query='星河'))['books'][0]['editions']

    def test_ranking_and_alternative(self):
        editions = self.search()
        self.assertEqual(['1 MB', '50 MB', '90 MB'], [row['size'] for row in editions])
        self.assertEqual([True, False, False], [row['recommended'] for row in editions])
        self.assertFalse(claims('未完结 无插画 重号'))
        item = editions[1]['itemId']
        self.assertNotIn('ref', editions[1])
        with patch.object(browser, 'verify_edition'):
            result = handle('validate', dict(itemIds=[item], source=ZLIB, replaceExisting=False))
            self.assertTrue(result['available'])
            self.assertEqual(64, len(result['selectionKeys'][0]))
            again = handle('validate', dict(itemIds=[self.search()[1]['itemId']], source=ZLIB))
            self.assertEqual(result, again)
        self.assertFalse(handle('validate', dict(itemIds=[item], source=LIGHT))['available'])
        self.assertFalse(handle('validate', dict(itemIds=[item, editions[0]['itemId']], source=ZLIB))['available'])
        self.assertIsNone(handle('cover', dict(itemId=item))['image'])

    def test_http_failure_and_unknown_actions(self):
        page = Mock()
        page.url = browser.ORIGINS[ZLIB] + '/s/test'
        page.goto.return_value.ok = False
        page.goto.return_value.status = 517
        page.goto.return_value.request.url = page.url
        page.goto.return_value.request.redirected_from = None
        with patch.object(browser, 'session', return_value=nullcontext(page)):
            self.assertFalse(handle('status', dict(source=ZLIB))['available'])
            result = handle('search', dict(source=ZLIB, query='星 河'))
            self.assertFalse(result['available'])
            self.assertIn('/s/%E6%98%9F%20%E6%B2%B3', page.goto.call_args.args[0])
        with self.assertRaises(ValueError):
            handle('other', {})

    def test_synthetic_cards_and_original_cover(self):
        page = Mock()
        page.url = browser.ORIGINS[ZLIB] + '/s/test'
        normal = Mock()
        empty_loc = Mock()
        empty_loc.count.return_value = 0
        page.locator.side_effect = lambda selector: empty_loc if any(k in selector for k in ('captcha', 'challenge', 'password')) else normal
        page.title.return_value = 'Z-Library'
        page.goto.return_value = Mock(ok=True, status=200, request=Mock(url=page.url, redirected_from=None))
        page.get_by_text.return_value = empty_loc
        cards = []
        for number, title in enumerate(['星河【完本】', '星河【完本 插画】'], 1):
            card = Mock()
            card.evaluate.return_value = [title, '作者', 'epub', f'/book/{number}/abc/slug', '中文', '2 MB']
            card.locator.return_value.first.evaluate.return_value = 'data:image/jpeg;base64,/9j/2Q=='
            cards.append(card)
        normal.all.return_value = cards
        with patch.object(browser, 'session', return_value=nullcontext(page)):
            result = handle('search', dict(source=ZLIB, query='星河'))
        self.assertEqual(1, len(result['books']))
        editions = result['books'][0]['editions']
        self.assertEqual(2, len(editions))
        self.assertEqual('星河【完本 插画】', editions[0]['label'])
        self.assertEqual('data:image/jpeg;base64,/9j/2Q==', handle('cover', dict(itemId=editions[0]['itemId']))['image'])

    def test_light_novel_uses_public_catalog(self):
        with patch.object(browser, 'session', side_effect=AssertionError('should not open browser')), \
             patch('integrations.books.novels.public_catalog.handle', return_value=dict(available=True, message='ok', books=[])) as pub:
            result = handle('search', dict(source=LIGHT, query='123'))
        self.assertTrue(result['available'])
        pub.assert_called_once()

    def test_receipt_and_no_overwrite(self):
        def save(page, source, selection, target, register):
            register()
            with zipfile.ZipFile(target, 'w') as archive:
                archive.writestr('mimetype', 'application/epub+zip')

        payload = dict(taskId='task1', itemId=self.search()[1]['itemId'], source=ZLIB)
        with patch.object(browser, 'acquire', side_effect=save) as acquire:
            result = handle('download', payload)
            self.assertTrue((self.root / 'task1' / result['artifactId']).is_file())
            self.assertEqual(result, handle('download', payload))
            self.assertEqual(result, handle('receipt', payload))
            acquire.assert_called_once()
        for task in ('..', '../other', 'link'):
            if task == 'link':
                (self.root / task).symlink_to(self.root)
            with self.assertRaises(ValueError):
                handle('download', dict(payload, taskId=task))

    def test_unknown_outcome_is_not_replayed(self):
        payload = dict(taskId='task2', itemId=self.search()[0]['itemId'], source=ZLIB)
        def timeout(page, source, selection, target, register):
            register()
            raise TimeoutError('private')

        with patch.object(browser, 'acquire', side_effect=timeout) as acquire:
            for attempt in range(2):
                with self.assertRaises(ValueError) as raised:
                    handle('download', payload)
                self.assertNotIn('private', str(raised.exception))
            acquire.assert_called_once()

    def test_worker_contract(self):
        from .. import worker
        item = self.search()[0]['itemId']
        payload = dict(source=ZLIB, replaceExisting=False, itemIds=[item])
        with patch.object(browser, 'verify_edition'):
            result = worker.execute('novels', 'validate', payload)
        self.assertTrue(result['available'])
        self.assertEqual(64, len(result['selectionKeys'][0]))

        def save(page, source, selection, target, register):
            register()
            with zipfile.ZipFile(target, 'w') as archive:
                archive.writestr('mimetype', 'application/epub+zip')

        request = dict(taskId='task', source=ZLIB, itemId=item, replaceExisting=False)
        with patch.object(browser, 'acquire', side_effect=save) as transfer:
            receipt = worker.execute('novels', 'download', request)
            self.assertEqual(receipt, worker.execute('novels', 'receipt', request))
            transfer.assert_called_once()

    def test_modern_zlibrary_book_href_and_png_webp_covers(self):
        page = Mock()
        page.url = browser.ORIGINS[ZLIB] + '/s/%E9%BE%99%E6%97%8F'
        normal = Mock()
        empty_loc = Mock()
        empty_loc.count.return_value = 0
        page.locator.side_effect = lambda selector: empty_loc if any(k in selector for k in ('captcha', 'challenge', 'password')) else normal
        page.title.return_value = '龙族：在 Z-Library 上搜索'
        page.goto.return_value = Mock(ok=True, status=200, request=Mock(url=page.url, redirected_from=None))
        page.get_by_text.return_value = empty_loc

        png = b'\x89PNG\r\n\x1a\n' + b'fixture' + b'IEND\xaeB`\x82'
        webp = b'RIFF\x10\x00\x00\x00WEBP' + b'fixture'
        png_url = 'https://s3proxy-alp2-covers.cdn-zlib.sk/covers100/a.png'
        webp_url = 'https://s3proxy-alp2-covers.cdn-zlib.sk/covers100/b.webp'

        listeners = {}
        page.on.side_effect = lambda event, fn: listeners.__setitem__(event, fn)

        card1 = Mock()
        card1.evaluate.return_value = ['龙族Ⅰ', '江南', 'epub', '/book/8vl15G8DOe/%E9%BE%99%E6%97%8F.html', '中文', '5.63 MB']
        card1.locator.return_value.count.return_value = 1
        card1.locator.return_value.first.evaluate.return_value = png_url

        card2 = Mock()
        card2.evaluate.return_value = ['龙族Ⅱ', '江南', 'epub', '/book/5R0W4rn7Op/%E9%BE%99%E6%97%8F2.html', '中文', '6.27 MB']
        card2.locator.return_value.count.return_value = 1
        card2.locator.return_value.first.evaluate.return_value = webp_url

        normal.all.return_value = [card1, card2]

        def fake_visit(p, source, path):
            listeners['response'](Mock(
                url=png_url, ok=True, headers={'content-type': 'image/png; charset=binary'},
                body=Mock(return_value=png), request=Mock(resource_type='image'),
            ))
            listeners['response'](Mock(
                url=webp_url, ok=True, headers={'content-type': 'image/webp'},
                body=Mock(return_value=webp), request=Mock(resource_type='image'),
            ))

        with patch.object(browser, 'visit', side_effect=fake_visit), \
             patch.object(browser, 'session', return_value=nullcontext(page)):
            result = handle('search', dict(source=ZLIB, query='龙族'))

        self.assertTrue(result['available'])
        self.assertEqual(2, len(result['books']))
        item1 = result['books'][0]['editions'][0]['itemId']
        item2 = result['books'][1]['editions'][0]['itemId']
        self.assertEqual('data:image/png;base64,' + base64.b64encode(png).decode('ascii'),
                         handle('cover', dict(itemId=item1))['image'])
        self.assertEqual('data:image/webp;base64,' + base64.b64encode(webp).decode('ascii'),
                         handle('cover', dict(itemId=item2))['image'])

    def test_route_filter_allows_zlib_cdn_and_blocks_private_ssrf(self):
        def fake_getaddrinfo(host, port, type=0):
            mapping = {
                's3proxy-alp2-covers.cdn-zlib.sk': [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('104.21.10.1', 443))],
                'rebind.cdn-zlib.sk': [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('10.0.0.5', 443))],
                'cdn.example.com': [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('93.184.216.34', 443))],
            }
            if host in mapping:
                return mapping[host]
            raise OSError('unresolvable')

        def run_route(filter_fn, url, resource_type='image', method='GET'):
            route = Mock()
            route.request = Mock(url=url, resource_type=resource_type, method=method)
            filter_fn(route)
            return route

        with patch.dict(os.environ, {}, clear=False), \
             patch.object(browser.socket, 'getaddrinfo', side_effect=fake_getaddrinfo):
            filt = browser._route_filter(ZLIB)
            self.assertEqual(1, run_route(filt, 'https://zh.z-library.sk/s/test', 'document').continue_.call_count)
            self.assertEqual(1, run_route(filt, 'https://s3proxy-alp2-covers.cdn-zlib.sk/covers100/x.jpg', 'image').continue_.call_count)
            self.assertEqual(1, run_route(filt, 'https://s3proxy-alp2-covers.cdn-zlib.sk/app.js', 'script').continue_.call_count)
            # SSRF / private / non-https / unrelated third-party tracker must be aborted
            self.assertEqual(1, run_route(filt, 'https://rebind.cdn-zlib.sk/a.jpg', 'image').abort.call_count)
            self.assertEqual(1, run_route(filt, 'http://s3proxy-alp2-covers.cdn-zlib.sk/a.jpg', 'image').abort.call_count)
            self.assertEqual(1, run_route(filt, 'https://127.0.0.1/a.jpg', 'image').abort.call_count)
            self.assertEqual(1, run_route(filt, 'https://oracle-books-worker/health', 'image').abort.call_count)
            self.assertEqual(1, run_route(filt, 'https://counter.yadro.ru/hit', 'image').abort.call_count)

            # HTTPS URL validation rejects HTTP and malformed targets
            self.assertEqual('cdn.example.com', browser._validate_https_url('https://cdn.example.com/signed.epub?sig=1').hostname)
            with self.assertRaises(browser.Unavailable):
                browser._validate_https_url('http://cdn.example.com/signed.epub')

        self.assertTrue(browser._dl_path_valid('/book/8vl15G8DOe', '/dl/owR9g3NeBl'))
        self.assertTrue(browser._dl_path_valid('/book/16740993/abc123', '/dl/16740993/xyz_9'))
        self.assertFalse(browser._dl_path_valid('/book/8vl15G8DOe', '/dl/../etc/passwd'))

    def _epub_bytes(self):
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, 'w') as archive:
            archive.writestr('mimetype', 'application/epub+zip')
        return buffer.getvalue()

    def _mock_acquire_page(self, dl_path='/dl/owR9g3NeBl', *, status=200, headers=None, body=None):
        page = Mock()
        page.url = browser.ORIGINS[ZLIB] + '/book/8vl15G8DOe/slug.html'
        button = Mock()
        button.count.return_value = 1
        button.is_enabled.return_value = True
        button.get_attribute.return_value = dl_path
        page.locator.return_value.filter.return_value = button

        cdp = Mock()
        listeners = {}
        cdp.on.side_effect = lambda event, fn: listeners.__setitem__(event, fn)
        body_calls = []

        def fake_send(method, params=None):
            if method == 'Fetch.getResponseBody':
                body_calls.append(params)
                raw = body if isinstance(body, bytes) else b''
                return {'body': base64.b64encode(raw).decode('ascii'), 'base64Encoded': True}
            return {}

        cdp.send.side_effect = fake_send
        page.context.new_cdp_session.return_value = cdp
        page._cdp = cdp
        page._body_calls = body_calls

        def fake_evaluate(script, *args):
            if 'navigator.userAgent' in script:
                return 'Mozilla/5.0 TestAgent'
            handler = listeners.get('Fetch.requestPaused')
            if handler is not None:
                resp_headers = [{'name': k, 'value': v} for k, v in (headers or {}).items()]
                handler({
                    'requestId': 'req-1',
                    'responseStatusCode': status,
                    'responseHeaders': resp_headers,
                })
            return None

        page.evaluate.side_effect = fake_evaluate
        return page

    def test_acquire_302_signed_redirect_streams_without_cookie(self):
        epub = self._epub_bytes()
        page = self._mock_acquire_page(
            status=302,
            headers={'Location': 'https://cdn.example.com/signed/book.epub?sig=abc'},
        )

        sent_headers = []

        class FakeResponse:
            status = 200

            def __init__(self):
                self._stream = io.BytesIO(epub)

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def getheader(self, name):
                return None

            def getheaders(self):
                return [('Content-Type', 'application/epub+zip'), ('Content-Length', str(len(epub)))]

            def read(self, size):
                return self._stream.read(size)

        class FakeConnection:
            def __init__(self, host, resolved_ip, timeout=60):
                self.host = host
                self.resolved_ip = resolved_ip

            def request(self, method, target, headers=None):
                sent_headers.append((self.host, self.resolved_ip, method, target, dict(headers or {})))

            def getresponse(self):
                return FakeResponse()

            def close(self):
                pass

        dest = self.root / 'out.part'
        registered = []
        with patch.object(browser, 'verify_edition'), \
             patch.object(browser.socket, 'getaddrinfo',
                          return_value=[(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('93.184.216.34', 443))]), \
             patch.object(browser, '_PublicHTTPSConnection', FakeConnection):
            browser.acquire(page, ZLIB, ('/book/8vl15G8DOe', '龙族Ⅰ', '江南', '龙族Ⅰ'), dest, lambda: registered.append(1))

        self.assertEqual([1], registered)
        self.assertEqual(epub, dest.read_bytes())
        page._cdp.detach.assert_called_once()
        self.assertEqual(1, len(sent_headers))
        host, ip, method, target, hdrs = sent_headers[0]
        self.assertEqual(('cdn.example.com', '93.184.216.34', 'GET', '/signed/book.epub?sig=abc'), (host, ip, method, target))
        self.assertNotIn('Cookie', hdrs)
        self.assertNotIn('cookie', {k.lower() for k in hdrs})
        self.assertEqual('Mozilla/5.0 TestAgent', hdrs.get('User-Agent'))

    def test_acquire_302_location_with_spaces_and_chinese_encodes_safely(self):
        epub = self._epub_bytes()
        location = 'https://cdl.ncdn.ec/dl/全职高手 精校.epub?filename=全职高手 完本 %E7%B2%BE%E6%A0%A1.epub&sig=abc+1=='
        page = self._mock_acquire_page(status=302, headers={'Location': location})
        sent_targets = []

        class FakeResponse:
            status = 200

            def __init__(self):
                self._stream = io.BytesIO(epub)

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def getheader(self, name):
                return None

            def getheaders(self):
                return [('Content-Type', 'application/epub+zip'), ('Content-Length', str(len(epub)))]

            def read(self, size):
                return self._stream.read(size)

        class FakeConnection:
            def __init__(self, host, resolved_ip, timeout=60):
                self.host = host
                self.resolved_ip = resolved_ip

            def request(self, method, target, headers=None):
                target.encode('ascii')
                sent_targets.append((self.host, target, dict(headers or {})))

            def getresponse(self):
                return FakeResponse()

            def close(self):
                pass

        dest = self.root / 'cn.part'
        with patch.object(browser, 'verify_edition'), \
             patch.object(browser.socket, 'getaddrinfo',
                          return_value=[(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('104.21.10.2', 443))]), \
             patch.object(browser, '_PublicHTTPSConnection', FakeConnection):
            browser.acquire(page, ZLIB, ('/book/8vl15G8DOe', '全职高手', '蝴蝶蓝', '全职高手'), dest, lambda: None)

        self.assertEqual(epub, dest.read_bytes())
        self.assertEqual(1, len(sent_targets))
        host, target, hdrs = sent_targets[0]
        self.assertEqual('cdl.ncdn.ec', host)
        self.assertNotIn(' ', target)
        self.assertIn('%E5%85%A8%E8%81%8C%E9%AB%98%E6%89%8B%20%E7%B2%BE%E6%A0%A1.epub', target)
        self.assertIn('%E7%B2%BE%E6%A0%A1.epub&sig=abc+1==', target)
        self.assertNotIn('%25E7', target)
        self.assertNotIn('cookie', {k.lower() for k in hdrs})
        with self.assertRaises(browser.Unavailable):
            browser._validate_https_url('https://cdl.ncdn.ec/bad\r\nheader')

    def test_acquire_rejects_private_and_loopback_redirect_ssrf(self):
        selection = ('/book/8vl15G8DOe', '龙族Ⅰ', '江南', '龙族Ⅰ')
        for target_url, resolved in [
            ('https://127.0.0.1/secret.epub', None),
            ('https://rebind.example.com/secret.epub', [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('10.0.0.8', 443))]),
        ]:
            page = self._mock_acquire_page(status=302, headers={'Location': target_url})
            dest = self.root / 'ssrf.part'
            with patch.object(browser, 'verify_edition'), \
                 patch.object(browser.socket, 'getaddrinfo', return_value=resolved or []):
                with self.assertRaises(browser.Unavailable) as raised:
                    browser.acquire(page, ZLIB, selection, dest, lambda: None)
            self.assertIn('公网安全校验', str(raised.exception))
            self.assertFalse(dest.exists())

    def test_acquire_rejects_html_non_epub_and_oversized(self):
        selection = ('/book/8vl15G8DOe', '龙族Ⅰ', '江南', '龙族Ⅰ')
        # HTML response on direct 200
        page = self._mock_acquire_page(
            status=200,
            headers={'Content-Type': 'text/html; charset=utf-8'},
            body=b'<html>limit reached</html>',
        )
        dest = self.root / 'html.part'
        with patch.object(browser, 'verify_edition'):
            with self.assertRaises(browser.Unavailable) as raised:
                browser.acquire(page, ZLIB, selection, dest, lambda: None)
        self.assertIn('网页', str(raised.exception))
        self.assertEqual([], page._body_calls)
        self.assertFalse(dest.exists())

        # Non-ZIP bytes on direct 200
        page = self._mock_acquire_page(
            status=200,
            headers={'Content-Type': 'application/octet-stream'},
            body=b'not a zip archive',
        )
        with patch.object(browser, 'verify_edition'):
            with self.assertRaises(browser.Unavailable) as raised:
                browser.acquire(page, ZLIB, selection, dest, lambda: None)
        self.assertIn('有效的 EPUB', str(raised.exception))
        self.assertFalse(dest.exists())

        # Oversized Content-Length (> 150 MiB)
        page = self._mock_acquire_page(
            status=200,
            headers={'Content-Type': 'application/epub+zip', 'Content-Length': str(browser.MAX_EPUB_BYTES + 1)},
            body=b'should-not-read',
        )
        with patch.object(browser, 'verify_edition'):
            with self.assertRaises(browser.Unavailable) as raised:
                browser.acquire(page, ZLIB, selection, dest, lambda: None)
        self.assertIn('150 MiB', str(raised.exception))
        self.assertEqual([], page._body_calls)
        self.assertFalse(dest.exists())

    def test_acquire_direct_200_epub_writes_destination(self):
        epub = self._epub_bytes()
        page = self._mock_acquire_page(
            status=200,
            headers={'Content-Type': 'application/epub+zip', 'Content-Length': str(len(epub))},
            body=epub,
        )
        dest = self.root / 'direct.part'
        registered = []
        with patch.object(browser, 'verify_edition'):
            browser.acquire(page, ZLIB, ('/book/8vl15G8DOe', '龙族Ⅰ', '江南', '龙族Ⅰ'), dest, lambda: registered.append(1))
        self.assertEqual([1], registered)
        self.assertEqual(epub, dest.read_bytes())
        self.assertTrue(zipfile.is_zipfile(dest))
        page._cdp.detach.assert_called_once()

    def test_unexpected_error_logs_sanitized_warning(self):
        payload = dict(taskId='task3', itemId=self.search()[0]['itemId'], source=ZLIB)
        secret_msg = 'boom https://cdn.example.com/a?token=supersecret12345678901234567890 cookie=sid=abcdef'
        with patch.object(browser, 'acquire', side_effect=RuntimeError(secret_msg)), \
             self.assertLogs('integrations.books.novels', level='WARNING') as captured:
            with self.assertRaises(ValueError):
                handle('download', payload)
        log_line = '\n'.join(captured.output)
        self.assertIn('action=download', log_line)
        self.assertIn('error=RuntimeError', log_line)
        self.assertNotIn('supersecret', log_line)
        self.assertNotIn('sid=abcdef', log_line)

    def test_unavailable_download_error_logs_sanitized_warning(self):
        payload = dict(taskId='task4', itemId=self.search()[0]['itemId'], source=ZLIB)
        msg = '来源下载失败 https://zh.z-library.sk/dl/secret?token=supersecret12345678901234567890'
        with patch.object(browser, 'acquire', side_effect=browser.Unavailable(msg)), \
             self.assertLogs('integrations.books.novels', level='WARNING') as captured:
            with self.assertRaises(ValueError):
                handle('download', payload)
        log_line = '\n'.join(captured.output)
        self.assertIn('action=download', log_line)
        self.assertIn('error=Unavailable', log_line)
        self.assertIn('<url>', log_line)
        self.assertNotIn('supersecret', log_line)
        self.assertNotIn('zh.z-library.sk', log_line)
