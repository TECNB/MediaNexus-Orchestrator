import os
import socket
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from pathlib import Path
from unittest.mock import Mock, patch

from .. import manga, worker
from ..manga.test_account_probe import Page
from . import checks, manual_client, manual_control, resident, runtime


def frame(kind, data):
    return bytes([kind, 128 + len(data)]) + b'\x01' * 4 + bytes(value ^ 1 for value in data)


class EntryTests(unittest.TestCase):
    def test_only_kxo_serve_injects_after_checks(self):
        with patch.object(runtime.sys, 'argv', ['runtime', 'serve']), patch.object(runtime.os, 'umask'), \
                patch.object(runtime.signal, 'signal'), patch.object(Path, 'mkdir'), \
                patch.object(runtime, 'runtime_check') as check, patch.object(runtime, 'serve') as serve, \
                patch.dict(os.environ, BOOKS_BROWSER_SOURCE='KXO'):
            check.side_effect = ValueError('sandbox')
            with self.assertRaisesRegex(ValueError, 'sandbox'):
                runtime.main()
            serve.assert_not_called()
            check.side_effect = None
            runtime.main()
            self.assertIsInstance(serve.call_args.kwargs['control'], manual_control.ManualControl)
            os.environ['BOOKS_BROWSER_SOURCE'] = 'ZLIBRARY'
            runtime.main()
            self.assertEqual(serve.call_args.args, ('ZLIBRARY',))
            self.assertFalse(serve.call_args.kwargs)


class ResidentTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        root = Path(stack.enter_context(tempfile.TemporaryDirectory(dir='/tmp'))).resolve()
        self.control = manual_control.ManualControl()
        self.control.path = root / 'manual.sock'
        self.gate = runtime.KxoGate(self.control.snapshot)
        self.browser = Mock()
        self.pages = []
        self.ready = threading.Event()
        self.stop = threading.Event()
        self.owner = resident.Resident(root, 'a' * 40)
        self.owner.created = ['gateway', 'owner']
        self.owner.controller = self.connect
        self.owner.validate = Mock()
        self.owner.isolated = Mock()
        self.quiet = stack.enter_context(patch.object(manual_control, 'idle', return_value=True))
        stack.enter_context(patch.object(manual_control, 'operator', return_value=True))
        stack.enter_context(patch.object(manga, 'session', side_effect=AssertionError('relaunch')))
        stack.enter_context(patch.dict(os.environ, BOOKS_READ_ONLY='true', BOOKS_KXO_SOCKET_DIR=str(root),
                                      BOOKS_BROWSER_SOURCE='KXO', BOOKS_STAGING_ROOT=str(root)))
        stack.enter_context(patch.object(resident.handoff, 'verify_handoff', side_effect=lambda _, source: runtime.probe(source)))
        stack.enter_context(self.control.bind(':91', self.gate.begin, self.gate.complete, self.gate.pause))

        def page():
            current = Page()
            current.close = Mock()
            current.set_default_timeout = Mock()
            self.pages.append((threading.get_ident(), current))
            return current

        def pump(milliseconds):
            self.ready.set()
            if self.stop.wait(0.005):
                raise SystemExit(0)

        self.browser.new_page.side_effect = page
        self.browser.pages = [Mock(wait_for_timeout=pump)]
        self.thread = threading.Thread(target=runtime.kxo_socket, args=(root / 'kxo.sock', self.browser, self.gate), daemon=True)
        self.thread.start()
        stack.callback(self.thread.join, 2)
        stack.callback(self.stop.set)
        self.assertTrue(self.ready.wait(2))

    @contextmanager
    def connect(self):
        with socket.socket(socket.AF_UNIX) as channel:
            channel.settimeout(3)
            channel.connect(str(self.control.path))
            yield channel

    def phase(self, expected):
        with self.connect() as channel:
            resident.exchange(channel, b'STATUS', expected)

    def blocked(self):
        self.assertFalse(worker.execute('manga', 'status', {})['available'])
        with self.assertRaises(checks.Failure):
            worker.execute('manga', 'search', {'query': '合成'})

    def window(self, lost=False):
        with ExitStack() as stack:
            browser, client, local, remote, relay, server = [stack.enter_context(stream) for _ in range(3)
                                                            for stream in socket.socketpair()]
            for stream in (browser, server, client, local, remote):
                stream.settimeout(4)
            stack.enter_context(patch.object(manual_control, 'desktop', return_value=relay))

            def session():
                with self.connect() as channel, remote:
                    resident.manual_connection(channel, remote.fileno(), remote.fileno())

            def forward():
                with local:
                    self.assertEqual(manual_control.receive(local, 8), b'DRAINED\n')
                    manual_client.forward(client, local, local)

            with ThreadPoolExecutor(max_workers=2) as pool:
                host, tunnel = pool.submit(session), pool.submit(forward)
                try:
                    server.sendall(b'RFB')
                    self.assertEqual(manual_control.receive(browser, 5), b'\x82\x03RFB')
                    browser.sendall(frame(0x82, b'hello'))
                    self.assertEqual(manual_control.receive(server, 5), b'hello')
                    self.blocked()
                    if lost:
                        browser.close()
                        with self.assertRaises(ConnectionError):
                            tunnel.result(3)
                        with self.assertRaises(ValueError):
                            host.result(3)
                    else:
                        browser.sendall(frame(0x88, b'\x0f\xa0'))
                        tunnel.result(3)
                        host.result(3)
                finally:
                    browser.close()
                    server.close()

    def test_close_before_notice_then_same_owner(self):
        self.phase(b'PAUSED')
        self.window()
        self.phase(b'DISCONNECTED')
        with self.connect() as channel:
            resident.exchange(channel, b'BEGIN', b'OCCUPIED')
        self.blocked()
        self.quiet.return_value = False
        with self.assertRaisesRegex(ValueError, 'NOT_IDLE'), self.owner.approval():
            self.fail()
        self.phase(b'DISCONNECTED')
        self.assertFalse(self.pages)
        self.quiet.return_value = True
        with patch.object(manga, 'search', side_effect=[checks.Failure('SEARCH_PARSE'), {'books': []}]) as lookup, \
                self.owner.approval():
            self.assertEqual(self.control.phase, 'PROVISIONAL')
            lookup.assert_not_called()
            with self.assertRaises(checks.Failure) as caught:
                worker.execute('manga', 'search', {'query': '合成'})
            self.assertEqual(caught.exception.code, 'SEARCH_PARSE')
            self.assertEqual(worker.execute('manga', 'search', {'query': '重试'}), {'books': []})
        self.phase(b'READY')
        self.assertTrue(worker.execute('manga', 'status', {})['available'])
        self.assertEqual([ident for ident, _ in self.pages], [self.thread.ident] * 4)
        self.browser.pages[0].close.assert_not_called()
        for _, page in self.pages:
            page.close.assert_called_once_with()

    def test_loss_and_failed_admin_revoke(self):
        self.window(lost=True)
        self.phase(b'PAUSED')
        self.blocked()
        self.window()
        with self.assertRaisesRegex(RuntimeError, 'admin'), self.owner.approval():
            raise RuntimeError('admin')
        self.phase(b'PAUSED')
        self.blocked()
        self.assertTrue(self.thread.is_alive())

    def test_lost_probe_and_nonoperator(self):
        self.window()
        with self.connect() as channel:
            resident.exchange(channel, b'FINISH', b'PROBE')
        self.phase(b'PAUSED')
        with patch.object(manual_control, 'operator', return_value=False), self.connect() as channel:
            with self.assertRaises(OSError):
                resident.exchange(channel, b'BEGIN', b'DRAINED')
        self.blocked()
        self.assertFalse(self.pages)
