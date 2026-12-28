import io
import json
import os
import subprocess
import unittest
from contextlib import contextmanager, nullcontext
from functools import lru_cache
from types import SimpleNamespace
from unittest.mock import Mock, patch
from urllib.parse import urlencode

from .. import manga
from ..browser_runtime import checks, runtime
from ..novels import owner


ACCOUNT = 'VIP開通日期 未知 VIP期限至 2000-01-01 VIP額度：每月 本月已用VIP額度：10.0M VIP每月額度：10.0M 剩餘：0.0M'
DOM = '''
const [source, text, label, readyState] = JSON.parse(require('fs').readFileSync(0, 'utf8'));
const control = {innerText:label, getClientRects:() => [1], getAttribute:() => null};
global.getComputedStyle = () => ({visibility:'visible'});
global.document = {body:{innerText:text}, readyState,
    querySelectorAll:selector => label && selector.split(',').includes('button') ? [control] : []};
process.stdout.write(JSON.stringify(eval('(' + source + ')')()));
'''


@lru_cache(maxsize=64)
def evaluate_state(script, text, label, ready):
    payload = json.dumps([script, text, label, ready])
    return json.loads(subprocess.check_output(['node', '-e', DOM], input=payload, text=True, timeout=5))


class Page:
    def __init__(self, account=ACCOUNT, home='搜尋'):
        self.bodies = {'/my.php': account, '/': home}
        self.controls = {}
        self.visits = []
        self.field = Mock()
        self.field.count.return_value = 1
        self.field.evaluate.return_value = True
        self.response = SimpleNamespace(ok=True, request=None)
        self.now = 0
        self.ready = {}
        self.reject = None

    def goto(self, url, **options):
        self.url = url
        self.path = url[len(manga.ORIGIN):]
        self.visits.append((self.path, options['timeout']))
        self.now += 1
        if self.reject == 'redirect':
            self.response.request = SimpleNamespace(url='https://invalid.example/', redirected_from=None)
        if self.reject == 'wrong_path':
            self.url = manga.ORIGIN + '/'
        return self.response

    def title(self):
        return '驗證碼' if self.reject == 'challenge' else ''

    def locator(self, selector):
        if selector == 'form[name="search2"] input[name="s"]:visible':
            return self.field
        password = self.reject == 'password' and 'password' in selector
        return Mock(count=lambda: int(password))

    def evaluate(self, script):
        return evaluate_state(script, self.bodies[self.path], self.controls.get(self.path),
                              'complete' if self.now >= self.ready.get(self.path, 0) else 'interactive')

    def wait_for_timeout(self, milliseconds):
        self.now += milliseconds / 1000

    @contextmanager
    def expect_navigation(self, **options):
        navigation = SimpleNamespace()
        yield navigation
        self.url = manga.ORIGIN + '/list.php?' + urlencode({'s': self.field.fill.call_args.args[0]})
        request = SimpleNamespace(url=self.url, method='GET', redirected_from=None)
        navigation.value = SimpleNamespace(ok=True, request=request, url=self.url)

    def wait_for_function(self, script, **options):
        return Mock(json_value=lambda: dict(empty=False, anchors=[dict(href=manga.ORIGIN + '/c/42.htm', title='合成')]))


def dispatch(page, action='search'):
    packet = json.dumps([action, '合成' if action == 'search' else None]).encode() + b'\n'
    stream = io.BytesIO(packet)
    with patch.dict(os.environ, BOOKS_READ_ONLY='true'), patch.object(checks.time, 'monotonic', lambda: page.now), \
            patch.object(manga, 'session', return_value=nullcontext(page)):
        owner.respond(stream, runtime.kxo_dispatch)
    return json.loads(stream.getvalue()[len(packet):])


class AccountProbeTests(unittest.TestCase):
    def test_history_and_help_are_not_controls(self):
        for home in ('上次登入：昨日', '登出 上次登入：昨日', '如何安全登出'):
            with self.subTest(home=home):
                page = Page(ACCOUNT + ' 上次登入：昨日', home)
                self.assertEqual(dispatch(page), {'ok': True, 'result': {'books': [{'bookId': '42', 'title': '合成'}]}})
                self.assertEqual(page.visits, [('/my.php', 10000), ('/', 9000)])
                page.field.press.assert_called_once_with('Enter', timeout=8000)

    def test_help_cannot_replace_current_account(self):
        self.assertEqual(dispatch(Page(), 'status'), {'ok': True, 'result': {'available': True}})
        page = Page('如何安全登出', '如何安全登出')
        self.assertEqual(dispatch(page), {'ok': False, 'code': 'LOGIN_TIMEOUT'})
        self.assertEqual(page.visits, [('/my.php', 10000)])
        page.field.press.assert_not_called()
        self.assertAlmostEqual(page.now, 10)

    def test_whole_units_and_unique_evidence(self):
        for body in (ACCOUNT + 'B', ACCOUNT.replace('10.0M', '10.0MB'), ACCOUNT + 'M2'):
            self.assertIsNone(manga.remaining_bytes(body))
            page = Page(body)
            self.assertEqual(dispatch(page), {'ok': False, 'code': 'LOGIN_UNKNOWN'})
            page.field.press.assert_not_called()
        for body in (ACCOUNT * 2, ACCOUNT + ' 剩餘：1.0M', ACCOUNT.replace('剩餘：0', '剩餘：1'),
                     ACCOUNT.replace('VIP開通日期', '') + ' VIP開通日期'):
            page = Page(body)
            self.assertEqual(dispatch(page), {'ok': False, 'code': 'LOGIN_UNKNOWN'})
            page.field.press.assert_not_called()

    def test_controls_and_rejections_win(self):
        for path in ('/my.php', '/'):
            page = Page()
            page.controls[path] = '登 入'
            self.assertEqual(dispatch(page), {'ok': False, 'code': 'LOGIN_REQUIRED'})
            page.field.press.assert_not_called()
        page = Page()
        page.field.fill.side_effect = lambda *args, **kwargs: page.controls.update({'/': '登录'})
        self.assertEqual(dispatch(page), {'ok': False, 'code': 'LOGIN_REQUIRED'})
        page.field.press.assert_not_called()
        for reject, code in [('password', 'LOGIN_REQUIRED'), ('challenge', 'CHALLENGE'), ('http', 'HTTP_REJECTED'),
                             ('redirect', 'ORIGIN_REJECTED'), ('wrong_path', 'LOGIN_UNKNOWN')]:
            page = Page()
            page.reject = reject
            page.response.ok = reject != 'http'
            self.assertEqual(dispatch(page), {'ok': False, 'code': code})
            page.field.press.assert_not_called()

    def test_shared_deadline(self):
        page = Page()
        page.ready = {'/my.php': 8.5, '/': 11}
        self.assertEqual(dispatch(page), {'ok': False, 'code': 'LOGIN_TIMEOUT'})
        self.assertEqual(len(page.visits), 2)
        self.assertLessEqual(page.visits[1][1], 1500)
        self.assertAlmostEqual(page.now, 10, delta=0.002)
        page.field.press.assert_not_called()

    def test_login_control_on_results_rejects_catalog(self):
        page = Page()
        page.field.press.side_effect = lambda *args, **kwargs: page.controls.update({'/': '登錄'})
        self.assertEqual(dispatch(page), {'ok': False, 'code': 'LOGIN_REQUIRED'})
        page.field.press.assert_called_once()
