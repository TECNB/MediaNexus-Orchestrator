import io
import json
import os
import socket
import subprocess
import unittest
from contextlib import nullcontext, redirect_stdout
from types import SimpleNamespace
from unittest.mock import Mock, patch

from .. import manga
from ..novels import browser, owner
from . import bridge, checks, handoff, runtime


SOURCES = [('KXO', manga.check_login, 10), ('ZLIBRARY', browser.check_library, 12)]
PRIVATE = 'https://private.invalid/?account=synthetic'


class Page:
    def __init__(self, ready=0, navigation=0):
        self.ready = ready
        self.navigation = navigation
        self.now = 0
        self.url = ''
        self.challenge = False
        self.response = SimpleNamespace(ok=True, request=None)

    def goto(self, url, **options):
        self.url = self.url or url
        self.now += self.navigation
        self.options = options
        return self.response

    def title(self):
        return '合成来源'

    def locator(self, selector):
        count = ('captcha' in selector and self.challenge) or ('logout' in selector and self.now >= self.ready)
        return Mock(count=lambda: int(count or selector == '#searchFieldx'))

    def evaluate(self, script):
        return self.now >= self.ready

    def wait_for_timeout(self, milliseconds):
        self.now += milliseconds / 1000


class ProbeTests(unittest.TestCase):
    def test_delayed_login_uses_remaining_navigation_budget(self):
        for source, check, budget in SOURCES:
            for latency in (0, 0.2):
                page = Page(ready=latency)
                with patch.object(checks.time, 'monotonic', lambda: page.now):
                    check(page)
                self.assertEqual(page.options['timeout'], budget * 1000)
                self.assertAlmostEqual(page.now, latency)
            page = Page(ready=budget + 1, navigation=budget - 0.25)
            with patch.object(checks.time, 'monotonic', lambda: page.now), self.assertRaises(checks.Failure) as caught:
                check(page)
            self.assertEqual(caught.exception.code, 'LOGIN_TIMEOUT')
            self.assertAlmostEqual(page.now, budget)

    def test_rejection_wins_even_with_login_evidence(self):
        for source, check, budget in SOURCES:
            origin = manga.ORIGIN if source == 'KXO' else browser.ORIGINS[browser.ZLIB]
            for code in ('CHALLENGE', 'LOGIN_REQUIRED', 'ORIGIN_REJECTED', 'HTTP_REJECTED', 'NAVIGATION'):
                page = Page()
                if code == 'CHALLENGE':
                    page.challenge = True
                elif code == 'LOGIN_REQUIRED':
                    page.url = origin + '/login'
                elif code == 'ORIGIN_REJECTED':
                    page.response.request = SimpleNamespace(url=origin + '/', redirected_from=SimpleNamespace(url=PRIVATE))
                elif code == 'HTTP_REJECTED':
                    page.response.ok = False
                else:
                    page.goto = Mock(side_effect=ValueError(PRIVATE))
                with self.assertRaises(checks.Failure) as caught:
                    check(page)
                self.assertEqual(caught.exception.code, code)
                self.assertNotIn(PRIVATE, str(caught.exception))

    def test_owner_failure_reaches_bridge_without_raw_error(self):
        for source, check, budget in SOURCES:
            page = Page()
            page.challenge = True
            packet = b'["status",null]\n'
            stream = io.BytesIO(packet)
            handler = runtime.kxo_dispatch if source == 'KXO' else lambda channel: owner.dispatch(None, channel)
            with patch.dict(os.environ, BOOKS_READ_ONLY='true'), patch.object(manga, 'session', return_value=nullcontext(page)), \
                    patch.object(browser, 'private_page', return_value=nullcontext(page)):
                owner.respond(stream, handler)
            reply = stream.getvalue()[len(packet):]
            self.assertEqual(json.loads(reply), {'ok': False, 'code': 'CHALLENGE'})
            connection = Mock()
            connection.makefile.return_value = nullcontext(Mock(readline=lambda limit: reply))
            path = Mock()
            path.lstat.return_value = SimpleNamespace(st_mode=0o140600, st_uid=os.geteuid())
            with patch.object(bridge, 'endpoint', return_value=path), \
                    patch.object(socket, 'socket', return_value=nullcontext(connection)), self.assertRaises(checks.Failure) as caught:
                bridge.request(source, 'status')
            self.assertEqual(caught.exception.code, 'CHALLENGE')
        stream = io.BytesIO()
        with patch.dict(os.environ, BOOKS_READ_ONLY='true'):
            owner.respond(stream, Mock(side_effect=RuntimeError(PRIVATE)))
        self.assertEqual(json.loads(stream.getvalue()), {'ok': False, 'code': 'OWNER_FAILED'})

    def test_actual_catalog_parser_distinguishes_no_matches_and_unrecognized_cards(self):
        with patch.dict(os.environ, BOOKS_READ_ONLY='true'):
            page = Page()
            page.get_by_text = Mock(return_value=Mock(count=lambda: 1))
            locate = page.locator
            cards = Mock()
            cards.count.return_value = 0
            cards.all.return_value = []
            page.locator = lambda selector: cards if selector == 'z-bookcard' else locate(selector)
            self.assertEqual(browser.z_books(page, '合成'), [])
            card = Mock()
            card.evaluate.return_value = ['合成', '', 'epub', '/unknown', '', '']
            cards.count.return_value = 1
            cards.all.return_value = [card]
            with self.assertRaises(checks.Failure) as caught:
                browser.z_books(page, '合成')
            self.assertEqual(caught.exception.code, 'SEARCH_PARSE')
            card.evaluate.return_value = ['合成', '', 'epub', '/book/42/abc', '', '']
            self.assertEqual(browser.z_books(page, '合成')[0][0], '合成')

    def test_untrusted_subprocess_output_and_timeout_fail_closed(self):
        for result in (subprocess.CompletedProcess([], 1, ('BROWSER_PROBE_FAILED LOGIN ' + PRIVATE).encode()),
                       subprocess.CompletedProcess([], 0, b''), subprocess.TimeoutExpired(PRIVATE, 90),
                       subprocess.CompletedProcess([], 1, b'BROWSER_LOGIN_OK KXO\n'),
                       subprocess.CompletedProcess([], 0, b'BROWSER_LOGIN_OK KXO\nBROWSER_SEARCH_OK KXO\n'),
                       subprocess.CompletedProcess([], 0, b'BROWSER_LOGIN_OK KXO\nBROWSER_LOGIN_OK KXO\n'),
                       subprocess.CompletedProcess([], 0, b'BROWSER_LOGIN_OK KXO\nBROWSER_PROBE_FAILED LOGIN CHALLENGE\n'),
                       subprocess.CompletedProcess([], 0, b'BROWSER_SEARCH_OK KXO\nBROWSER_LOGIN_OK KXO\n')):
            report = io.StringIO()
            with patch.object(subprocess, 'run', side_effect=[result]), redirect_stdout(report), \
                    self.assertRaises(checks.Failure) as caught:
                handoff.verify_handoff('synthetic', 'KXO')
            self.assertIn(caught.exception.code, ('IPC_FAILED', 'IPC_TIMEOUT', 'CHALLENGE'))
            self.assertNotIn('BROWSER_LOGIN_OK', report.getvalue())
            self.assertNotIn(PRIVATE, report.getvalue() + str(caught.exception))

    def test_catalog_gate_and_sanitized_handoff(self):
        for source, check, budget in SOURCES:
            cases = [([checks.Failure('CHALLENGE')], 'CHALLENGE'), ([socket.timeout(PRIVATE)], 'IPC_TIMEOUT'),
                     ([ValueError(PRIVATE)], 'IPC_FAILED')]
            if source == 'KXO':
                cases.extend([([{'available': True}], None), ([{'available': 1}], 'LOGIN_UNKNOWN'),
                              ([{'books': []}], 'LOGIN_UNKNOWN')])
            else:
                cases.extend([([True, [['合成', '', [{}]]]], None), ([True, []], 'SEARCH_EMPTY'),
                              ([True, {}], 'SEARCH_PARSE'), ([True, [None]], 'SEARCH_PARSE')])
            for replies, code in cases:
                capture = io.StringIO()
                with patch.object(runtime, 'request', side_effect=replies) as request, redirect_stdout(capture):
                    if code:
                        with self.assertRaises(SystemExit):
                            runtime.probe(source)
                    else:
                        runtime.probe(source)
                if source == 'KXO':
                    request.assert_called_once_with('KXO', 'status')
                    self.assertNotIn('SEARCH', capture.getvalue())
                self.assertNotIn(PRIVATE, capture.getvalue())
                output = capture.getvalue().encode()
                result = subprocess.CompletedProcess([], int(bool(code)), output, PRIVATE.encode())
                report = io.StringIO()
                with patch.object(subprocess, 'run', return_value=result), redirect_stdout(report):
                    if code:
                        with self.assertRaises(checks.Failure) as caught:
                            handoff.verify_handoff('synthetic', source)
                        self.assertEqual(caught.exception.code, code)
                        self.assertIn('SEARCH' if len(replies) == 2 else 'LOGIN', report.getvalue())
                    else:
                        handoff.verify_handoff('synthetic', source)
                self.assertNotIn(PRIVATE, report.getvalue())
                self.assertEqual('BROWSER_LOGIN_OK' in report.getvalue(), code is None or len(replies) == 2)
