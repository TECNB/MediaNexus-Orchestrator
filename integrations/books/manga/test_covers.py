import base64
import json
import subprocess
import unittest
from contextlib import contextmanager, nullcontext
from types import SimpleNamespace
from unittest.mock import patch

from .. import manga, worker
from ..browser import checks


FIRST = 'https://kmimg.moex.ink/cover/sigl/001/002/' + 'a' * 32 + '.jpg!cover_l'
SIGNED = 'https://kmimg.moex.ink/cover/sigl/b55/ec4/b55ec410f5231c16f80fb11d7f9c6a28.jpg!cover_l?sign=d93bbfa75b211304-2066832000-kmoe-0-0'
SECOND = FIRST.replace('aaaa', 'bbbb')
BACKGROUND = FIRST.replace('!cover_l', '!bgimg')


def card(key, title='合成'):
    return dict(href=f'{manga.ORIGIN}/c/{key}.htm', title=title)


def evaluate(script, fixture):
    setup = "const [source, first, second, bg] = JSON.parse(require('fs').readFileSync(0, 'utf8'));"
    result = subprocess.check_output(['node', '-e', setup + fixture + '''
        process.stdout.write(JSON.stringify(eval('(' + source + ')')()));
    '''], input=json.dumps([script, FIRST, SECOND, BACKGROUND]), text=True, timeout=5)
    return json.loads(result)


class FakeLocator:
    def __init__(self, page, selector):
        self.page = page
        self.selector = selector
        self.first = self

    def count(self):
        if 'captcha' in self.selector or 'challenge' in self.selector:
            return 1 if self.page.reject == 'challenge' else 0
        if 'password' in self.selector:
            return 1 if self.page.reject == 'password' else 0
        if 'search2' in self.selector:
            return 1
        return 0

    def evaluate(self, script, timeout=None):
        return True

    def fill(self, value, timeout=None):
        self.page.filled = value

    def press(self, key, timeout=None):
        self.page.url = f'{manga.ORIGIN}/list.php?s={self.page.filled}'
        self.page.nav_response = SimpleNamespace(
            ok=True, status=200, url=self.page.url,
            request=SimpleNamespace(method='GET', url=self.page.url, redirected_from=None))

    def inner_text(self):
        return 'VIP開通日期 2025-01-01 VIP期限至 2027-01-01 VIP額度:每月 200.0M 本月已用VIP額度:50.0M VIP每月額度:200.0M 剩餘:150.0M'


class SearchPage:
    def __init__(self, *anchors):
        self.anchors = list(anchors)
        self.url = ''
        self.visits = []
        self.now = 0.0
        self.reject = None
        self.filled = ''
        self.nav_response = None
        self.predicate = None
        self.empty = False

    def goto(self, url, wait_until=None, timeout=None):
        self.url = url
        self.visits.append(url)
        return SimpleNamespace(ok=True, status=200, url=url,
                               request=SimpleNamespace(method='GET', url=url, redirected_from=None))

    def title(self):
        return 'Just a moment' if self.reject == 'challenge' else 'KXO'

    def locator(self, selector):
        return FakeLocator(self, selector)

    def evaluate(self, script):
        if script == self.predicate:
            return dict(empty=self.empty, anchors=list(self.anchors))
        return True

    def wait_for_timeout(self, ms):
        self.now += ms / 1000.0

    @contextmanager
    def expect_navigation(self, wait_until=None, timeout=None):
        box = SimpleNamespace(value=None)
        yield box
        box.value = self.nav_response

    def wait_for_function(self, script, timeout=None):
        self.predicate = script
        return SimpleNamespace(json_value=lambda: dict(empty=self.empty, anchors=list(self.anchors)))


def query(page, action, payload):
    with patch.object(worker, 'directory'), \
         patch.object(manga, 'session', return_value=nullcontext(page)), \
         patch.object(checks.time, 'monotonic', lambda: page.now), \
         patch.object(manga.time, 'monotonic', lambda: page.now):
        return worker.execute('manga', action, payload)


class CoversAndSearchTest(unittest.TestCase):
    def test_late_cover_is_collected_without_opening_details(self):
        page = SearchPage(card('42'), card('A1'))
        original = page.evaluate

        def observe(script):
            if script == getattr(page, 'predicate', None):
                return dict(empty=False, anchors=[dict(card('42'), covers=[FIRST]), dict(card('A1'), covers=[SECOND])])
            return original(script)

        page.evaluate = observe
        books = query(page, 'search', {'query': '合成'})['books']
        self.assertEqual([book.get('coverUrl') for book in books], [FIRST, SECOND])
        self.assertEqual(len(page.visits), 2)

    def test_separate_cells_join_only_by_exact_work_link(self):
        page = SearchPage(card('A1'))
        query(page, 'search', {'query': '合成'})
        result = evaluate(page.predicate, '''
            const href = path => new URL(path, 'https://kxo.moe/list.php').href;
            function label(id) {
                const parentElement = {href:href(`/c/${id}.htm`),innerText:'同名'};
                return {parentElement,getClientRects:()=>[1],closest:()=>({querySelectorAll:()=>[]})};
            }
            const box = (path, url) => ({style:{backgroundImage:`url("${url}")`},
                closest:kind => kind === 'a[href]' ? {href:href(path)} : null});
            const labels = [label('42'), label('56ab'), label('73'), label('84')];
            const boxes = [box('//kxo.moe/c/56ab.htm',second),box('/c/42.htm',first.slice(6)),
                box('/c/42.htm',first),box('/c/42.htm',bg),box('/c/420.htm',second),
                box('/c/56AB.htm',first),box('https://other.invalid/c/42.htm',second),
                box('/c/73.htm',first),box('/c/73.htm',second),box('/c/84.htm',first.replace('https:', 'http:'))];
            global.getComputedStyle = () => ({visibility:'visible'});
            global.document = {body:{innerText:''},querySelectorAll:key=>key.endsWith('> b')?labels:boxes};
        ''')
        page = SearchPage(*result['anchors'])
        books = query(page, 'search', {'query': '合成'})['books']
        self.assertEqual(books, [dict(bookId='42', title='同名', coverUrl=FIRST),
                                 dict(candidateId='56ab', title='同名', coverUrl=SECOND),
                                 dict(bookId='73', title='同名'), dict(bookId='84', title='同名')])

    def test_missing_untrusted_or_conflicting_images_do_not_hide_results(self):
        for images in ([], [FIRST, SECOND], [BACKGROUND], [FIRST + '?other'], [FIRST.replace('https:', 'http:')],
                       [FIRST.replace('kmimg.moex.ink', 'kmimg.moex.ink.invalid')], [FIRST.replace('001', '../')]):
            page = SearchPage(dict(card('A1'), covers=images))
            self.assertEqual(query(page, 'search', {'query': '合成'})['books'], [{'candidateId': 'A1', 'title': '合成'}])

    def test_no_browser_or_arbitrary_network_access_for_cover(self):
        with patch.object(worker, 'directory'), patch.object(manga, 'session') as browser, \
                patch.object(manga.socket, 'gethostbyname') as resolve:
            for payload in ({'bookId': '42'}, {'coverUrl': FIRST, 'extra': 'x'}, {'coverUrl': BACKGROUND},
                            {'coverUrl': FIRST + '#other'}, {'coverUrl': FIRST.replace('https://', 'https://test@')},
                            {'coverUrl': FIRST.replace('kmimg.moex.ink', '127.0.0.1')}):
                with self.assertRaises(ValueError):
                    worker.execute('manga', 'cover', payload)
            resolve.assert_not_called()
            resolve.return_value = '127.0.0.1'
            with patch.object(manga.socket, 'create_connection') as connect, self.assertRaises(ValueError):
                worker.execute('manga', 'cover', {'coverUrl': FIRST})
            connect.assert_not_called()
            browser.assert_not_called()

    def test_fixed_tls_target_strict_bytes_and_size(self):
        image = b'\xff\xd8\xff' + b'fixture' + b'\xff\xd9'
        with patch.object(manga.socket, 'gethostbyname', return_value='1.1.1.1'), \
                patch.object(manga.socket, 'create_connection') as connect, patch.object(manga.ssl, 'create_default_context') as tls, \
                patch.object(manga.http.client, 'HTTPSConnection') as http:
            connection = http.return_value
            reply = connection.getresponse.return_value.__enter__.return_value
            reply.status, reply.length = 200, len(image)
            reply.headers.get_content_type.return_value = 'image/jpeg'
            reply.headers.get.return_value = 'identity'
            reply.read.return_value = image
            self.assertEqual(manga.cover(FIRST), {'base64': base64.b64encode(image).decode('ascii')})
            connect.assert_called_once_with(('1.1.1.1', 443), timeout=4)
            tls.return_value.wrap_socket.assert_called_once()

    def test_signed_hex_path_and_png_cover_are_supported(self):
        page = SearchPage(dict(card('25834', '爆笑校園'), covers=[SIGNED]))
        books = query(page, 'search', {'query': '爆笑校园'})['books']
        self.assertEqual(books, [dict(bookId='25834', title='爆笑校園', coverUrl=SIGNED)])

        png = b'\x89PNG\r\n\x1a\n' + b'fixture' + b'IEND\xaeB`\x82'
        with patch.object(manga.socket, 'gethostbyname', return_value='1.1.1.1'), \
                patch.object(manga.socket, 'create_connection'), patch.object(manga.ssl, 'create_default_context'), \
                patch.object(manga.http.client, 'HTTPSConnection') as http:
            connection = http.return_value
            reply = connection.getresponse.return_value.__enter__.return_value
            reply.status, reply.length = 200, len(png)
            reply.headers.get_content_type.return_value = 'image/png'
            reply.headers.get.return_value = 'identity'
            reply.read.return_value = png
            self.assertEqual(manga.cover(SIGNED), {'base64': base64.b64encode(png).decode('ascii')})
            requested_target = connection.request.call_args.args[1]
            self.assertEqual(
                requested_target,
                '/cover/sigl/b55/ec4/b55ec410f5231c16f80fb11d7f9c6a28.jpg!cover_l?sign=d93bbfa75b211304-2066832000-kmoe-0-0',
            )


if __name__ == '__main__':
    unittest.main()
