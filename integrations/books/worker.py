import fcntl
import hashlib
import hmac
import importlib
import ipaddress
import json
import os
import re
import signal
import socket
import socketserver
import stat
import tempfile
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path


ACTIONS = {
    'manga': {'status', 'search', 'cover', 'volumes', 'validate', 'download', 'receipt', 'redownloadStatus', 'redownload'},
    'novels': {'status', 'search', 'cover', 'validate', 'download', 'receipt'},
    'quark': {'status', 'browse', 'validate', 'download', 'receipt'},
    'inspection': {'status', 'detail', 'inspect', 'publish', 'refresh', 'receipt'},
}
SOURCES = {'KXO': 'manga', 'ZLIBRARY': 'novels', 'LIGHT_NOVEL': 'novels', 'QUARK': 'quark'}
IDENTIFIERS = {'manga': r'KXO:[1-9][0-9]{0,11}:[1-9][0-9]{0,11}', 'novels': r'nov_[a-f0-9]{32}',
               'quark': r'[a-f0-9]{64}'}
NETWORKS = tuple(map(ipaddress.ip_network, ('127.0.0.0/8', '10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')))
MODULE_ENV = {
    'manga': {'BOOKS_MANGA_ROOT', 'BOOKS_KXO_SOCKET_DIR', 'BOOKS_KXO_MANUAL_INGEST'},
    'novels': {'BOOKS_NOVELS_PROFILE_ROOT', 'BOOKS_NOVELS_ASSET_HOSTS', 'BOOKS_ZLIBRARY_SOCKET_DIR'},
    'quark': {'MEDIANEXUS_SMARTSTRM_USERNAME', 'MEDIANEXUS_SMARTSTRM_PASSWORD', 'BOOKS_QUARK_STATE_ROOT', 'BOOKS_NOVEL_ROOT', 'BOOKS_SMARTSTRM_HOST'},
    'inspection': {'BOOKS_MANGA_ROOT', 'BOOKS_NOVEL_ROOT', 'BOOKS_EVIDENCE_ROOT', 'BOOKS_REFRESH_ROOT', 'BOOKS_KXO_MANUAL_INGEST',
                   'BOOKS_KOMGA_HOST', 'BOOKS_KOMGA_LIBRARY_ID', 'BOOKS_KOMGA_LIBRARY_ROOT',
                   'BOOKS_GRIMMORY_HOST', 'BOOKS_GRIMMORY_LIBRARY_ID', 'BOOKS_GRIMMORY_LIBRARY_ROOT'},
}


def isolate_environment(module):
    allowed = MODULE_ENV[module] | {'BOOKS_STAGING_ROOT', 'BOOKS_READ_ONLY'}
    for key in tuple(os.environ):
        if key.startswith(('BOOKS_', 'MEDIANEXUS_SMARTSTRM_', 'KXO_')) and key not in allowed:
            os.environ.pop(key)


def require(condition):
    if not condition:
        raise ValueError('书库请求无效')


def directory(key):
    root = Path(os.environ[key])
    require(root.is_absolute() and root.resolve(strict=True) == root and root.is_dir())
    return root


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


def check_selection(adapter, module, payload):
    require(set(payload) == {'source', 'itemIds', 'replaceExisting'} and type(payload['replaceExisting']) is bool)
    source, items = payload['source'], payload['itemIds']
    require(SOURCES[source] == module and isinstance(items, list) and 0 < len(items) <= 200)
    require(len(set(items)) == len(items) and all(re.fullmatch(IDENTIFIERS[module], item) for item in items))
    if module == 'novels':
        return adapter.handle('validate', payload)
    keys = []
    if module == 'manga':
        book = items[0].split(':')[1]
        require(all(item.split(':')[1] == book for item in items))
        catalog = adapter.handle('volumes', {'bookId': book})
        expected = 'OTHER' if payload['replaceExisting'] else 'MISSING'
        balance = catalog.get('remainingBytes')
        for item in items:
            matches = [entry for entry in catalog['volumes'] if entry['itemId'] == item]
            if len(matches) != 1 or matches[0]['stock'] != expected:
                return {'available': False}
            if os.environ.get('BOOKS_KXO_MANUAL_INGEST') == 'true':
                size = matches[0].get('sizeBytes')
                if type(size) is not int or type(balance) is not int or not 0 < size <= balance:
                    return {'available': False}
                balance -= size
            keys.append(digest(item))
    else:
        for item in items:
            checked = adapter.handle('validate', {'source': source, 'itemId': item})
            if checked.get('available') is not True:
                return {'available': False}
            keys.append(digest(item))
    return {'available': True, 'selectionKeys': keys}


def artifact(folder, name):
    require(re.fullmatch(r'[A-Za-z0-9_-]{1,180}\.epub', name))
    path = folder / name
    require(not path.is_symlink() and path.is_file() and path.stat().st_size > 0)
    return path


def acquire(adapter, module, action, payload, folder):
    require(set(payload) == {'source', 'taskId', 'itemId', 'replaceExisting'})
    require(module == SOURCES[payload['source']])
    item = payload['itemId']
    expected = item.replace(':', '-') + '.epub'
    marker = folder / ('.intent-' + digest(item))
    require(not marker.is_symlink())
    if action == 'receipt' or marker.exists():
        if not marker.exists():
            if module == 'manga':
                return {'status': 'UNKNOWN'}
            return {'status': 'NOT_STARTED'}
        require(marker.read_text('ascii') == digest(payload))
        path = artifact(folder, expected)
        if module in ('manga', 'novels'):
            require(adapter.handle('receipt', payload)['artifactId'] == path.name)
        return {'artifactId': path.name, 'sizeBytes': path.stat().st_size}
    require(not (folder / expected).exists() and not (folder / expected).is_symlink())
    if module == 'manga':
        require(os.access(directory('BOOKS_MANGA_ROOT'), os.W_OK | os.X_OK) and adapter.ingest_approved())
    with marker.open('x', encoding='ascii') as stream:
        stream.write(digest(payload))
        stream.flush()
        os.fsync(stream.fileno())
    request = dict(payload)
    if module != 'manga':
        request.pop('replaceExisting')
    result = adapter.handle('download', request)
    require(result['artifactId'] == expected and artifact(folder, expected).stat().st_size == result['sizeBytes'])
    return {'artifactId': expected, 'sizeBytes': result['sizeBytes']}


def redownload_status(original, folder):
    from . import manga
    from .browser_runtime import bridge
    require(bridge.ingest_approved() and os.access(directory('BOOKS_MANGA_ROOT'), os.W_OK | os.X_OK))
    directory_info = folder.lstat()
    require(stat.S_ISDIR(directory_info.st_mode) and directory_info.st_uid == os.geteuid()
            and stat.S_IMODE(directory_info.st_mode) == 0o700)
    intent = folder / ('.intent-' + digest(original['itemId']))
    target = manga.staged(original)
    sent = target.with_suffix('.sent')
    for path, size in ((intent, 64), (sent, 0)):
        info = path.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and info.st_nlink == 1
                and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size == size)
    require(intent.read_text('ascii') == digest(original))
    if target.exists() or target.is_symlink():
        artifact(folder, target.name)
        return 'RECOVER'
    entries = set(folder.iterdir())
    if folder / '.redownload-once' in entries:
        return 'USED'
    require(entries == {intent, sent})
    book, volume = manga.identity(original)
    stock = manga.read_inventory(book)
    require(stock is not None and stock.get(volume, 'MISSING') == 'MISSING')
    return 'AVAILABLE'


def redownload(payload, folder):
    from . import manga
    from .browser_runtime import bridge
    original = {key: payload[key] for key in ('taskId', 'itemId', 'source', 'replaceExisting')}
    require(set(payload) == set(original) | {'ownerId', 'version', 'acceptDuplicateCharge'}
            and payload['acceptDuplicateCharge'] is True and type(payload['ownerId']) is int and payload['ownerId'] > 0
            and type(payload['version']) is int and payload['version'] > 0)
    state = redownload_status(original, folder)
    if state == 'RECOVER':
        return acquire(bridge, 'manga', 'receipt', original, folder)
    require(state == 'AVAILABLE')
    audit = dict(intent=digest(original), actor=digest([original['taskId'], payload['ownerId']]),
                 version=payload['version'], acceptDuplicateCharge=True, confirmedAtMs=time.time_ns() // 1_000_000)
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
    with tempfile.NamedTemporaryFile(dir=folder) as target:
        with os.fdopen(os.open(folder / '.redownload-once', flags, 0o600), 'w', encoding='ascii') as stream:
            json.dump(audit, stream, sort_keys=True)
            stream.flush()
            os.fsync(stream.fileno())
        manga.sync_directory(folder)
        require(bridge.ingest_approved())
        return manga.fetch_volume(original, bridge.authorize_volume, target)


def inspect_stage(adapter, action, payload, folder):
    require(set(payload) == {'source', 'taskId', 'itemId', 'replaceExisting', 'artifactId'})
    artifact(folder, payload['artifactId'])
    if action == 'receipt':
        detail = adapter.handle('detail', {'taskId': payload['taskId']})
        row, = [entry for entry in detail['items'] if entry['itemId'] == payload['itemId']]
        require(row['status'] in ('READY', 'PUBLISHED', 'DONE', 'REVIEW'))
        return {'status': row['status'], 'artifactId': payload['artifactId']}
    result = adapter.handle(action, payload)
    if result.get('artifactId'):
        artifact(folder, result['artifactId'])
    return result


def manual_kxo(module, action, payload):
    if os.environ.get('BOOKS_KXO_MANUAL_INGEST') != 'true' or os.environ.get('BOOKS_READ_ONLY') != 'true':
        return False
    if payload.get('source') != 'KXO' or payload.get('replaceExisting') is not False:
        return False
    if module == 'manga':
        return bool(os.environ.get('BOOKS_KXO_SOCKET_DIR')) and action in (
            'validate', 'download', 'receipt', 'redownloadStatus', 'redownload')
    return module == 'inspection' and action in ('inspect', 'publish', 'refresh', 'receipt')


def execute(module, action, payload):
    require(action in ACTIONS.get(module, ()) and isinstance(payload, dict))
    root = directory('BOOKS_STAGING_ROOT')
    if (module, action) == ('manga', 'cover'):
        require(set(payload) == {'coverUrl'} and os.environ.get('BOOKS_KXO_SOCKET_DIR'))
        from .manga import cover
        return cover(payload['coverUrl'])
    manual = manual_kxo(module, action, payload)
    if action in ('redownloadStatus', 'redownload'):
        require(manual and re.fullmatch('[A-Za-z0-9_-]{1,80}', payload['taskId'])
                and re.fullmatch(IDENTIFIERS['manga'], payload['itemId']))
        folder = root / payload['taskId']
        require(not folder.is_symlink() and folder.resolve(strict=True).parent == root)
        if action == 'redownloadStatus':
            require(set(payload) == {'taskId', 'itemId', 'source', 'replaceExisting'})
            return {'status': redownload_status(payload, folder)}
        return redownload(payload, folder)
    if not manual and os.environ.get('BOOKS_READ_ONLY') != 'false':
        if module == 'novels' and payload.get('source') == 'LIGHT_NOVEL':
            from .novels import public_catalog
            return public_catalog.handle(action, payload)
        if module == 'manga' and os.environ.get('BOOKS_KXO_SOCKET_DIR'):
            from .browser_runtime.bridge import manga_request
            return manga_request(action, payload)
        if module == 'novels' and payload.get('source') == 'ZLIBRARY' and os.environ.get('BOOKS_ZLIBRARY_SOCKET_DIR'):
            require(action in ('status', 'search'))
            require(set(payload) == ({'source'} if action == 'status' else {'source', 'query'}))
            from . import novels
            return novels.handle(action, payload)
        if module in ('manga', 'novels') and action == 'status':
            return dict(available=False, message='专用浏览器未交接')
        require((module, action) in {('quark', 'status'), ('quark', 'browse'),
                                    ('inspection', 'status'), ('inspection', 'detail')})
    if module == 'manga':
        from .browser_runtime import bridge as adapter
        require(os.environ.get('BOOKS_KXO_SOCKET_DIR'))
        require(manual or action in ('status', 'search', 'volumes'))
    else:
        adapter = importlib.import_module('.' + module, __package__)
    if action in ('download', 'receipt', 'inspect', 'publish', 'refresh'):
        if module != 'inspection' and 'replaceExisting' not in payload:
            payload = dict(payload, replaceExisting=False)
        require(re.fullmatch('[A-Za-z0-9_-]{1,80}', payload['taskId']))
        require(re.fullmatch(IDENTIFIERS[SOURCES[payload['source']]], payload['itemId']))
        require(type(payload['replaceExisting']) is bool)
        folder = root / payload['taskId']
        if action == 'download':
            folder.mkdir(mode=0o700, exist_ok=True)
        require(not folder.is_symlink() and folder.resolve().parent == root)
        if module == 'inspection':
            if manual:
                from .browser_runtime import bridge
                original = {key: value for key, value in payload.items() if key != 'artifactId'}
                require(acquire(bridge, 'manga', 'receipt', original, folder).get('artifactId'))
            return inspect_stage(adapter, action, payload, folder)
        return acquire(adapter, module, action, payload, folder)
    if action == 'validate':
        return check_selection(adapter, module, payload)
    return adapter.handle(action, payload)


def private(address):
    return any(ipaddress.ip_address(address) in network for network in NETWORKS)


class InternalServer(socketserver.ForkingMixIn, HTTPServer):
    max_children = 8

    def verify_request(self, request, client_address):
        if not private(client_address[0]):
            return False
        if os.environ.get('BOOKS_WORKER_BIND') != 'books-ingress':
            return True
        try:
            return client_address[0] == self.server_address[0] or client_address[0] in socket.gethostbyname_ex('books-java')[2]
        except OSError:
            return False

    def handle_error(self, request, client_address):
        pass


class Request(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def setup(self):
        super().setup()
        self.connection.settimeout(10)
        signal.alarm(15)

    def do_POST(self):
        if self.path != '/execute' or not hmac.compare_digest(self.headers.get('Authorization', '').encode(), self.server.auth):
            self.send_error(403)
            return
        try:
            size = int(self.headers['Content-Length'])
            require(0 < size <= 65536 and not self.headers.get('Transfer-Encoding'))
            request = json.loads(self.rfile.read(size))
            require(set(request) == {'module', 'action', 'payload'})
            module, action = request['module'], request['action']
            require(action in ACTIONS.get(module, ()))
            isolate_environment(module)
            signal.alarm(self.server.stage_timeout if action in ('download', 'redownload', 'inspect', 'publish', 'refresh')
                         else self.server.query_timeout)
            root = directory('BOOKS_STAGING_ROOT')
            if (module, action) == ('manga', 'cover') or (
                    module == 'novels' and isinstance(request['payload'], dict) and request['payload'].get('source') == 'LIGHT_NOVEL'
                    and os.environ.get('BOOKS_READ_ONLY', 'false') != 'false'):
                response = execute(module, action, request['payload'])
            else:
                with os.fdopen(os.open(root / ('.lock-' + module), os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600), 'w') as lock:
                    fcntl.flock(lock, fcntl.LOCK_EX)
                    response = execute(module, action, request['payload'])
            require(isinstance(response, dict))
            body = json.dumps(response, allow_nan=False).encode()
            require(len(body) <= 8 * 1024 * 1024)
        except Exception:
            self.send_error(503)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def main():
    address = os.environ.get('BOOKS_WORKER_BIND', '127.0.0.1')
    if address == 'books-ingress':
        address = socket.gethostbyname(address)
    token = os.environ.get('BOOKS_WORKER_TOKEN', '')
    require(private(address) and re.fullmatch('[!-~]{32,512}', token))
    directory('BOOKS_STAGING_ROOT')
    os.umask(0o077)
    with InternalServer((address, int(os.environ.get('BOOKS_WORKER_PORT', '8786'))), Request) as server:
        server.auth = ('Bearer ' + token).encode()
        server.query_timeout = int(os.environ.get('BOOKS_QUERY_SECONDS', '15'))
        server.stage_timeout = int(os.environ.get('BOOKS_STAGE_SECONDS', '180'))
        require(1 <= server.query_timeout <= 120 and 1 <= server.stage_timeout <= 1800)
        server.serve_forever()


if __name__ == '__main__':
    main()
