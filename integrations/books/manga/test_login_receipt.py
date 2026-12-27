import io
import json
import subprocess
import unittest
from contextlib import redirect_stderr
from unittest.mock import Mock, patch

from .. import manga
from ..browser_runtime import checks
from .test_account_probe import ACCOUNT, Page, dispatch


HYPOTHETICAL_DOM = '''
const [source, text, kind] = JSON.parse(require('fs').readFileSync(0, 'utf8'));
global.location = {origin:'https://kxo.moe'};
const entry = {innerText:'登入', tagName:kind === 'unknown' ? undefined : kind === 'submit' ? 'BUTTON' : 'A',
    form:kind === 'submit' ? {} : null, type:kind === 'submit' ? 'submit' : '',
    origin:location.origin, pathname:'/login', getClientRects:() => [1], getAttribute:() => null,
    closest:selector => selector.startsWith('nav') ? kind !== 'plain' : kind === 'form',
    hasAttribute:name => name === 'onclick' && kind === 'interactive'};
global.getComputedStyle = () => ({visibility:'visible'});
global.document = {body:{innerText:text}, readyState:'complete', querySelectorAll:() => [entry]};
process.stdout.write(JSON.stringify(eval('(' + source + ')')()));
'''


class HypotheticalPage(Page):
    def __init__(self, body, kind):
        super().__init__(body)
        self.kind = kind

    def evaluate(self, script):
        payload = json.dumps([script, self.bodies[self.path], self.kind])
        return json.loads(subprocess.check_output(['node', '-e', HYPOTHETICAL_DOM], input=payload, text=True, timeout=5))


class LoginReceiptTests(unittest.TestCase):
    def rejected(self, page, branch, stage='ACCOUNT'):
        output = io.StringIO()
        with redirect_stderr(output):
            reply = dispatch(page, 'status' if stage == 'ACCOUNT' else 'search')
        self.assertEqual(reply, {'ok': False, 'code': 'LOGIN_REQUIRED'})
        self.assertEqual(output.getvalue(), f'KXO_LOGIN_REJECTED {stage} {branch}\n')
        page.field.press.assert_not_called()

    def test_guard_path_and_visible_field(self):
        for suffix, branch in [('/login', 'GUARD_PATH'), ('/signin', 'GUARD_PATH'),
                               ('/my.php?next=/login', 'GUARD_URL_ONLY')]:
            page = Page()
            navigate = page.goto

            def redirect(url, **options):
                response = navigate(url, **options)
                page.url = manga.ORIGIN + suffix
                return response

            page.goto = redirect
            self.rejected(page, branch)
        page = Page()
        page.reject = 'password'
        self.rejected(page, 'GUARD_PASSWORD')

    def test_control_and_conflict(self):
        for body, branch in [('登入', 'CONTROL'), (ACCOUNT, 'CONTROL_CONFLICT')]:
            page = Page(body)
            page.controls['/my.php'] = '登入'
            self.rejected(page, branch)
        page = Page()
        page.controls['/'] = '登录'
        self.rejected(page, 'CONTROL', 'HOME')

    def test_quota_history_is_not_a_grant(self):
        positive = ACCOUNT.replace('已用VIP額度：10', '已用VIP額度：8').replace('剩餘：0', '剩餘：2')
        for note in ('上次登入：昨日', '上次 登录：昨日', '退出登錄', '退出登录'):
            self.assertEqual(manga.remaining_bytes(positive + note), 2097152)
            self.assertEqual(manga.remaining_bytes(ACCOUNT + note), 0)
        for note in ('登入', '上次登入：昨日 登录', 'VIP開通日期', '剩餘：2.0M', 'B'):
            self.assertIsNone(manga.remaining_bytes(positive + note))
        self.assertIsNone(manga.remaining_bytes(positive.replace('8.0M', '7.0M')))
        page = Page(positive + ' 上次登入：昨日')
        page.goto(manga.ORIGIN + '/my.php', timeout=10000)
        locate = page.locator
        page.locator = lambda selector: Mock(inner_text=lambda: page.bodies[page.path]) if selector == 'body' else locate(selector)
        self.assertEqual(manga.page_quota(page), 2097152)
        page.controls['/my.php'] = '登入'
        with self.assertRaises(checks.Failure) as caught:
            manga.page_quota(page)
        self.assertEqual(caught.exception.code, 'LOGIN_REQUIRED')

    def test_hypothetical_navigation_and_unparsed_usage(self):
        body = ACCOUNT.replace('本月已用VIP額度：10.0M', '用VIP額度 未識別').replace('剩餘：0', '剩餘：2')
        self.assertIsNone(manga.remaining_bytes(body))
        page = HypotheticalPage(body, 'navigation')
        self.assertTrue(dispatch(page)['ok'])
        page.field.press.assert_called_once()
        self.rejected(HypotheticalPage(body, 'submit'), 'FORM_SUBMIT')
        for kind in ('unknown', 'plain', 'form', 'interactive'):
            self.rejected(HypotheticalPage(body, kind), 'CONTROL_CONFLICT')
        for reject, code in [('password', 'LOGIN_REQUIRED'), ('challenge', 'CHALLENGE')]:
            page = HypotheticalPage(body, 'navigation')
            page.reject = reject
            self.assertEqual(dispatch(page), {'ok': False, 'code': code})
            page.field.press.assert_not_called()

    def test_no_charge_on_missing_conflicting_or_insufficient_quota(self):
        request = dict(source='KXO', itemId='KXO:42:1001')
        row = dict(itemId=request['itemId'], stock='MISSING', sizeBytes=2048)
        for usage in ('', '用VIP額度 未識別', '本月已用VIP額度：9.0M'):
            body = ACCOUNT.replace('本月已用VIP額度：10.0M', usage).replace('剩餘：0', '剩餘：2')
            self.assertIsNone(manga.remaining_bytes(body, require_usage=True))
        for balance in (None, 0, 2047):
            with patch.object(manga, 'detail', return_value=dict(volumes=[row], remainingBytes=balance)), \
                    self.assertRaises(ValueError):
                manga.selection(None, request, for_charge=True)
