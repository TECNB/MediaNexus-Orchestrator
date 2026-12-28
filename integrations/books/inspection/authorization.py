import fcntl
import http.client
import json
import os
import re
import stat
import tempfile
from contextlib import contextmanager
from pathlib import Path
from time import time

from .epub import require


class Denied(Exception):
    pass


class Reauthorize(Exception):
    pass


def private_root():
    root = Path(os.environ['BOOKS_AUTH_ROOT'])
    info = root.lstat()
    require(root.is_absolute() and root.resolve() == root and stat.S_ISDIR(info.st_mode)
            and info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o700)
    return root


def check_file(stream):
    info = os.fstat(stream.fileno())
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == os.geteuid()
            and stat.S_IMODE(info.st_mode) == 0o600)


@contextmanager
def locked(name):
    descriptor = os.open(private_root() / name, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, 'r+') as stream:
        check_file(stream)
        fcntl.flock(stream, fcntl.LOCK_EX)
        yield


def read(name):
    descriptor = os.open(private_root() / name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(descriptor, 'rb') as stream:
        check_file(stream)
        content = stream.read(32769)
        require(len(content) <= 32768)
        return json.loads(content)


def store(name, data):
    root = private_root()
    with tempfile.NamedTemporaryFile(dir=root, mode='w', delete=False) as stream:
        temporary = Path(stream.name)
        try:
            json.dump(data, stream, allow_nan=False)
            stream.flush()
            os.fsync(stream.fileno())
            os.replace(temporary, root / name)
        finally:
            temporary.unlink(missing_ok=True)
    directory = os.open(root, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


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


def token(value):
    require(isinstance(value, str) and re.fullmatch('[A-Za-z0-9_.-]{1,8192}', value))
    return value


def access(address, port, rejected=None, maintenance=False):
    with locked('rotation.lock'):
        pair = read('grimmory.json')
        now = int(time())
        if pair.get('pending') or type(pair.get('refreshUntil')) is not int or now >= pair['refreshUntil']:
            raise Reauthorize()
        current = token(pair['accessToken'])
        require(type(pair['accessUntil']) is int)
        if maintenance and now + 7 * 86400 < pair['refreshUntil']:
            return
        if not maintenance and now + 600 < pair['accessUntil'] and current != rejected:
            return current
        require(now >= pair['refreshAfter'])
        previous = token(pair['refreshToken'])
        store('grimmory.json', {'pending': True})
        try:
            result = exchange(address, port, 'POST', '/api/v1/auth/refresh',
                              {'Content-Type': 'application/json', 'Accept': 'application/json'}, 200,
                              json.dumps({'refreshToken': previous}).encode())
            updated = token(result['accessToken'])
            successor = token(result['refreshToken'])
            require(updated != current and successor != previous and updated != successor
                    and type(result['expires']) is int and 600 < result['expires'] <= 7200)
            store('grimmory.json', dict(accessToken=updated, refreshToken=successor,
                                         accessUntil=now + result['expires'], refreshAfter=int(time()) + 120,
                                         refreshUntil=now + 30 * 86400))
            return updated
        except Exception:
            raise Reauthorize() from None


class Session:
    def __init__(self, name, address, port):
        self.name = name
        self.address = address
        self.port = port
        self.verified = None
        self.recovered = False

    def request(self, method, endpoint, expected):
        komga = self.name == 'KOMGA'
        credential = read('komga.json')['key'] if komga else access(self.address, self.port)
        while True:
            require(isinstance(credential, str) and re.fullmatch('[!-~]{1,8192}', credential))
            headers = {'Accept': 'application/json'}
            if komga:
                headers['X-API-Key'] = credential
            else:
                headers['Authorization'] = 'Bearer ' + credential
            try:
                if self.verified != credential:
                    identity = '/api/v2/users/me' if komga else '/api/v1/users/me'
                    user = exchange(self.address, self.port, 'GET', identity, headers, 200)
                    expected_id = os.environ[f'BOOKS_{self.name}_USER_ID']
                    require(expected_id and type(user['id']) is (str if komga else int)
                            and str(user['id']) == expected_id)
                    self.verified = credential
                if komga and method == 'GET' and re.fullmatch(r'/api/v1/books/[A-Za-z0-9_-]{1,80}/pages/1', endpoint):
                    headers['Accept'] = 'image/*'
                return exchange(self.address, self.port, method, endpoint, headers, expected)
            except Denied as error:
                if komga or method != 'GET' or error.args != (401,) or self.recovered:
                    raise
                self.recovered = True
                credential = access(self.address, self.port, rejected=credential)
