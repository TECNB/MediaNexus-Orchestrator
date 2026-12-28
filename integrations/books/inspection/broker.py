import hashlib
import json
import math
import os
import re
import signal
import socket
import socketserver
import stat
import sys
import time
from pathlib import Path

from . import authorization, refresh, shelf
from .epub import digest, require


def verified_size(root, relative, expected):
    directory = os.open(root, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        for folder in relative.parts[:-1]:
            child = os.open(folder, os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=directory)
            os.close(directory)
            directory = child
        descriptor = os.open(relative.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
        with os.fdopen(descriptor, 'rb') as stream:
            info = os.fstat(descriptor)
            require(stat.S_ISREG(info.st_mode) and info.st_size > 0)
            checksum = hashlib.sha256()
            for chunk in iter(lambda: stream.read(1024**2), b''):
                checksum.update(chunk)
            require(checksum.hexdigest() == expected)
            return info.st_size
    finally:
        os.close(directory)


def resolve(key):
    require(re.fullmatch('[0-9a-f]{64}', key))
    queue = shelf.directory('BOOKS_REFRESH_ROOT')
    roots = {'manga': shelf.directory('BOOKS_MANGA_ROOT'), 'novels': shelf.directory('BOOKS_NOVEL_ROOT')}
    locations = [queue, *roots.values(), authorization.private_root()]
    for index, location in enumerate(locations):
        for other in locations[:index]:
            require(not location.is_relative_to(other) and not other.is_relative_to(location))
    descriptor = os.open(queue / (key + '.attempt.json'), os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(descriptor, 'rb') as stream:
        require(stat.S_ISREG(os.fstat(descriptor).st_mode))
        data = stream.read(8193)
        require(len(data) <= 8192)
        record = json.loads(data)
    fields = {'library', 'relativePath', 'publication', 'sha256', 'binding', 'nextScanAt'}
    if record.get('verifyFirstPage') is True:
        require(record['library'] == 'manga')
        fields.add('verifyFirstPage')
    require(set(record) == fields
            and digest(json.dumps(record, sort_keys=True)) == key
            and re.fullmatch('[0-9a-f]{32}', record['publication'])
            and re.fullmatch('[0-9a-f]{64}', record['sha256']))
    target = record['library']
    root = roots[target]
    relative = Path(record['relativePath'])
    pattern = r'KXO-[1-9][0-9]*-[0-9]{12}\.epub' if target == 'manga' else r'[a-f0-9]{64}\.epub'
    require(not relative.is_absolute() and '..' not in relative.parts
            and str(relative) == record['relativePath'] and '\\' not in str(relative)
            and str(relative).isprintable() and re.fullmatch(pattern, relative.name))
    size = verified_size(root, relative, record['sha256'])
    adapter = {'manga': refresh.Komga, 'novels': refresh.Grimmory}[target]
    if record.get('verifyFirstPage'):
        adapter = refresh.ReadableKomga
    library = adapter(target, relative, size)
    require(library.binding == record['binding'])
    deadline = record['nextScanAt']
    require(type(deadline) in (int, float) and math.isfinite(deadline) and deadline >= 0)
    address = refresh.service_address(library.name, library.host)
    library.session = authorization.Session(library.name, address, library.port)
    return library, deadline


def confirm(key):
    library, deadline = resolve(key)
    with authorization.locked(library.name + '.lock'):
        library.verify()
        if library.indexed():
            return True
        cooldown = library.name + '.scan'
        try:
            deadline = max(deadline, authorization.read(cooldown))
        except FileNotFoundError:
            pass
        now = time.time()
        if now >= deadline and os.environ.get(f'BOOKS_{library.name}_ALLOW_SCAN') == 'true':
            authorization.store(cooldown, now + 60)
            library.scan()
    for delay in (0.25, 0.75, 1.5):
        time.sleep(delay)
        if library.indexed():
            return True
    return False


class Confirmation(socketserver.StreamRequestHandler):
    timeout = 3

    def handle(self):
        try:
            key = self.rfile.read(65).decode('ascii')
            result = b'1' if confirm(key) else b'0'
        except authorization.Reauthorize:
            print('SHELF_REAUTHORIZE', file=sys.stderr)
            result = b'0'
        except authorization.Denied:
            print('SHELF_DENIED', file=sys.stderr)
            result = b'0'
        except Exception:
            result = b'0'
        self.wfile.write(result)


def maintain():
    name, host, port = refresh.SERVICES['novels']
    authorization.access(refresh.service_address(name, host), port, maintenance=True)
    authorization.store('maintenance.json', {'ok': True, 'at': int(time.time())})
    print('SHELF_MAINTENANCE_OK', flush=True)


class IdleServer(socketserver.UnixStreamServer):
    next_check = 0
    ready = False

    def service_actions(self):
        if time.monotonic() < self.next_check:
            return
        self.next_check = time.monotonic() + 86400
        try:
            maintain()
            self.ready = True
        except Exception as error:
            self.ready = False
            print('SHELF_MAINTENANCE_FAILED', type(error).__name__, file=sys.stderr)
            authorization.store('maintenance.json', {'ok': False, 'at': int(time.time())})


def verify():
    for target, adapter in [('manga', refresh.Komga), ('novels', refresh.Grimmory)]:
        name, host, port = refresh.SERVICES[target]
        binding = authorization.read(name.lower() + '.binding.json')
        require(str(binding['userId']) == os.environ[f'BOOKS_{name}_USER_ID']
                and str(binding['libraryId']) == os.environ[f'BOOKS_{name}_LIBRARY_ID']
                and binding['root'] == os.environ[f'BOOKS_{name}_LIBRARY_ROOT'])
        root = shelf.directory('BOOKS_MANGA_ROOT' if target == 'manga' else 'BOOKS_NOVEL_ROOT')
        require(os.statvfs(root).f_flag & os.ST_RDONLY)
        sample = next(file for file in root.rglob('*.epub') if file.is_file() and file.resolve() == file)
        with sample.open('rb') as stream:
            require(stream.read(2) == b'PK')
        library = adapter(target, sample.relative_to(root), sample.stat().st_size)
        library.session = authorization.Session(name, refresh.service_address(name, host), port)
        library.verify()
        require(library.indexed())
        print('SHELF_IDENTITY_LIBRARY_SAMPLE_OK', name, flush=True)


def stop(signum, frame):
    raise SystemExit(0)


def main(action):
    authorization.private_root()
    if action == 'maintain':
        return maintain()
    if action == 'verify':
        return verify()
    if action == 'health':
        state = authorization.read('maintenance.json')
        require(state['ok'] is True and 0 <= time.time() - state['at'] < 90000)
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(3)
            client.connect(refresh.SOCKET)
            client.shutdown(socket.SHUT_WR)
            require(client.recv(1) == b'0')
        return
    require(action == 'serve')
    parent = Path(refresh.SOCKET).parent
    info = parent.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o750)
    os.umask(0o117)
    signal.signal(signal.SIGTERM, stop)
    with IdleServer(refresh.SOCKET, Confirmation) as server:
        try:
            server.service_actions()
            require(server.ready)
            Path('/run/books-shelf/ready').touch(exist_ok=False)
            server.serve_forever()
        finally:
            Path('/run/books-shelf/ready').unlink(missing_ok=True)
            Path(refresh.SOCKET).unlink(missing_ok=True)


if __name__ == '__main__':
    try:
        main(sys.argv[1])
    except Exception as error:
        sys.exit('SHELF_AUTH_UNAVAILABLE ' + type(error).__name__)
