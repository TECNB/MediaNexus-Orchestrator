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
        self.gate.run('search', {'query': runtime.KXO_PROBE_QUERY}, lambda: {'books': [{'bookId': '42', 'title': '合成'}]})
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

    def test_failed_probe_and_loss_require_new_manual_cycle(self):
        for result in ({'books': []}, {'books': [None]}):
            ticket = self.gate.begin()
            self.gate.complete(ticket)
            self.gate.run('status', {}, lambda: {'available': True})
            with self.assertRaises(checks.Failure):
                self.gate.run('search', {'query': '其他'}, self.fail)
            with self.assertRaises(checks.Failure):
                self.gate.run('search', {'query': runtime.KXO_PROBE_QUERY}, lambda: result)
            self.blocked()
        self.ready()
        with self.assertRaises(checks.Failure):
            self.gate.run('status', {}, Mock(side_effect=checks.Failure('LOGIN_REQUIRED')))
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
            self.gate.run('search', {'query': runtime.KXO_PROBE_QUERY}, self.gate.pause)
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
                self.assertTrue(call('status')['ok'])
                self.assertFalse(call('volumes', '42')['ok'])
                self.assertTrue(call('search', runtime.KXO_PROBE_QUERY)['result']['books'])
                self.assertTrue(call('search', '合成')['result']['books'])
                self.assertEqual(len(pages), 3)
                for page in pages:
                    page.close.assert_called_once_with()
            finally:
                stop.set()
                thread.join(2)
            self.assertFalse(thread.is_alive())
            self.assertFalse(path.exists())
