import base64
import hashlib
import os
import re
import secrets
import select
import subprocess
import sys
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

CLIENT_SHA256 = 'cd4f9c5d2b51728194271bf1d19d81a3c0d4102f2d8e53d2c28ebf2e04d4b6de'
KIT_SHA256 = 'f4bc90b34a1a90cfe611163f1a67089e7d11dad12237373156335ba562f5dc4d'


def require(condition):
    if not condition:
        raise ConnectionError('manual channel rejected')


def bundle(revision):
    require(re.fullmatch('[a-f0-9]{40}', revision))
    repo = Path(__file__).resolve().parents[3]
    git = ['git', '--no-replace-objects', '-C', str(repo)]
    require(subprocess.check_output([*git, 'rev-parse', 'HEAD', 'refs/remotes/origin/main'],
                                    stderr=subprocess.DEVNULL).splitlines() == [revision.encode()] * 2)

    def blob(name, digest):
        asset = revision + ':integrations/books/browser_runtime/' + name
        content = subprocess.check_output([*git, 'cat-file', 'blob', asset], stderr=subprocess.DEVNULL)
        require(hashlib.sha256(content).hexdigest() == digest)
        return content

    data = blob('novnc-rfb.bundle.js', CLIENT_SHA256)
    manifest = blob('novnc-source/SHA256SUMS', KIT_SHA256)
    for line in manifest.decode('ascii').splitlines():
        digest, name = line.split('  ')
        if name == 'novnc-rfb.bundle.js':
            require(digest == CLIENT_SHA256)
        else:
            blob('novnc-source/' + name, digest)
    return data


PAGE = '''<!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>KXO 人工登录</title>
<body style="margin:0;height:100vh;display:flex;flex-direction:column">
<header style="display:flex;align-items:center;gap:12px;padding:10px">
<button id="finish" type="button" disabled style="flex:none;padding:8px 16px">完成登录</button>
<span id="notice" role="status">正在连接远端桌面，请勿关闭此页。</span>
</header>
<main id="desktop" style="flex:1;min-height:0;overflow:hidden"></main>
<script type="module" src="/start.js"></script></body></html>'''.encode()


def bootstrap(host, nonce):
    return ("import RFB from '/rfb.js';\nconst channel=new WebSocket('ws://" + host + '/' + nonce + "',[]);\n" + '''
const finish = document.getElementById('finish');
const notice = document.getElementById('notice');
const desktop = new RFB(document.getElementById('desktop'), channel);
desktop.scaleViewport = true;
let ending = false;
function interrupted() {
    finish.disabled = true;
    if (!ending) notice.textContent = '连接中断，交接未确认。请联系操作人员核对终端回执。';
    ending = true;
}
channel.addEventListener('close', interrupted);
channel.addEventListener('error', interrupted);
desktop.addEventListener('disconnect', interrupted);
desktop.addEventListener('connect', () => {
    if (ending || channel.readyState !== WebSocket.OPEN) return;
    notice.textContent = '请在远端登录后点击「完成登录」，不要关闭远端浏览器或本机标签页。';
    finish.disabled = false;
});
finish.addEventListener('click', () => {
    if (ending || finish.disabled) return;
    if (channel.readyState !== WebSocket.OPEN) return interrupted();
    ending = true;
    finish.disabled = true;
    notice.textContent = '请保持此页打开，等待操作人员核对终端交接回执。登录状态尚未验证。';
    channel.close(4000);
    desktop.disconnect();
});
''').encode()


def read(stream, size, timeout=5):
    data = bytearray()
    deadline = time.monotonic() + timeout
    while len(data) < size:
        require(select.select([stream], [], [], max(0, deadline - time.monotonic()))[0])
        part = os.read(stream.fileno(), size - len(data))
        require(part)
        data.extend(part)
    return bytes(data)


def write(stream, data):
    while data:
        require(select.select([], [stream], [], 5)[1])
        data = data[os.write(stream.fileno(), data[:4096]):]


def browser_frame(client):
    kind, size = read(client, 2)
    require(kind in (0x82, 0x88, 0x8a) and 128 <= size < 255)
    size &= 127
    if size == 126:
        size = int.from_bytes(read(client, 2), 'big')
        require(kind == 0x82 and size >= 126)
    mask = read(client, 4)
    data = bytes(value ^ mask[index % 4] for index, value in enumerate(read(client, size)))
    if kind == 0x88:
        require(data == b'\x0f\xa0')
        return None
    if kind == 0x8a:
        require(not data)
        return b''
    require(data)
    return data


def forward(client, output, incoming):
    write(output, b'ATTACH\n')
    ping = time.monotonic() + 10
    waiting = False
    exchanged = False
    while True:
        ready = select.select([client, incoming], [], [], max(0, ping - time.monotonic()))[0]
        if time.monotonic() >= ping:
            require(not waiting)
            client.sendall(b'\x89\x00')
            waiting = True
            ping = time.monotonic() + 10
        if client in ready:
            data = browser_frame(client)
            if data is None:
                require(exchanged)
                write(output, b'\0\0')
                while True:
                    size = int.from_bytes(read(incoming, 2), 'big')
                    if not size:
                        require(read(incoming, 9) == b'DETACHED\n')
                        write(output, b'ACK\n')
                        return
                    read(incoming, size)
            if not data:
                waiting = False
            else:
                write(output, len(data).to_bytes(2, 'big') + data)
                exchanged = True
        if incoming in ready:
            size = int.from_bytes(read(incoming, 2), 'big')
            require(0 < size <= 32768)
            header = bytes([size]) if size < 126 else b'\x7e' + size.to_bytes(2, 'big')
            client.sendall(b'\x82' + header + read(incoming, size))


class LocalDesktop(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    rbufsize = 0
    timeout = 5

    def log_message(self, *args):
        pass

    def do_GET(self):
        self.close_connection = True
        server = self.server
        host = '127.0.0.1:' + str(server.server_port)
        if self.headers.get_all('Host') != [host]:
            return
        client = str(self.client_address[1])
        rows = subprocess.run(['/usr/sbin/lsof', '-nP', '-a', '-u', str(os.getuid()), '-iTCP:' + client,
                               '-sTCP:ESTABLISHED', '-Fn'], timeout=3, capture_output=True, text=True)
        require(rows.returncode == 0 and 'n127.0.0.1:' + client + '->' + host in rows.stdout.splitlines())
        if self.path == '/' and not server.nonce and self.headers.get('Sec-Fetch-Site') == 'none':
            server.nonce = secrets.token_urlsafe(32)
            content = PAGE
            mime = 'text/html'
        elif self.path == '/start.js' and server.nonce and self.headers.get('Sec-Fetch-Site') == 'same-origin':
            content = bootstrap(host, server.nonce)
            mime = 'text/javascript'
        elif self.path == '/rfb.js' and self.headers.get('Sec-Fetch-Site') == 'same-origin':
            content, mime = server.bundle, 'text/javascript'
        elif server.nonce and self.path == '/' + server.nonce:
            require(self.headers.get_all('Origin') == ['http://' + host] and self.headers.get('Upgrade', '').lower() == 'websocket'
                    and self.headers.get('Sec-WebSocket-Version') == '13')
            key = self.headers['Sec-WebSocket-Key'].encode('ascii')
            require(len(base64.b64decode(key, validate=True)) == 16)
            answer = hashlib.sha1(key + b'258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest()
            server.server_close()
            server.nonce = None
            self.send_response(101)
            self.send_header('Upgrade', 'websocket')
            self.send_header('Connection', 'Upgrade')
            self.send_header('Sec-WebSocket-Accept', base64.b64encode(answer).decode())
            self.end_headers()
            forward(self.connection, server.transport.stdin, server.transport.stdout)
            server.detached = True
            return
        else:
            return
        self.send_response(200)
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Referrer-Policy', 'no-referrer')
        self.send_header('Content-Security-Policy', "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src ws://" + host + "; frame-ancestors 'none'")
        self.send_header('Content-Type', mime)
        self.send_header('Content-Length', str(len(content)))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(content)


class Window(HTTPServer):
    allow_reuse_address = False
    detached = False
    nonce = None
    timeout = 1

    def handle_error(self, *args):
        raise ConnectionError('local session failed') from None


def manual(asset, transport):
    with subprocess.Popen(transport, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=0) as connection:
        try:
            require(read(connection.stdout, 8, 65) == b'DRAINED\n')
            with Window(('127.0.0.1', 0), LocalDesktop) as server:
                server.transport, server.bundle = connection, asset
                print('KXO_MANUAL http://127.0.0.1:%d/' % server.server_port, flush=True)
                deadline = time.monotonic() + 120
                while not server.detached:
                    require(time.monotonic() < deadline and connection.poll() is None)
                    server.handle_request()
            require(connection.wait(timeout=5) == 0)
            print('KXO_DETACHED_NOT_VERIFIED')
        finally:
            if connection.poll() is None:
                connection.stdin.close()
                connection.terminate()


if __name__ == '__main__':
    try:
        action, revision, *transport = sys.argv[1:]
        asset = bundle(revision)
        if action == 'manual' and transport:
            manual(asset, transport)
        else:
            require(action == 'check' and not transport)
    except Exception:
        raise SystemExit('KXO_LOCAL_CLIENT_BLOCKED_OR_CONNECTION_LOST') from None
