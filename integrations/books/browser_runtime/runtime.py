import fcntl
import io
import os
import re
import select
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time
from contextlib import contextmanager
from importlib.metadata import version
from pathlib import Path
from urllib.parse import urlsplit

from .. import manga
from ..manga.ownership import exclusive_profile, mount_identity
from ..novels import owner
from .bridge import endpoint, kxo_query, request
from . import checks


def require(condition):
    if not condition:
        raise ValueError('browser runtime prerequisite failed')


def runtime_check():
    require(os.geteuid() == os.getegid() == 1001 and os.environ.get('BOOKS_READ_ONLY') == 'true')
    fields = dict(line.split(':', 1) for line in Path('/proc/self/status').read_text().splitlines() if ':' in line)
    require(int(fields['CapEff'], 16) == 0 and int(fields['CapBnd'], 16) == 0
            and int(fields['NoNewPrivs']) == 1 and int(fields['Seccomp']) == 2)
    require(Path('/proc/self/attr/current').read_text().strip() == 'docker-default (enforce)')
    require(not os.path.exists('/var/run/docker.sock') and version('playwright') == '1.65.3')
    require(not any(os.environ.get(key) for key in ('DISPLAY', 'PWDEBUG', 'NODE_OPTIONS',
                                                    'PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH', 'PLAYWRIGHT_NODEJS_PATH')))
    from playwright.sync_api import sync_playwright
    with sync_playwright() as engine:
        executable = engine.chromium.executable_path
        require(executable == '/ms-playwright/chromium-1255/chrome-linux-arm64/chrome')
        require(subprocess.check_output([executable, '--version'], text=True, timeout=5).strip().endswith(' 159.0.8154.6'))


def profile_check(profile, directory):
    identity = mount_identity(profile)
    mount_identity(directory)
    require(not profile.is_relative_to(directory) and not directory.is_relative_to(profile))
    require(f'{identity[1]}:{identity[2]}' == os.environ['BOOKS_PROFILE_ID'])
    require(profile.stat().st_uid == os.geteuid() and stat.S_IMODE(profile.stat().st_mode) == 0o700)
    require(not os.statvfs(profile).f_flag & os.ST_RDONLY and not os.statvfs(directory).f_flag & os.ST_RDONLY)
    for name in ('SingletonLock', 'SingletonSocket', 'SingletonCookie', 'DevToolsActivePort'):
        require(not os.path.lexists(profile / name))
    for name, expected in [('Default', stat.S_ISDIR), ('Local State', stat.S_ISREG)]:
        info = (profile / name).lstat()
        require(expected(info.st_mode) and info.st_uid == os.geteuid())


@contextmanager
def handoff(source):
    path = endpoint(source)
    require(not os.path.lexists(path))
    if source == 'KXO':
        require('BOOKS_ZLIBRARY_OWNER_PROFILE' not in os.environ)
        with exclusive_profile() as profile:
            profile_check(profile, path.parent)
            require(os.statvfs(os.environ['BOOKS_MANGA_ROOT']).f_flag & os.ST_RDONLY)
            yield profile
        return
    require(os.environ.get('BOOKS_ZLIBRARY_SINGLE_OWNER') == '1' and 'KXO_PROFILE' not in os.environ)
    profile = Path(os.environ['BOOKS_ZLIBRARY_OWNER_PROFILE'])
    require(not os.path.lexists(profile / '.kxo-worker-owner'))
    descriptor = os.open(path.parent / 'owner.lock', os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
    with os.fdopen(descriptor, 'r+b') as lock:
        info = os.fstat(lock.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and info.st_nlink == 1
                and stat.S_IMODE(info.st_mode) == 0o600)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(not os.path.lexists(path))
        profile_check(profile, path.parent)
        yield profile


@contextmanager
def display():
    reader, writer = os.pipe()
    with os.fdopen(reader, 'rb') as output, os.fdopen(writer, 'wb') as destination:
        process = subprocess.Popen(['Xvfb', '-displayfd', str(writer), '-screen', '0', '1280x800x24', '-nolisten', 'tcp'],
                                   pass_fds=(writer,))
        try:
            destination.close()
            require(select.select([output], [], [], 6)[0])
            number = output.readline(16).strip()
            require(number.isdigit() and process.poll() is None)
            os.environ['DISPLAY'] = ':' + number.decode('ascii')
            yield
        finally:
            os.environ.pop('DISPLAY', None)
            process.terminate()
            process.wait(timeout=5)


@contextmanager
def kxo_request_page(context):
    page = context.new_page()
    try:
        page.set_default_timeout(10000)
        yield page
    finally:
        page.close()


class KxoGate:
    def __init__(self, snapshot):
        self.snapshot = snapshot
        self.condition = threading.Condition()
        self.active = False
        self.phase = 'paused'
        self.ticket = None

    def pause(self):
        with self.condition:
            self.phase = 'paused'
            self.ticket = None
            self.condition.notify_all()

    def begin(self, timeout=40):
        with self.condition:
            if self.phase in ('draining', 'manual'):
                return None
            self.phase = 'draining'
            ticket = self.ticket = object()
            self.condition.notify_all()
            if not self.condition.wait_for(lambda: not self.active or ticket is not self.ticket, timeout):
                self.pause()
                return None
            if ticket is not self.ticket:
                return None
            self.phase = 'manual'
            return ticket

    def complete(self, ticket):
        with self.condition:
            if self.phase != 'manual' or ticket is not self.ticket:
                return False
            self.phase = 'login'
            return True

    def check(self, ticket):
        try:
            disconnected, idle = self.snapshot(ticket)
            safe = disconnected is True and idle is True
        except Exception:
            safe = False
        with self.condition:
            if ticket is not self.ticket or not safe:
                raise checks.Failure('LOGIN_UNKNOWN')

    def run(self, action, payload, operation):
        with self.condition:
            phase, ticket = self.phase, self.ticket
            allowed = phase == 'ready' or (phase == 'login' and action == 'status')
            if self.active or not allowed:
                raise checks.Failure('LOGIN_UNKNOWN')
            self.active = True
        keep_session = False
        try:
            self.check(ticket)
            result = operation()
            if action == 'status' and (not isinstance(result, dict) or result.get('available') is not True):
                raise checks.Failure('LOGIN_UNKNOWN')
            self.check(ticket)
            with self.condition:
                if self.ticket is not ticket:
                    raise checks.Failure('LOGIN_UNKNOWN')
                self.phase = 'ready'
                keep_session = True
            return result
        except checks.Failure as error:
            if action in ('search', 'volumes') and error.code in ('SEARCH_PARSE', 'SEARCH_EMPTY', 'NAVIGATION'):
                self.check(ticket)
                keep_session = True
            raise
        finally:
            with self.condition:
                if not keep_session and self.ticket is ticket:
                    self.pause()
                self.active = False
                self.condition.notify_all()


def kxo_dispatch(stream, context=None, *, gate=None):
    action, value = owner.read(stream)
    if action == 'health' and value is None:
        result = True
    else:
        if action == 'authorize':
            from .bridge import ingest_approved
            print('KXO_AUTHORIZE PRECHECK', file=sys.stderr, flush=True)
            require(context is not None and gate is not None and os.environ.get('BOOKS_BROWSER_SOURCE') == 'KXO'
                    and os.environ.get('BOOKS_READ_ONLY') == 'true' and isinstance(value, str)
                    and re.fullmatch(r'KXO:[1-9][0-9]{0,11}:[1-9][0-9]{0,11}', value) and ingest_approved())
            ticket = gate.ticket
            payload = dict(source='KXO', itemId=value, replaceExisting=False)

            def check_grant():
                require(ingest_approved())
                gate.check(ticket)
        else:
            payload = kxo_query(action, value)
        def operation():
            with (manga.session() if context is None else kxo_request_page(context)) as page:
                if action == 'search':
                    return manga.search(page, payload['query'])
                if action == 'authorize':
                    return manga.authorize(page, payload, check_grant)
                manga.check_login(page)
                if action == 'volumes' and 'candidateId' in payload:
                    return manga.candidate_detail(page, payload['candidateId'])
                return {'available': True} if action == 'status' else manga.detail(page, payload['bookId'])

        try:
            if context is None and gate is None:
                result = operation()
            else:
                require(context is not None and gate is not None)
                result = gate.run(action, payload, operation)
        except checks.Failure as error:
            stage = {'status': 'LOGIN', 'search': 'SEARCH'}.get(action)
            detail = checks.kxo_detail(os.environ.get('BOOKS_BROWSER_SOURCE'), stage, error.code,
                                       getattr(error, 'kxo_detail', None))
            if not detail or os.environ.get('BOOKS_READ_ONLY') != 'true':
                raise
            owner.send(stream, {'ok': False, 'code': error.code, 'kxo_stage': stage, 'kxo_detail': detail})
            return
    owner.send(stream, {'ok': True, 'result': result})


def kxo_route(route):
    request = route.request
    parts = urlsplit(request.url)
    if (parts.scheme == 'https' and parts.netloc == 'kxo.moe' and parts.path != '/getdownurl.php'
            and request.resource_type not in ('image', 'media')):
        route.continue_()
    else:
        route.abort()


def prepare_kxo_desktop(context):
    from playwright.sync_api import Error

    blank = ('about:blank', 'chrome://newtab/', 'chrome://new-tab-page/')
    pages = context.pages or [context.new_page()]
    occupied = [page for page in pages if page.url not in blank]
    page = occupied[0] if occupied else pages[0]
    require(page.evaluate('6 * 7') == 42)
    try:
        if len(pages) > 1 and len(occupied) <= 1:
            page.bring_to_front()
        if not occupied and page.url in blank:
            page.goto(manga.ORIGIN + '/my.php', wait_until='domcontentloaded', timeout=5000)
    except Error:
        print('KXO_MANUAL_NAVIGATION_REQUIRED', flush=True)


def kxo_pump(context):
    pages = context.pages
    require(pages)
    pages[0].wait_for_timeout(50)


def kxo_socket(path, context, gate):
    with socket.socket(socket.AF_UNIX) as listener:
        listener.bind(str(path))
        bound = path.lstat()
        try:
            path.chmod(0o600)
            listener.listen(1)
            while True:
                kxo_pump(context)
                if not select.select([listener], [], [], 0)[0]:
                    continue
                connection, _ = listener.accept()
                with connection:
                    connection.settimeout(15)
                    packet = bytearray()
                    deadline = time.monotonic() + 15
                    try:
                        while b'\n' not in packet and len(packet) <= 8192 and time.monotonic() < deadline:
                            if not select.select([connection], [], [], 0)[0]:
                                kxo_pump(context)
                                continue
                            chunk = connection.recv(8193 - len(packet))
                            if not chunk:
                                break
                            packet.extend(chunk)
                        if not packet.endswith(b'\n') or packet.count(b'\n') != 1 or len(packet) > 8192:
                            continue
                        stream = io.BytesIO(packet)
                        owner.respond(stream, lambda channel: kxo_dispatch(channel, context, gate=gate))
                        connection.sendall(stream.getvalue()[len(packet):])
                    except OSError:
                        gate.pause()
        finally:
            if os.path.lexists(path) and os.path.samestat(bound, path.lstat()):
                path.unlink()


def serve(source, *, control=None):
    if source == 'KXO':
        require(control is not None and callable(control.bind) and callable(control.snapshot))
    from playwright.sync_api import sync_playwright
    if source == 'KXO':
        with handoff(source) as profile, display(), sync_playwright() as engine:
            with engine.chromium.launch_persistent_context(str(profile), headless=False, chromium_sandbox=True,
                    proxy={'server': 'http://books-egress:3128'}, accept_downloads=False,
                    service_workers='block', timeout=15000) as context:
                context.route('**/*', kxo_route)
                prepare_kxo_desktop(context)
                gate = KxoGate(control.snapshot)
                with control.bind(os.environ['DISPLAY'], gate.begin, gate.complete, gate.pause):
                    try:
                        kxo_socket(endpoint(source), context, gate)
                    finally:
                        gate.pause()
    else:
        with handoff(source) as profile, display(), sync_playwright() as engine:
            with engine.chromium.launch_persistent_context(str(profile), headless=False, chromium_sandbox=True,
                    proxy={'server': 'http://books-egress:3128'},
                    accept_downloads=False, service_workers='block', timeout=15000) as context:
                owner.serve(context)


def smoke(source):
    from playwright.sync_api import sync_playwright
    require(set(os.listdir('/sys/class/net')) == {'lo'})
    with tempfile.TemporaryDirectory() as profile, display(), \
            sync_playwright() as engine:
        with engine.chromium.launch_persistent_context(profile, headless=False, chromium_sandbox=True,
                accept_downloads=False, service_workers='block', timeout=15000) as context:
            page = context.new_page()
            page.set_content('<title>offline</title><p>42</p>')
            require(page.evaluate('Number(document.body.innerText)') == 42)
            if source in ('KXO', 'ZLIBRARY'):
                page.goto('chrome://sandbox/', timeout=5000)
                require('adequately sandboxed' in page.evaluate('document.body.innerText'))
            print('BROWSER_SANDBOX_OK', source, context.browser.version, flush=True)


def stop(signum, frame):
    raise SystemExit(0)


def probe(source):
    require(source in ('KXO', 'ZLIBRARY'))
    stage = 'LOGIN'
    status = None
    detail = None
    try:
        result = request(source, 'status')
        if not (result is True if source == 'ZLIBRARY' else isinstance(result, dict) and result.get('available') is True):
            raise checks.Failure('LOGIN_UNKNOWN')
        print('BROWSER_LOGIN_OK', source, flush=True)
        if source == 'KXO':
            return
        stage = 'SEARCH'
        catalog = request(source, 'search', '三体')
        if not isinstance(catalog, list):
            raise checks.Failure('SEARCH_PARSE')
        elif not catalog:
            raise checks.Failure('SEARCH_EMPTY')
        elif not all(isinstance(book, list) and len(book) == 3 and book[0]
                     and isinstance(book[2], list) and book[2] for book in catalog):
            raise checks.Failure('SEARCH_PARSE')
        print('BROWSER_SEARCH_OK', source, flush=True)
        return
    except checks.Failure as error:
        code = error.code
        detail = checks.kxo_detail(source, stage, code, getattr(error, 'kxo_detail', None))
        if source == 'ZLIBRARY':
            status = error.status
    except (socket.timeout, TimeoutError):
        code = 'IPC_TIMEOUT'
    except Exception:
        code = 'IPC_FAILED'
    print('BROWSER_PROBE_FAILED', stage, code, *(() if status is None else (status,)), flush=True)
    if detail:
        print('KXO_LOGIN_REJECTED', stage, detail, flush=True)
    raise SystemExit(1)


def main():
    os.umask(0o077)
    source = os.environ['BOOKS_BROWSER_SOURCE']
    command, = sys.argv[1:]
    if command == 'health':
        require(request(source, 'health') is True)
        return
    if command == 'status':
        probe(source)
        return
    signal.signal(signal.SIGTERM, stop)
    Path('/tmp/home').mkdir(mode=0o700, exist_ok=True)
    runtime_check()
    if command == 'smoke':
        smoke(source)
        if source == 'KXO':
            from .manual_control import check_tools
            with display():
                check_tools()
    elif command == 'preflight':
        with handoff(source):
            print('HANDOFF_READY', source)
    elif command == 'serve':
        if source == 'KXO':
            from .maintenance_control import MaintenanceControl
            serve(source, control=MaintenanceControl())
        else:
            serve(source)
    else:
        raise ValueError('unknown command')


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        raise SystemExit('BROWSER_RUNTIME_UNAVAILABLE ' + type(error).__name__) from None
