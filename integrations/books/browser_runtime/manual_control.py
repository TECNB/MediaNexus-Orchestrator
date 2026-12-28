import os
import re
import select
import socket
import stat
import struct
import subprocess
import sys
import threading
import time
from contextlib import contextmanager
from pathlib import Path


SERVER = '/usr/bin/x11vnc'
OPTIONS = ('-norc', '-inetd', '-once', '-nopw', '-nosel', '-noremote', '-nocmds', '-nolookup', '-no6')
IDLE = '''
import ctypes as lib
class Info(lib.Structure):
    _fields_=[('window',lib.c_ulong),('state',lib.c_int),('kind',lib.c_int),('until',lib.c_ulong),('idle',lib.c_ulong),('mask',lib.c_ulong)]
xlib=lib.CDLL('libX11.so.6')
xlib.XOpenDisplay.restype=lib.c_void_p
display=lib.c_void_p(xlib.XOpenDisplay(None))
if not display: raise SystemExit(2)
xlib.XDefaultRootWindow.restype=lib.c_ulong
info=Info()
if not lib.CDLL('libXss.so.1').XScreenSaverQueryInfo(display,lib.c_ulong(xlib.XDefaultRootWindow(display)),lib.byref(info)): raise SystemExit(3)
print('IDLE' if info.idle>=60000 else 'BUSY')
'''


def idle(display):
    result = subprocess.run([sys.executable, '-I', '-B', '-c', IDLE], env={'DISPLAY': display}, timeout=0.5,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True)
    if result.stdout not in (b'IDLE\n', b'BUSY\n'):
        raise ValueError('unknown display state')
    return result.stdout == b'IDLE\n'


def no_listener():
    for name in ('tcp', 'tcp6'):
        if any(line.split()[3] == '0A' for line in Path('/proc/net', name).read_text().splitlines()[1:]):
            raise ValueError('unexpected listener')


def negotiate(relay):
    version = b'RFB 003.008\n'
    if receive(relay, 12) != version:
        raise ValueError('unsupported RFB version')
    relay.sendall(version)
    if receive(relay, 2) != b'\x01\x01':
        raise ValueError('unexpected RFB authentication')
    relay.sendall(b'\x01')
    if receive(relay, 4) != bytes(4):
        raise ValueError('RFB security failed')
    relay.sendall(b'\x01')
    header = receive(relay, 24)
    length = int.from_bytes(header[-4:], 'big')
    if header[:5] != struct.pack('!HHB', 1280, 800, 32) or length > 4096:
        raise ValueError('unexpected X display')
    receive(relay, length)
    relay.sendall(struct.pack('!BBHii', 2, 0, 2, 16, 0))
    relay.sendall(struct.pack('!BBHHHH', 3, 0, 0, 0, 1, 1))
    if receive(relay, 4) != b'\0\0\0\1':
        raise ValueError('unexpected framebuffer response')
    left, top, width, height, codec = struct.unpack('!HHHHi', receive(relay, 12))
    if (left, top, width, height) != (0, 0, 1, 1) or codec not in (0, 16):
        raise ValueError('incompatible RFB encoding')
    size = 4 if codec == 0 else int.from_bytes(receive(relay, 4), 'big')
    if not 0 < size <= 4096:
        raise ValueError('invalid framebuffer length')
    receive(relay, size)
    return 'RAW' if not codec else 'ZRLE'


def check_tools():
    info = Path(SERVER).lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_uid or info.st_mode & 0o6022:
        raise ValueError('untrusted desktop binary')
    if set(os.listdir('/sys/class/net')) != {'lo'}:
        raise ValueError('desktop smoke requires offline namespace')
    server, client = socket.socketpair()
    with server, client:
        identity = struct.unpack('3i', server.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
        if identity != (os.getpid(), 1001, 1001) or operator(client):
            raise ValueError('operator boundary unavailable')
    idle(os.environ['DISPLAY'])
    with desktop(os.environ['DISPLAY']) as relay:
        codec = negotiate(relay)
        no_listener()
    no_listener()
    print('KXO_OFFLINE_RFB_CLOSED', codec, flush=True)


def receive(peer, size):
    data = bytearray()
    while len(data) < size:
        part = peer.recv(size - len(data))
        if not part:
            raise ConnectionError('lost operator')
        data.extend(part)
    return bytes(data)


def command(peer):
    line = bytearray()
    while len(line) < 24:
        part = receive(peer, 1)
        if part == b'\n':
            return bytes(line)
        line.extend(part)
    raise ValueError('invalid control frame')


@contextmanager
def desktop(display):
    relay, server = socket.socketpair()
    with relay, server, subprocess.Popen([SERVER, *OPTIONS, '-display', display], stdin=server,
                                         stdout=server, stderr=subprocess.DEVNULL) as process:
        server.close()
        relay.settimeout(5)
        try:
            yield relay
            if process.poll() is not None:
                raise ConnectionError('desktop exited before detach')
            relay.shutdown(socket.SHUT_WR)
            if process.wait(timeout=3) != 0:
                raise ConnectionError('unclean desktop exit')
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
                    raise


def desktop_session(peer, display):
    with desktop(display) as relay:
        peer.settimeout(5)
        deadline = time.monotonic() + 1800
        exchanged = False
        while time.monotonic() < deadline:
            readable = select.select([peer, relay], [], [], 1)[0]
            if relay in readable:
                data = relay.recv(32768)
                if not data:
                    raise ConnectionError('desktop lost')
                peer.sendall(len(data).to_bytes(2, 'big') + data)
            if peer in readable:
                size = int.from_bytes(receive(peer, 2), 'big')
                if size == 0:
                    if not exchanged:
                        raise ConnectionError('no client')
                    return
                relay.sendall(receive(peer, size))
                exchanged = True
        raise TimeoutError('manual window expired')


def operator(peer):
    _, uid, gid = struct.unpack('3i', peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
    return uid == gid == 0


class ManualControl:
    def __init__(self):
        self.path = Path('/control/manual.sock')
        self.ticket = None
        self.phase = 'PAUSED'
        self.stopping = threading.Event()
        self.peer = None

    def snapshot(self, ticket):
        allowed = ('VERIFYING', 'PROVISIONAL', 'READY')
        if ticket is None or ticket is not self.ticket or self.phase not in allowed or self.stopping.is_set():
            return False, False
        try:
            info = self.path.lstat()
            if not os.path.samestat(info, self.identity) or stat.S_IMODE(info.st_mode) != 0o600:
                return False, False
            quiet = idle(self.display)
            if self.phase != 'READY':
                peer = self.peer
                if peer is None or (select.select([peer], [], [], 0)[0] and not peer.recv(1, socket.MSG_PEEK | socket.MSG_DONTWAIT)):
                    return False, False
            return ticket is self.ticket and self.phase in allowed and not self.stopping.is_set(), quiet is True
        except Exception:
            return False, False

    def revoke(self):
        self.ticket = None
        self.phase = 'PAUSED'
        self.pause()

    def handle(self, peer):
        peer.settimeout(5)
        verb = command(peer)
        if verb == b'STATUS':
            peer.sendall(self.phase.encode() + b'\n')
            return
        if verb == b'BEGIN':
            if self.phase != 'PAUSED':
                peer.sendall(b'OCCUPIED\n')
                return
            self.revoke()
            self.phase = 'DRAINING'
            self.ticket = self.begin(timeout=40)
            if self.ticket is None or self.stopping.is_set() or select.select([peer], [], [], 0)[0]:
                raise ConnectionError('failed to drain')
            self.phase = 'MANUAL'
            peer.sendall(b'DRAINED\n')
            peer.settimeout(130)
            if command(peer) != b'ATTACH':
                raise ValueError('no local client')
            desktop_session(peer, self.display)
            peer.sendall(b'\x00\x00DETACHED\n')
            if command(peer) != b'ACK':
                raise ConnectionError('detach not acknowledged')
            self.phase = 'DISCONNECTED'
            peer.sendall(b'HELD\n')
            return
        if verb == b'RETIRE' and self.phase in ('PAUSED', 'DISCONNECTED') and idle(self.display) is True:
            self.revoke()
            peer.sendall(b'QUIET\n')
            return
        if verb == b'FINISH' and self.phase == 'DISCONNECTED' and self.ticket is not None:
            if idle(self.display) is not True:
                peer.sendall(b'BUSY\n')
                return
            if not self.complete(self.ticket):
                raise ValueError('stale manual session')
            self.phase = 'VERIFYING'
            peer.sendall(b'PROBE\n')
            peer.settimeout(100)
            if command(peer) != b'VERIFIED' or self.snapshot(self.ticket) != (True, True):
                raise ValueError('catalog not verified')
            self.phase = 'PROVISIONAL'
            peer.sendall(b'PROVISIONAL\n')
            peer.settimeout(480)
            if command(peer) != b'COMMIT' or self.snapshot(self.ticket) != (True, True):
                raise ValueError('admin not verified')
            self.phase = 'READY'
            peer.sendall(b'READY\n')
            return
        self.revoke()
        peer.sendall(b'PAUSED\n')

    def listen(self, server):
        try:
            while not self.stopping.is_set():
                if not select.select([server], [], [], 0.2)[0]:
                    continue
                with server.accept()[0] as peer:
                    self.peer = peer
                    try:
                        if operator(peer) and not self.stopping.is_set():
                            self.handle(peer)
                    except Exception:
                        self.revoke()
                    finally:
                        self.peer = None
        finally:
            self.revoke()

    @contextmanager
    def bind(self, display, begin, complete, pause):
        folder = self.path.parent
        info = folder.lstat()
        if (not re.fullmatch(r':[0-9]+', display) or not stat.S_ISDIR(info.st_mode) or folder.resolve() != folder
                or info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o700 or self.stopping.is_set()):
            raise ValueError('unsafe control boundary')
        self.display, self.begin, self.complete, self.pause = display, begin, complete, pause
        with socket.socket(socket.AF_UNIX) as server:
            server.bind(str(self.path))
            identity = self.path.lstat()
            self.identity = identity
            self.path.chmod(0o600)
            server.listen(1)
            thread = threading.Thread(target=self.listen, args=(server,), daemon=True)
            thread.start()
            try:
                yield
            finally:
                self.stopping.set()
                self.revoke()
                peer = self.peer
                if peer is not None:
                    try:
                        peer.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                thread.join(6)
                if os.path.lexists(self.path) and os.path.samestat(identity, self.path.lstat()):
                    self.path.unlink()
                if thread.is_alive():
                    raise RuntimeError('control did not stop')
