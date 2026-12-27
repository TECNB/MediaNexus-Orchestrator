import hashlib
import json
import os
import re
import sqlite3
import tempfile
import time
import unicodedata
from contextlib import closing
from pathlib import Path

from .smartstrm import QuarkTV
from . import inventory
from ..inspection.epub import normalized


VOLUME = re.compile(r'(?:第\s*([零〇一二三四五六七八九十百两\d]+)\s*[卷册]|(?:vol\.?|卷)\s*(\d+)|[〈《(【\[]([上中下])[〉》)】\]]|([上中下])卷)$', re.I)
UNAVAILABLE = '无法读取我的夸克网盘，请检查连接或重新选择文件。'


def identify(name, parent):
    stem = unicodedata.normalize('NFKC', name[:-5]).strip()
    if parent != '/' and re.fullmatch(r'\d{1,3}', stem):
        return Path(parent).name, f'第{stem}卷'
    match = VOLUME.search(stem)
    if not match:
        return stem, '单本'
    title = stem[:match.start()].strip(' _-.') or Path(parent).name
    number = next(value for value in match.groups() if value)
    part = number + '卷' if number in ('上', '中', '下') else f'第{number}卷'
    return title or stem, part


def normalize(text):
    return re.sub(r'[\s〈〉()_.-]', '', unicodedata.normalize('NFKC', text).casefold())


def entries(drive, parent):
    seen = set()
    for entry in drive.browse(parent):
        name = entry['name']
        folder = entry.get('is_dir', entry.get('isDir', entry.get('isdir')))
        if any(entry[key] is not folder for key in ('is_dir', 'isDir', 'isdir') if key in entry):
            raise ValueError()
        if (not isinstance(name, str) or not name.strip() or name in ('.', '..') or name in seen
                or re.search(r'[/\\\x00-\x1f]|%2f|%5c|%2e|https?:|(?:token|signature|cookie)=', name, re.I)
                or type(folder) is not bool):
            raise ValueError()
        seen.add(name)
        if not folder and not name.lower().endswith('.epub'):
            continue
        size = None if folder else entry.get('size')
        if size is not None and (type(size) is not int or size < 0 or size > 2**53 - 1):
            raise ValueError()
        path = parent.rstrip('/') + '/' + name
        identity = [path, folder, size, entry.get('fid'), entry.get('id'), entry.get('modified'), entry.get('mtime')]
        key = hashlib.sha256(json.dumps(identity).encode()).hexdigest()
        stable = bool((entry.get('fid') or entry.get('id')) and (entry.get('modified') or entry.get('mtime')) and size)
        yield key, path, folder, size, stable


def index():
    directory = Path(os.environ.get('BOOKS_QUARK_STATE_ROOT', Path.home() / '.local/state/books-quark'))
    if not directory.is_absolute() or directory.is_symlink():
        raise ValueError()
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.stat().st_mode & 0o077:
        raise ValueError()
    database = sqlite3.connect(directory / 'index.sqlite')
    database.execute('CREATE TABLE IF NOT EXISTS entries (id TEXT PRIMARY KEY, path TEXT, folder INTEGER, seen INTEGER)')
    database.execute('CREATE TABLE IF NOT EXISTS imports (id TEXT PRIMARY KEY, item TEXT, task TEXT, original TEXT)')
    return database


def resolve(database, key, folder):
    if not isinstance(key, str) or not re.fullmatch('[a-f0-9]{64}', key):
        raise ValueError()
    row = database.execute('SELECT path FROM entries WHERE id=? AND folder=? AND seen>?',
                           (key, folder, time.time() - 7 * 86400)).fetchone()
    if not row:
        raise ValueError()
    return row[0]


def directory_books(database, drive, parent):
    listing = list(entries(drive, parent))
    candidates, labels = {}, {}
    for key, path, directory, _, _ in listing:
        if directory:
            continue
        stem = unicodedata.normalize('NFKC', Path(path).stem).strip()
        match = inventory.ISBN.search(stem)
        number = inventory.isbn(match[1]) if match else ''
        if number:
            stem = stem[:match.start()].rstrip(' _-')
        title, part = identify(stem + '.epub', parent)
        labels[key] = title, part
        position = '' if part == '单本' else inventory.volume(part.removeprefix('第').removesuffix('卷'))
        candidates[key] = normalized(title), position, number
    stock = inventory.reconcile(database, candidates)
    for raw, path, directory, size, stable in listing:
        if directory:
            yield raw, path, None, stable
            continue
        title, part = labels[raw]
        state, reason = stock[raw]
        key = hashlib.sha256(('missing:' + raw).encode()).hexdigest() if state == 'MISSING' else raw
        yield raw, path, {'id': key, 'name': Path(path).name, 'title': title, 'part': part, 'sizeBytes': size,
                          'groupId': hashlib.sha256((parent + '\0' + title).encode()).hexdigest()
                          if part != '单本' else key, 'shelf': state, 'shelfReason': reason}, stable


def browse(database, payload):
    query = payload.get('query', '')
    if (set(payload) - {'folderId', 'query'} or not isinstance(query, str) or len(query) > 120
            or re.search(r'[/\\:\x00-\x1f]|pan\.quark\.cn|\.\.', query, re.I)):
        raise ValueError()
    folder = resolve(database, payload['folderId'], True) if 'folderId' in payload else '/'
    search = normalize(query)
    drive = QuarkTV()
    records, folders, files = [], [], []
    for key, path, book, _ in directory_books(database, drive, folder):
        name = Path(path).name
        if book is None:
            if search not in normalize(name):
                continue
            folders.append({'id': key, 'name': name})
        else:
            if search not in normalize(name + book['title'] + book['part']):
                continue
            files.append(book)
            key = book['id']
        records.append((key, path, book is None, int(time.time())))
    with database:
        database.execute('DELETE FROM entries WHERE seen<?', (time.time() - 7 * 86400,))
        database.executemany('INSERT OR REPLACE INTO entries VALUES (?,?,?,?)', records)
    return {'folders': folders, 'files': files, 'partial': False}


def selected(database, key):
    path = resolve(database, key, False)
    drive = QuarkTV()
    for raw, current, book, stable in directory_books(database, drive, str(Path(path).parent)):
        if current == path and book and book['id'] == key and book['shelf'] != 'PRESENT':
            return drive, path, book['sizeBytes'], raw if stable else None
    raise ValueError()


def download(database, payload):
    if set(payload) != {'taskId', 'itemId', 'source'} or payload['source'] != 'QUARK':
        raise ValueError()
    task, key = payload['taskId'], payload['itemId']
    root = Path(os.environ['BOOKS_STAGING_ROOT'])
    if (not re.fullmatch('[A-Za-z0-9_-]{1,128}', task) or not root.is_absolute()
            or not root.is_dir() or root.resolve() != root):
        raise ValueError()
    drive, path, size, reference = selected(database, key)
    directory = root / task
    directory.mkdir(mode=0o700, exist_ok=True)
    target = directory / (key + '.epub')
    if directory.is_symlink() or target.is_symlink():
        raise ValueError()
    if target.exists():
        raise ValueError()
    with tempfile.NamedTemporaryFile(dir=directory, delete=False) as output:
        temporary = Path(output.name)
        try:
            with drive.stream(path) as response:
                if response.status != 200:
                    raise ValueError()
                expected = size if size is not None else int(response.headers['Content-Length'])
                if not 0 < expected <= 2**31:
                    raise ValueError()
                fingerprint = hashlib.sha256()
                while chunk := response.read(256 * 1024):
                    if output.tell() + len(chunk) > expected:
                        raise ValueError()
                    output.write(chunk)
                    fingerprint.update(chunk)
                if output.tell() != expected:
                    raise ValueError()
            output.flush()
            with temporary.open('rb') as check:
                if check.read(4) != b'PK\x03\x04':
                    raise ValueError()
            if reference:
                with database:
                    database.execute('INSERT OR REPLACE INTO imports VALUES (?,?,?,?)',
                                     (reference, key, task, fingerprint.hexdigest()))
            os.link(temporary, target)
        finally:
            temporary.unlink(missing_ok=True)
    actual = target.stat().st_size
    if not target.is_file() or not actual or (size is not None and actual != size):
        raise ValueError()
    return {'artifactId': target.name, 'sizeBytes': actual}


def handle(action, payload):
    try:
        if action == 'status' and payload in ({}, {'source': 'QUARK'}):
            list(entries(QuarkTV(), '/'))
            return {'available': True, 'message': '我的夸克网盘已连接'}
        if action == 'validate' and payload['source'] == 'QUARK' and set(payload) == {'source', 'itemId'}:
            with closing(index()) as database:
                selected(database, payload['itemId'])
                return {'available': True, 'message': '已核对自有文件'}
        if action in ('browse', 'download') and isinstance(payload, dict):
            with closing(index()) as database:
                return browse(database, payload) if action == 'browse' else download(database, payload)
    except Exception:
        if action in ('status', 'validate'):
            return {'available': False, 'message': UNAVAILABLE}
        raise ValueError(UNAVAILABLE) from None
    raise ValueError('不支持的网盘操作')
