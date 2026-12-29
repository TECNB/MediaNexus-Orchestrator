import json
import os
import socket
import sys
import threading
import types
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest.mock import MagicMock, Mock, patch

from . import cdp_proxy, checks, client


class CdpProxyAndClientTest(unittest.TestCase):
    def test_proxy_rewrites_host_and_websocket_url(self):
        seen_hosts = []

        class MockCdp(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                seen_hosts.append(self.headers.get('Host'))
                payload = json.dumps({
                    'Browser': 'Chromium',
                    'webSocketDebuggerUrl': f'ws://127.0.0.1:{self.server.server_port}/devtools/browser/abc',
                }).encode()
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

        upstream = HTTPServer(('127.0.0.1', 0), MockCdp)
        up_thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        up_thread.start()
        proxy = cdp_proxy.Server(('127.0.0.1', 0), '127.0.0.1', upstream.server_port)
        proxy_thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        proxy_thread.start()
        try:
            with socket.create_connection(('127.0.0.1', proxy.server_address[1]), timeout=5) as sock:
                sock.sendall(b'GET /json/version HTTP/1.1\r\nHost: oracle-kxo-browser:9223\r\n\r\n')
                chunks = []
                while chunk := sock.recv(4096):
                    chunks.append(chunk)
            raw = b''.join(chunks)
            _, _, body = raw.partition(b'\r\n\r\n')
            data = json.loads(body)
            self.assertEqual(seen_hosts, [f'127.0.0.1:{upstream.server_port}'])
            self.assertEqual(data['webSocketDebuggerUrl'], 'ws://oracle-kxo-browser:9223/devtools/browser/abc')
        finally:
            proxy.shutdown()
            proxy.server_close()
            upstream.shutdown()
            upstream.server_close()

    def test_unconfigured_cdp_returns_novnc_hint(self):
        with patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(client.BrowserUnavailable) as ctx:
                with client.open_tab('KXO'):
                    pass
            self.assertIn('16086', str(ctx.exception))
            self.assertEqual(ctx.exception.reason, 'CDP_UNCONFIGURED')

            with self.assertRaises(client.BrowserUnavailable) as ctx2:
                with client.open_tab('ZLIBRARY'):
                    pass
            self.assertIn('16087', str(ctx2.exception))
            self.assertEqual(ctx2.exception.reason, 'CDP_UNCONFIGURED')

    def test_invalid_cdp_url_rejected(self):
        with patch.dict(os.environ, BOOKS_KXO_CDP_URL='not-a-url', clear=True):
            with self.assertRaises(client.BrowserUnavailable) as ctx:
                client.cdp_url('KXO')
            self.assertEqual(ctx.exception.reason, 'CDP_CONFIG')

    def test_open_tab_propagates_business_exceptions_without_rewriting_to_cdp_unavailable(self):
        page = Mock()
        context = Mock()
        context.new_page.return_value = page
        browser = Mock(contexts=[context])
        engine = Mock()
        engine.chromium.connect_over_cdp.return_value = browser
        playwright_cm = MagicMock()
        playwright_cm.__enter__.return_value = engine

        fake_sync_api = types.ModuleType('playwright.sync_api')
        fake_sync_api.sync_playwright = Mock(return_value=playwright_cm)
        fake_playwright = types.ModuleType('playwright')
        fake_playwright.sync_api = fake_sync_api

        with patch.dict(os.environ, BOOKS_ZLIBRARY_CDP_URL='http://oracle-zlibrary-browser:9223', clear=True), \
             patch.dict(sys.modules, {'playwright': fake_playwright, 'playwright.sync_api': fake_sync_api}):
            for exc in (checks.Failure('SEARCH_PARSE'), ValueError('bad input'), RuntimeError('boom')):
                page.close.reset_mock()
                browser.close.reset_mock()
                with self.assertRaises(type(exc)) as ctx:
                    with client.open_tab('ZLIBRARY'):
                        raise exc
                self.assertIs(ctx.exception, exc)
                page.close.assert_called_once()
                browser.close.assert_called_once()

    def test_open_tab_wraps_real_cdp_connect_failure_and_logs_sanitized_warning(self):
        engine = Mock()
        engine.chromium.connect_over_cdp.side_effect = ConnectionRefusedError('secret-token-should-not-leak')
        playwright_cm = MagicMock()
        playwright_cm.__enter__.return_value = engine

        fake_sync_api = types.ModuleType('playwright.sync_api')
        fake_sync_api.sync_playwright = Mock(return_value=playwright_cm)
        fake_playwright = types.ModuleType('playwright')
        fake_playwright.sync_api = fake_sync_api

        with patch.dict(os.environ, BOOKS_ZLIBRARY_CDP_URL='http://oracle-zlibrary-browser:9223', clear=True), \
             patch.dict(sys.modules, {'playwright': fake_playwright, 'playwright.sync_api': fake_sync_api}), \
             self.assertLogs(client.logger, level='WARNING') as logs:
            with self.assertRaises(client.BrowserUnavailable) as ctx:
                with client.open_tab('ZLIBRARY'):
                    self.fail('should not enter body')
            self.assertEqual(ctx.exception.reason, 'CDP_UNAVAILABLE')
            self.assertTrue(any('ZLIBRARY' in line and 'ConnectionRefusedError' in line for line in logs.output))
            self.assertFalse(any('secret-token-should-not-leak' in line for line in logs.output))

    def test_diamwall_http_513_raises_challenge_with_novnc_hint(self):
        origin = 'https://zh.z-library.sk'
        page = Mock(url=origin + '/')
        page.title.return_value = 'Opening zh.z-library.sk | DiamWall'
        page.locator.return_value.count.return_value = 0
        response = Mock(ok=False, status=513, request=Mock(url=origin + '/', redirected_from=None))

        with self.assertRaises(checks.Failure) as ctx:
            checks.response_ok(page, response, origin, diagnose=True)
        self.assertEqual(ctx.exception.code, 'CHALLENGE')
        self.assertIn('noVNC', str(ctx.exception))

        with self.assertRaises(checks.Failure) as guard_ctx:
            checks.guard(page, origin)
        self.assertEqual(guard_ctx.exception.code, 'CHALLENGE')

        page.title.return_value = 'Server Error'
        with self.assertRaises(checks.Failure) as rejected_ctx:
            checks.response_ok(page, response, origin, diagnose=True)
        self.assertEqual(rejected_ctx.exception.code, 'HTTP_REJECTED')
        self.assertEqual(rejected_ctx.exception.status, 513)


if __name__ == '__main__':
    unittest.main()
