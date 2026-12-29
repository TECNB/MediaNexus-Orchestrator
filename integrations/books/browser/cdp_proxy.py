#!/usr/bin/env python3
"""Minimal internal CDP HTTP/WebSocket proxy.

Chromium rejects DevTools requests whose Host header is a Docker service name
(e.g. oracle-kxo-browser:9223). This proxy rewrites Host to 127.0.0.1:9222 and
rewrites webSocketDebuggerUrl in /json* replies back to the caller's Host so
Playwright connect_over_cdp works over the private Docker network.
"""

import os
import select
import socket
import socketserver


TARGET_HOST = os.environ.get('CDP_TARGET_HOST', '127.0.0.1')
TARGET_PORT = int(os.environ.get('CDP_TARGET_PORT', '9222'))
LISTEN_HOST = os.environ.get('CDP_PROXY_HOST', '0.0.0.0')
LISTEN_PORT = int(os.environ.get('CDP_PROXY_PORT', '9223'))


def read_head(sock, limit=65536):
    buf = b''
    while b'\r\n\r\n' not in buf:
        chunk = sock.recv(4096)
        if not chunk:
            break
        buf += chunk
        if len(buf) > limit:
            raise ValueError('header too large')
    head, _, rest = buf.partition(b'\r\n\r\n')
    return head, rest


def rewrite_request(head, target_host, target_port):
    lines = head.split(b'\r\n')
    if not lines or not lines[0]:
        return b'', b'', False
    client_host = b''
    is_ws = False
    out = [lines[0]]
    for line in lines[1:]:
        lower = line.lower()
        if lower.startswith(b'host:'):
            client_host = line.split(b':', 1)[1].strip()
            continue
        if lower.startswith(b'connection:'):
            if b'upgrade' in lower:
                is_ws = True
            out.append(line)
            continue
        if lower.startswith(b'upgrade:') and b'websocket' in lower:
            is_ws = True
        out.append(line)
    out.append(f'Host: {target_host}:{target_port}'.encode('ascii'))
    if not is_ws:
        out = [l for l in out if not l.lower().startswith(b'connection:')]
        out.append(b'Connection: close')
    return b'\r\n'.join(out) + b'\r\n\r\n', client_host, is_ws


def rewrite_json_response(raw, client_host, target_host, target_port):
    if not client_host or b'\r\n\r\n' not in raw:
        return raw
    head, _, body = raw.partition(b'\r\n\r\n')
    for needle in (f'ws://{target_host}:{target_port}/'.encode('ascii'),
                   f'ws://localhost:{target_port}/'.encode('ascii')):
        body = body.replace(needle, b'ws://' + client_host + b'/')
    lines = [line for line in head.split(b'\r\n') if not line.lower().startswith((b'content-length:', b'connection:'))]
    lines.append(b'Connection: close')
    lines.append(f'Content-Length: {len(body)}'.encode('ascii'))
    return b'\r\n'.join(lines) + b'\r\n\r\n' + body


def pipe(a, b):
    sockets = (a, b)
    while True:
        readable, _, _ = select.select(sockets, (), (), 300)
        if not readable:
            break
        for src in readable:
            dst = b if src is a else a
            data = src.recv(65536)
            if not data:
                return
            dst.sendall(data)


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(15)
        try:
            head, rest = read_head(self.request)
            if not head:
                return
            target_host = self.server.target_host
            target_port = self.server.target_port
            req, client_host, is_ws = rewrite_request(head, target_host, target_port)
            if not req:
                return
            with socket.create_connection((target_host, target_port), timeout=10) as upstream:
                upstream.sendall(req + rest)
                if is_ws:
                    self.request.settimeout(None)
                    upstream.settimeout(None)
                    pipe(self.request, upstream)
                    return
                upstream.settimeout(15)
                headers, body = read_head(upstream)
                length = next((int(line.split(b':', 1)[1]) for line in headers.splitlines()
                               if line.lower().startswith(b'content-length:')), None)
                with upstream.makefile('rb') as stream:
                    body += stream.read() if length is None else stream.read(max(0, length - len(body)))
                raw = headers + b'\r\n\r\n' + body
                self.request.sendall(rewrite_json_response(raw, client_host, target_host, target_port))
        except OSError:
            pass


class Server(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, address, target_host=TARGET_HOST, target_port=TARGET_PORT):
        self.target_host = target_host
        self.target_port = target_port
        super().__init__(address, Handler)


def main():
    with Server((LISTEN_HOST, LISTEN_PORT), TARGET_HOST, TARGET_PORT) as server:
        server.serve_forever()


if __name__ == '__main__':
    main()
