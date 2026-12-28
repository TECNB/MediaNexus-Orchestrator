import io
import json
import os
import socket
import subprocess
import unittest
from contextlib import nullcontext, redirect_stdout
from types import SimpleNamespace
from unittest.mock import Mock, patch

from ..novels import browser, owner
from . import bridge, checks, handoff, runtime


SOURCE = browser.ZLIB
HOME = browser.ORIGINS[SOURCE] + '/'
PRIVATE = 'https://synthetic.invalid/?account=secret'


def page_for(status=200, previous=None):
    page = Mock(url=HOME)
    page.title.return_value = 'synthetic'
    page.locator.side_effect = lambda selector: Mock(count=lambda: int('logout' in selector))
    request = SimpleNamespace(url=HOME, redirected_from=previous)
    page.goto.return_value = SimpleNamespace(request=request, ok=status == 200, status=status)
    return page


class NavigationTests(unittest.TestCase):
    def failure(self, page):
        packet = b'["status", null]\n'
        stream = io.BytesIO(packet)
        with patch.dict(os.environ, BOOKS_READ_ONLY='true'), patch.object(browser, 'private_page', return_value=nullcontext(page)):
            owner.respond(stream, lambda channel: owner.dispatch(None, channel))
        reply = stream.getvalue()[len(packet):]
        self.assertNotIn(PRIVATE.encode(), reply)
        return json.loads(reply)

    def test_navigation_categories(self):
        page = page_for()
        page.goto.return_value = None
        self.assertEqual(self.failure(page), {'ok': False, 'code': 'NO_RESPONSE'})
        page.goto.side_effect = TimeoutError(PRIVATE)
        self.assertEqual(self.failure(page), {'ok': False, 'code': 'NAVIGATION'})
        for status in (307, 403, 429, 517, 599):
            self.assertEqual(self.failure(page_for(status)), {'ok': False, 'code': 'HTTP_REJECTED', 'status': status})

    def test_origin_and_login_guards(self):
        foreign = SimpleNamespace(url=PRIVATE, redirected_from=None)
        self.assertEqual(self.failure(page_for(517, foreign)), {'ok': False, 'code': 'ORIGIN_REJECTED'})
        same = SimpleNamespace(url=HOME, redirected_from=None)
        page = page_for(200, same)
        self.assertTrue(browser.check_library(page))
        page.goto.assert_called_once_with(HOME, wait_until='domcontentloaded', timeout=12000)
        page.url = HOME + 'login'
        self.assertEqual(self.failure(page)['code'], 'LOGIN_REQUIRED')
        page.title.return_value = 'Just a moment'
        self.assertEqual(self.failure(page)['code'], 'CHALLENGE')
        page.url = PRIVATE
        self.assertEqual(self.failure(page)['code'], 'ORIGIN_REJECTED')

    def test_status_allowlist(self):
        for status in (True, 517.0, '517', PRIVATE, [517], None, 99, 200, 299, 600):
            page = page_for(403)
            page.goto.return_value.status = status
            self.assertEqual(self.failure(page), {'ok': False, 'code': 'HTTP_REJECTED'})
        self.assertIsNone(checks.Failure('CHALLENGE', 517).status)
        self.assertEqual(checks.Failure(PRIVATE, 517).code, 'OWNER_FAILED')

    def report(self, output):
        report = io.StringIO()
        process = subprocess.CompletedProcess([], 1, output, PRIVATE.encode())
        with patch.object(subprocess, 'run', return_value=process), redirect_stdout(report), self.assertRaises(checks.Failure) as caught:
            handoff.verify_handoff('synthetic', SOURCE)
        self.assertNotIn(PRIVATE, report.getvalue() + str(caught.exception))
        return caught.exception, report.getvalue()

    def test_owner_to_handoff(self):
        reply = json.dumps(self.failure(page_for(517))).encode() + b'\n'
        path = Mock()
        path.lstat.return_value = SimpleNamespace(st_mode=0o140600, st_uid=os.geteuid())
        connection = Mock()
        connection.makefile.return_value = nullcontext(Mock(readline=lambda limit: reply))
        with patch.object(bridge, 'endpoint', return_value=path), patch.object(socket, 'socket', return_value=nullcontext(connection)), self.assertRaises(checks.Failure) as caught:
            bridge.request(SOURCE, 'status')
        for stage, replies in [('LOGIN', [caught.exception]), ('SEARCH', [True, caught.exception])]:
            output = io.StringIO()
            with patch.object(runtime, 'request', side_effect=replies) as request, redirect_stdout(output), self.assertRaises(SystemExit):
                runtime.probe(SOURCE)
            self.assertEqual(request.call_count, len(replies))
            failure, report = self.report(output.getvalue().encode())
            self.assertEqual((failure.code, failure.status), ('HTTP_REJECTED', 517))
            self.assertIn(f'BROWSER_PROBE_FAILED ZLIBRARY {stage} HTTP_REJECTED 517\n', report)

    def test_rejects_malformed_or_wrong_stage(self):
        for tail in ('LOGIN HTTP_REJECTED 517 ' + PRIVATE, 'LOGIN HTTP_REJECTED 200', 'LOGIN HTTP_REJECTED 600',
                     'SEARCH HTTP_REJECTED 517', 'LOGIN CHALLENGE 517', 'LOGIN ' + PRIVATE):
            failure, report = self.report(('BROWSER_PROBE_FAILED ' + tail).encode())
            self.assertEqual((failure.code, failure.status), ('IPC_FAILED', None))
            self.assertNotIn('517', report)
        failure, _ = self.report(b'BROWSER_PROBE_FAILED LOGIN HTTP_REJECTED')
        self.assertEqual((failure.code, failure.status), ('HTTP_REJECTED', None))
