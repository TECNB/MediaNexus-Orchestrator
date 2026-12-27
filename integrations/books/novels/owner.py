import fcntl
import json
import os
import re
import shutil
import socket
import stat
import tempfile
from contextlib import contextmanager
from pathlib import Path

from . import browser
from ..browser_runtime import checks


OFFLINE = '暂时无法连接 Z-Library 专属浏览器，请稍后再试。'
LIMIT = 512 * 1024 * 1024


def socket_path():
    directory = Path(os.environ.get('BOOKS_ZLIBRARY_SOCKET_DIR', ''))
    if (not directory.is_absolute() or directory.resolve() != directory or not directory.is_dir()
            or directory.stat().st_uid != os.geteuid() or directory.stat().st_mode & 0o077):
        raise browser.Unavailable(OFFLINE)
    return directory / 'zlibrary.sock'


def send(stream, value):
    stream.write(json.dumps(value, ensure_ascii=False).encode() + b'\n')
    stream.flush()


def read(stream, limit=8192):
    line = stream.readline(limit + 1)
    if len(line) > limit or not line.endswith(b'\n'):
        raise browser.Unavailable(OFFLINE)
    return json.loads(line)


class OwnerClient:
    @contextmanager
    def connect(self):
        try:
            path = socket_path()
            info = path.lstat()
            if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
                raise browser.Unavailable(OFFLINE)
            with socket.socket(socket.AF_UNIX) as connection:
                connection.settimeout(170)
                connection.connect(str(path))
                with connection.makefile('rwb') as stream:
                    yield stream
        except (OSError, ValueError, KeyError):
            raise browser.Unavailable(OFFLINE) from None

    def call(self, action, value=None):
        with self.connect() as stream:
            send(stream, [action, value])
            reply = read(stream, 14 * 1024 * 1024)
            if isinstance(reply, dict) and reply.get('ok') is False:
                raise browser.LibraryUnavailable(checks.Failure(reply.get('code'), reply.get('status')))
            if not isinstance(reply, dict) or reply.get('ok') is not True:
                raise browser.Unavailable(OFFLINE)
            if action == 'search' and isinstance(reply.get('result'), list):
                return reply['result']
            if action in ('status', 'verify') and reply.get('result') is True:
                return True
            raise browser.Unavailable(OFFLINE)

    def download(self, selection, destination, register):
        with self.connect() as stream:
            send(stream, ['download', selection])
            if read(stream) != {'ready': True}:
                raise browser.Unavailable(OFFLINE)
            register()
            send(stream, {'proceed': True})
            size = read(stream).get('size')
            if type(size) is not int or not 0 < size <= LIMIT:
                raise browser.Unavailable(OFFLINE)
            with destination.open('xb') as output:
                while size:
                    chunk = stream.read(min(size, 65536))
                    if not chunk:
                        raise browser.Unavailable(OFFLINE)
                    size -= output.write(chunk)


def dispatch(context, stream):
    action, value = read(stream)
    if os.environ.get('BOOKS_READ_ONLY', 'false') != 'false' and action not in ('health', 'status', 'search'):
        raise ValueError('只读浏览器拒绝此操作')
    if action == 'health' and value is None:
        with browser.private_page(context, browser.ZLIB) as page:
            result = page.evaluate('6 * 7') == 42
    elif action == 'status' and value is None:
        with browser.private_page(context, browser.ZLIB) as page:
            result = browser.check_library(page)
    elif action == 'search' and isinstance(value, str) and re.fullmatch(r'[^/\\\x00-\x1f]{1,100}', value) and value.strip() not in ('', '.', '..'):
        with browser.private_page(context, browser.ZLIB) as page:
            result = browser.z_books(page, value)
    elif (action in ('verify', 'download') and isinstance(value, list) and len(value) == 4
          and all(isinstance(field, str) and len(field) <= 160 for field in value)
          and re.fullmatch('/book/[0-9]+/[a-zA-Z0-9]+', value[0]) and value[1] and value[3]):
        with browser.private_page(context, browser.ZLIB) as page:
            if action == 'download':
                transfer(page, value, stream)
                return
            browser.verify_edition(page, value)
            result = True
    else:
        raise ValueError('请求无效')
    send(stream, {'ok': True, 'result': result})


def transfer(page, selection, stream):
    def confirm():
        send(stream, {'ready': True})
        if read(stream) != {'proceed': True}:
            raise ValueError('未确认任务')

    with tempfile.TemporaryDirectory() as directory:
        target = Path(directory) / 'book.epub'
        browser.acquire(page, browser.ZLIB, selection, target, confirm)
        size = target.stat().st_size
        if not 0 < size <= LIMIT:
            raise ValueError('文件大小超出范围')
        with target.open('rb') as data:
            send(stream, {'size': size})
            shutil.copyfileobj(data, stream, 65536)


def serve(context):
    serve_socket(socket_path(), lambda stream: dispatch(context, stream))


def respond(stream, handler):
    try:
        handler(stream)
    except Exception as error:
        if os.environ.get('BOOKS_READ_ONLY') != 'true':
            raise
        failure = error if isinstance(error, checks.Failure) else checks.Failure('OWNER_FAILED')
        reply = {'ok': False, 'code': failure.code}
        if failure.status is not None:
            reply['status'] = failure.status
        send(stream, reply)


def serve_socket(path, handler):
    with socket.socket(socket.AF_UNIX) as listener:
        listener.bind(str(path))
        bound = path.lstat()
        try:
            path.chmod(0o600)
            listener.listen(1)
            listener.settimeout(0.5)
            while True:
                try:
                    connection, _ = listener.accept()
                except socket.timeout:
                    continue
                with connection:
                    connection.settimeout(15)
                    try:
                        with connection.makefile('rwb') as stream:
                            respond(stream, handler)
                    except Exception:
                        print('BROWSER_REQUEST_FAILED IPC_FAILED', flush=True)
                        continue
        finally:
            if os.path.lexists(path) and os.path.samestat(bound, path.lstat()):
                path.unlink()


def main():
    profile = Path(os.environ.get('BOOKS_ZLIBRARY_OWNER_PROFILE', ''))
    if (not profile.is_absolute() or profile.resolve() != profile or not profile.is_dir()
            or os.environ.get('BOOKS_ZLIBRARY_SINGLE_OWNER') != '1' or not os.environ.get('DISPLAY')):
        raise browser.Unavailable(OFFLINE)
    path = socket_path()
    with (path.parent / 'owner.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if os.path.lexists(path) or any(os.path.lexists(profile / name) for name in ('SingletonLock', 'SingletonSocket', 'SingletonCookie')):
            raise browser.Unavailable(OFFLINE)
        from playwright.sync_api import sync_playwright
        with sync_playwright() as playwright:
            context = playwright.chromium.launch_persistent_context(
                str(profile), headless=False, accept_downloads=True, service_workers='block', chromium_sandbox=True)
            serve(context)


if __name__ == '__main__':
    try:
        main()
    except Exception:
        raise SystemExit(OFFLINE) from None
