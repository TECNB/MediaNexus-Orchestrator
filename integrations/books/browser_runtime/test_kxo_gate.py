import os
import socket
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import Mock, patch

from .. import manga
from ..manga.test_account_probe import Page
from . import checks, runtime
from ..novels import owner


class GateTests(unittest.TestCase):
    def setUp(self):
        self.safe = Mock(return_value=(True, True))
        self.gate = runtime.KxoGate(self.safe)

    def ready(self):
        ticket = self.gate.begin()
        self.assertTrue(self.gate.complete(ticket))
        self.gate.run('status', {}, lambda: {'available': True})
        return ticket

    def blocked(self):
        operation = Mock()
        for action in ('status', 'search', 'volumes'):
            with self.assertRaises(checks.Failure):
                self.gate.run(action, {'query': '合成'}, operation)
        operation.assert_not_called()

    def test_default_pause_stale_or_unknown(self):
        with self.assertRaises(ValueError):
            runtime.serve('KXO')
        self.blocked()
        old = self.gate.begin()
        self.blocked()
        self.gate.pause()
        for unsafe in ((False, True), (True, False), (True, None), (1, True), None, RuntimeError()):
            ticket = self.gate.begin()
            self.assertFalse(self.gate.complete(old))
            self.assertTrue(self.gate.complete(ticket))
            self.safe.side_effect = [unsafe]
            with self.assertRaises(checks.Failure):
                self.gate.run('status', {}, self.fail)
            self.blocked()

    def test_takeover_drains_and_revokes_inflight_result(self):
        old = self.ready()
        started, release = threading.Event(), threading.Event()

        def operation():
            started.set()
            self.assertTrue(release.wait(3))

        with ThreadPoolExecutor(max_workers=2) as pool:
            active = pool.submit(self.gate.run, 'status', {}, operation)
            self.assertTrue(started.wait(2))
            grab = pool.submit(self.gate.begin, 3)
            with self.gate.condition:
                self.assertTrue(self.gate.condition.wait_for(lambda: self.gate.phase == 'draining', 2))
            self.blocked()
            self.assertFalse(grab.done())
            release.set()
            with self.assertRaises(checks.Failure):
                active.result(2)
            self.assertIsNotNone(grab.result(2))
        self.assertFalse(self.gate.complete(old))
        self.blocked()

    def test_only_status_opens_gate_without_catalog_requirements(self):
        ticket = self.gate.begin()
        self.assertTrue(self.gate.complete(ticket))
        for action in ('search', 'volumes'):
            with self.assertRaises(checks.Failure):
                self.gate.run(action, {}, self.fail)
        self.gate.run('status', {}, lambda: {'available': True})
        for result in ({'books': []}, {'books': [{'title': '合成', 'candidateId': 'abc42'}]}):
            self.assertIs(self.gate.run('search', {'query': '合成'}, lambda: result), result)
        self.assertIs(self.gate.ticket, ticket)

    def test_search_errors_propagate_and_allow_same_ticket_retry(self):
        ticket = self.ready()
        for code in ('SEARCH_PARSE', 'SEARCH_EMPTY', 'NAVIGATION'):
            failure = checks.Failure(code)
            with self.assertRaises(checks.Failure) as caught:
                self.gate.run('search', {'query': '合成'}, Mock(side_effect=failure))
            self.assertIs(caught.exception, failure)
            self.assertIs(self.gate.ticket, ticket)
            self.assertEqual(self.gate.run('search', {'query': '重试'}, lambda: {'books': []}), {'books': []})

    def test_bad_detail_does_not_block_another_book(self):
        ticket = self.ready()
        for code in ('SEARCH_PARSE', 'NAVIGATION'):
            failure = checks.Failure(code)
            with self.assertRaises(checks.Failure) as caught:
                self.gate.run('volumes', {'bookId': '41'}, Mock(side_effect=failure))
            self.assertIs(caught.exception, failure)
            result = {'volumes': [{'itemId': 'KXO:42:1'}]}
            self.assertIs(self.gate.run('volumes', {'bookId': '42'}, lambda: result), result)
            self.assertIs(self.gate.ticket, ticket)

    def test_detail_failure_cannot_mask_revoked_ticket_or_lost_exclusivity(self):
        def revoked():
            self.gate.pause()
            raise checks.Failure('SEARCH_PARSE')

        self.ready()
        with self.assertRaises(checks.Failure) as caught:
            self.gate.run('volumes', {'bookId': '41'}, revoked)
        self.assertEqual(caught.exception.code, 'LOGIN_UNKNOWN')
        self.blocked()
        self.ready()
        self.safe.side_effect = [(True, True), (True, False)]
        with self.assertRaises(checks.Failure) as caught:
            self.gate.run('volumes', {'bookId': '41'}, Mock(side_effect=checks.Failure('NAVIGATION')))
        self.assertEqual(caught.exception.code, 'LOGIN_UNKNOWN')
        self.blocked()

    def test_only_known_read_failures_keep_ticket(self):
        for action, code in (('volumes', 'LOGIN_UNKNOWN'), ('volumes', 'ORIGIN_REJECTED'), ('volumes', 'CHALLENGE'),
                             ('volumes', 'LOGIN_REQUIRED'), ('download', 'NAVIGATION'), ('unknown', 'SEARCH_PARSE')):
            self.ready()
            with self.assertRaises(checks.Failure) as caught:
                self.gate.run(action, {}, Mock(side_effect=checks.Failure(code)))
            self.assertEqual(caught.exception.code, code)
            self.blocked()

    def test_login_and_unclassified_failures_still_pause(self):
        for code in ('LOGIN_UNKNOWN', 'LOGIN_TIMEOUT', 'LOGIN_REQUIRED', 'CHALLENGE', 'ORIGIN_REJECTED',
                     'HTTP_REJECTED', 'OWNER_FAILED'):
            self.ready()
            with self.assertRaises(checks.Failure) as caught:
                self.gate.run('search', {}, Mock(side_effect=checks.Failure(code)))
            self.assertEqual(caught.exception.code, code)
            self.blocked()
        self.ready()
        with self.assertRaises(RuntimeError):
            self.gate.run('search', {}, Mock(side_effect=RuntimeError()))
        self.blocked()
        for code in ('NAVIGATION', 'SEARCH_PARSE', 'LOGIN_REQUIRED'):
            self.gate.complete(self.gate.begin())
            with self.assertRaises(checks.Failure):
                self.gate.run('status', {}, Mock(side_effect=checks.Failure(code)))
            self.blocked()

    def test_unsafe_snapshot_overrides_retryable_failure(self):
        self.ready()
        self.safe.side_effect = [(True, True), (True, False)]
        with self.assertRaises(checks.Failure) as caught:
            self.gate.run('search', {}, Mock(side_effect=checks.Failure('SEARCH_PARSE')))
        self.assertEqual(caught.exception.code, 'LOGIN_UNKNOWN')
        self.blocked()
        self.safe.side_effect = None
        self.ready()
        with self.assertRaises(checks.Failure):
            self.gate.run('status', {}, lambda: {'available': 1})
        self.blocked()
        self.ready()
        self.safe.side_effect = [(True, True), (False, True)]
        with self.assertRaises(checks.Failure):
            self.gate.run('status', {}, lambda: {'available': True})
        self.blocked()

    def test_drain_timeout_and_pause_during_verification(self):
        self.ready()

        def timeout():
            self.assertIsNone(self.gate.begin(timeout=0))
            return {'available': True}

        with self.assertRaises(checks.Failure):
            self.gate.run('status', {}, timeout)
        self.blocked()
        self.gate.complete(self.gate.begin())
        self.gate.run('status', {}, lambda: {'available': True})
        with self.assertRaises(checks.Failure):
            self.gate.run('search', {'query': '合成'}, self.gate.pause)
        self.blocked()

    def test_local_socket_with_synthetic_pages(self):
        stop, listening = threading.Event(), threading.Event()
        context = Mock()
        pages = []

        def new_page():
            page = Page()
            page.set_default_timeout = Mock()
            page.close = Mock()
            pages.append(page)
            return page

        def pump(milliseconds):
            listening.set()
            if stop.wait(0.005):
                raise SystemExit(0)

        context.new_page.side_effect = new_page
        context.pages = [Mock(wait_for_timeout=pump)]
        with tempfile.TemporaryDirectory(dir='/tmp') as folder, patch.dict(os.environ, BOOKS_READ_ONLY='true'), \
                patch.object(manga, 'session', side_effect=AssertionError('relaunch')):
            path = Path(folder) / 'gate.sock'

            def call(action, value=None):
                with socket.socket(socket.AF_UNIX) as client:
                    client.settimeout(4)
                    client.connect(str(path))
                    with client.makefile('rwb') as stream:
                        owner.send(stream, [action, value])
                        return owner.read(stream)

            thread = threading.Thread(target=runtime.kxo_socket, args=(path, context, self.gate), daemon=True)
            thread.start()
            try:
                self.assertTrue(listening.wait(2))
                self.assertTrue(call('health')['ok'])
                self.assertFalse(call('status')['ok'])
                ticket = self.gate.begin()
                self.assertFalse(call('search', '合成')['ok'])
                self.assertFalse(call('complete')['ok'])
                self.assertFalse(pages)
                self.assertTrue(self.gate.complete(ticket))
                self.assertFalse(call('volumes', '42')['ok'])
                self.assertTrue(call('status')['ok'])
                with patch.object(manga, 'search', side_effect=[checks.Failure('SEARCH_PARSE'), {'books': []}]):
                    self.assertEqual(call('search', '合成'), {'ok': False, 'code': 'SEARCH_PARSE'})
                    self.assertEqual(call('search', '重试'), {'ok': True, 'result': {'books': []}})
                self.assertEqual(len(pages), 3)
                for page in pages:
                    page.close.assert_called_once_with()
            finally:
                stop.set()
                thread.join(2)
            self.assertFalse(thread.is_alive())
            self.assertFalse(path.exists())
