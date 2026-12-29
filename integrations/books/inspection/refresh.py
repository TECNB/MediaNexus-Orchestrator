import fcntl
import http.client
import ipaddress
import json
import os
import re
import socket
import stat
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path, PurePosixPath

from .epub import require


SERVICES = {'manga': ('KOMGA', 'oracle-komga', 25600), 'novels': ('GRIMMORY', 'oracle-grimmory', 6060)}
PRIVATE = tuple(map(ipaddress.ip_network, ('127.0.0.0/8', '10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')))


class Denied(Exception):
    pass


class Reauthorize(Exception):
    pass


def auth_root():
    root = Path(os.environ['BOOKS_AUTH_ROOT'])
    require(root.is_absolute() and root.resolve() == root and root.is_dir())
    return root


def state_root():
    root = Path(os.environ['BOOKS_REFRESH_ROOT'])
    require(root.is_absolute() and root.resolve() == root and root.is_dir())
    return root


def read_json(root, name):
    descriptor = os.open(root / name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(descriptor, 'rb') as stream:
        info = os.fstat(stream.fileno())
        require(stat.S_ISREG(info.st_mode))
        content = stream.read(32769)
        require(len(content) <= 32768)
        return json.loads(content)


def read_auth(name):
    return read_json(auth_root(), name)


def read_state(name):
    return read_json(state_root(), name)


def store_state(name, data):
    root = state_root()
    with tempfile.NamedTemporaryFile(dir=root, mode='w', delete=False) as stream:
        temporary = Path(stream.name)
        try:
            json.dump(data, stream, allow_nan=False)
            stream.flush()
            os.fsync(stream.fileno())
            os.replace(temporary, root / name)
        finally:
            temporary.unlink(missing_ok=True)


@contextmanager
def state_lock(name):
    descriptor = os.open(state_root() / name, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, 'r+') as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        yield


def service_address(name, host):
    configured = os.environ.get(f'BOOKS_{name}_HOST', host)
    if configured == '127.0.0.1':
        return configured
    require(configured == host)
    address = socket.gethostbyname(host)
    require(any(ipaddress.ip_address(address) in network for network in PRIVATE))
    return address


def readable_page(response):
    content_type = response.getheader('Content-Type', '').split(';')[0].lower()
    limit = 32 * 1024**2
    data = response.read(limit + 1)
    require(32 <= len(data) <= limit)
    if content_type == 'image/jpeg':
        return data.startswith(b'\xff\xd8\xff') and data.endswith(b'\xff\xd9')
    if content_type == 'image/png':
        return data.startswith(b'\x89PNG\r\n\x1a\n') and data.endswith(b'IEND\xaeB`\x82')
    if content_type == 'image/webp':
        return data.startswith(b'RIFF') and data[8:12] == b'WEBP' and int.from_bytes(data[4:8], 'little') == len(data) - 8
    return False


def exchange(address, port, method, endpoint, headers, expected, body=None):
    connection = http.client.HTTPConnection(address, port, timeout=5)
    try:
        connection.request(method, endpoint, headers=headers, body=body)
        response = connection.getresponse()
        if response.status in (401, 403):
            raise Denied(response.status)
        require(response.status == expected)
        if expected == 200:
            if headers.get('Accept') == 'image/*':
                return readable_page(response)
            limit = 32768 if body else 16 * 1024**2
            data = response.read(limit + 1)
            require(len(data) <= limit)
            return json.loads(data)
    finally:
        connection.close()


def _token(value):
    require(isinstance(value, str) and re.fullmatch('[A-Za-z0-9_.-]{1,8192}', value))
    return value


def grimmory_access(address, port, rejected=None):
    with state_lock('grimmory-rotation.lock'):
        pair = None
        for reader in (lambda: read_state('grimmory-token.json'), lambda: read_auth('grimmory.json')):
            try:
                candidate = reader()
            except FileNotFoundError:
                continue
            if pair is None or candidate.get('refreshUntil', 0) > pair.get('refreshUntil', 0):
                pair = candidate
        if not pair or pair.get('pending') or type(pair.get('refreshUntil')) is not int:
            raise Reauthorize()
        now = int(time.time())
        if now >= pair['refreshUntil']:
            raise Reauthorize()
        current = _token(pair['accessToken'])
        require(type(pair['accessUntil']) is int)
        if now + 600 < pair['accessUntil'] and current != rejected:
            return current
        require(now >= pair.get('refreshAfter', 0))
        previous = _token(pair['refreshToken'])
        try:
            result = exchange(address, port, 'POST', '/api/v1/auth/refresh',
                              {'Content-Type': 'application/json', 'Accept': 'application/json'}, 200,
                              json.dumps({'refreshToken': previous}).encode())
            updated = _token(result['accessToken'])
            successor = _token(result['refreshToken'])
            require(updated != current and successor != previous and updated != successor
                    and type(result['expires']) is int and 600 < result['expires'] <= 7200)
            store_state('grimmory-token.json', dict(accessToken=updated, refreshToken=successor,
                                                    accessUntil=now + result['expires'], refreshAfter=int(time.time()) + 120,
                                                    refreshUntil=now + 30 * 86400))
            return updated
        except Exception:
            raise Reauthorize() from None


class Session:
    def __init__(self, name, address, port):
        self.name = name
        self.address = address
        self.port = port
        self.recovered = False

    def request(self, method, endpoint, expected):
        komga = self.name == 'KOMGA'
        credential = read_auth('komga.json')['key'] if komga else grimmory_access(self.address, self.port)
        while True:
            require(isinstance(credential, str) and re.fullmatch('[!-~]{1,8192}', credential))
            headers = {'Accept': 'application/json'}
            if komga:
                headers['X-API-Key'] = credential
            else:
                headers['Authorization'] = 'Bearer ' + credential
            if komga and method == 'GET' and re.fullmatch(r'/api/v1/books/[A-Za-z0-9_-]{1,80}/pages/1', endpoint):
                headers['Accept'] = 'image/*'
            try:
                return exchange(self.address, self.port, method, endpoint, headers, expected)
            except Denied as error:
                if komga or method != 'GET' or error.args != (401,) or self.recovered:
                    raise
                self.recovered = True
                credential = grimmory_access(self.address, self.port, rejected=credential)


class Library:
    def __init__(self, target, relative, size):
        name, host, self.port = SERVICES[target]
        self.name = name
        self.identifier = os.environ[f'BOOKS_{name}_LIBRARY_ID']
        require(re.fullmatch('[A-Za-z0-9_-]{1,80}' if name == 'KOMGA' else '[1-9][0-9]{0,17}', self.identifier))
        self.endpoint = '/api/v1/libraries/' + self.identifier
        root = os.environ[f'BOOKS_{name}_LIBRARY_ROOT']
        self.root = PurePosixPath(root)
        require(self.root.is_absolute() and root != '/' and root == str(self.root)
                and '..' not in self.root.parts and not root.startswith('//'))
        require(not relative.is_absolute() and '..' not in relative.parts)
        self.path = self.root / relative
        self.size = size
        self.binding = [name, self.identifier, str(self.root)]
        self.host = host
        self.session = None

    def request(self, method, endpoint, expected=200):
        return self.session.request(method, endpoint, expected)


class Komga(Library):
    def verify(self):
        library = self.request('GET', self.endpoint)
        require(library['id'] == self.identifier and library['root'] == str(self.root)
                and library['unavailable'] is False and library['scanEpub'] is True)

    def scan(self):
        self.request('POST', self.endpoint + '/scan', 202)

    def indexed_book(self):
        page = self.request('GET', '/api/v1/books?library_id=' + self.identifier + '&unpaged=true')
        books = page['content']
        require(isinstance(books, list))
        matches = [book for book in books if book['libraryId'] == self.identifier and book['url'] == str(self.path)
                   and book['deleted'] is False]
        if len(matches) == 1 and matches[0]['sizeBytes'] == self.size and matches[0]['media']['status'] == 'READY':
            return matches[0]
        return None

    def indexed(self):
        return self.indexed_book() is not None


class ReadableKomga(Komga):
    def indexed_book(self):
        book = super().indexed_book()
        if not book:
            return None
        identifier = book['id']
        require(isinstance(identifier, str) and re.fullmatch('[A-Za-z0-9_-]{1,80}', identifier))
        return book if self.request('GET', f'/api/v1/books/{identifier}/pages/1') is True else None


class Grimmory(Library):
    def verify(self):
        library = self.request('GET', self.endpoint)
        require(type(library['id']) is int and library['id'] == int(self.identifier))
        if os.environ.get('BOOKS_GRIMMORY_ALLOW_SCAN', 'true') == 'true':
            require(isinstance(library['paths'], list) and len(library['paths']) == 1)
        path, = [entry for entry in library['paths'] if entry['path'] == str(self.root)]
        self.path_id = path['id']
        require(type(self.path_id) is int and self.path_id > 0 and path.get('libraryId', library['id']) == library['id'])

    def scan(self):
        self.request('PUT', self.endpoint + '/refresh', 204)

    def indexed(self):
        books = self.request('GET', self.endpoint + '/book')
        require(isinstance(books, list))
        matches = []
        for book in books:
            if (book.get('libraryId') != int(self.identifier)
                    or (book.get('libraryPath') or {}).get('id') != self.path_id):
                continue
            primary = book.get('primaryFile') or {}
            if (primary.get('filePath') == str(self.path) and primary.get('fileName') == self.path.name
                    and primary.get('bookType') == 'EPUB'):
                matches.append(book)
        return len(matches) == 1


def confirm(target, relative, size, *, verify_first_page=False, sync_suwayomi=False):
    adapter = ReadableKomga if (target == 'manga' and verify_first_page) else (Komga if target == 'manga' else Grimmory)
    library = adapter(target, relative, size)
    address = service_address(library.name, library.host)
    library.session = Session(library.name, address, library.port)
    indexed_book = None
    with state_lock(library.name + '.lock'):
        library.verify()
        if target == 'manga':
            indexed_book = library.indexed_book()
            visible = indexed_book is not None
        else:
            visible = library.indexed()
        if not visible:
            cooldown = library.name + '.scan.json'
            deadline = 0
            try:
                deadline = read_state(cooldown)
            except FileNotFoundError:
                pass
            now = time.time()
            if now >= deadline and os.environ.get(f'BOOKS_{library.name}_ALLOW_SCAN', 'true') == 'true':
                store_state(cooldown, now + 60)
                library.scan()
    if not visible:
        for delay in (0.25, 0.75, 1.5):
            time.sleep(delay)
            if target == 'manga':
                indexed_book = library.indexed_book()
                visible = indexed_book is not None
            else:
                visible = library.indexed()
            if visible:
                break
    if not visible:
        return False
    if target == 'manga' and sync_suwayomi and (auth_root() / 'suwayomi.json').is_file():
        from . import suwayomi
        suwayomi.synchronize(indexed_book, suwayomi.Client())
    return True
