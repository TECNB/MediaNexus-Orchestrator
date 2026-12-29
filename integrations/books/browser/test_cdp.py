import json
import os
import socket
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest.mock import patch

from . import cdp_proxy, client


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


if __name__ == '__main__':
    unittest.main()
