import hashlib
import logging
import os
import re
import sqlite3
import time
import uuid
import zipfile
from contextlib import closing
from pathlib import Path

from . import browser, public_catalog
from .browser import LIGHT, ZLIB, Unavailable

logger = logging.getLogger(__name__)


def _sanitize_error(error):
    reason = ' '.join(str(error).split())[:160]
    reason = re.sub(r'https?://\S+', '<url>', reason, flags=re.I)
    reason = re.sub(r'(?i)(cookie|token|signature|password|authorization|secret)\s*[=:]\s*\S+', r'\1=<redacted>', reason)
    reason = re.sub(r'[A-Za-z0-9_-]{28,}', '<redacted>', reason)
    return reason or '-'


def database():
    root = os.environ.get('BOOKS_NOVELS_STATE_ROOT') or os.environ.get('BOOKS_NOVELS_PROFILE_ROOT') or os.environ.get('BOOKS_STAGING_ROOT', '')
    if not root or not Path(root).is_absolute() or not Path(root).is_dir():
        raise Unavailable('未配置小说状态目录。')
    connection = sqlite3.connect(Path(root) / 'selections.sqlite')
    connection.execute('''CREATE TABLE IF NOT EXISTS choices (
        item TEXT PRIMARY KEY, source TEXT, ref TEXT, title TEXT, author TEXT, label TEXT,
        cover TEXT, expires INTEGER)''')
    connection.execute('''CREATE TABLE IF NOT EXISTS attempts (
        task TEXT, item TEXT, source TEXT, PRIMARY KEY(task, item))''')
    return connection


def claims(label):
    flags = [
        ('完本', r'完本|全本|完结|完整版'), ('精校', r'精校|校对版'), ('精排', r'精排|重排'),
        ('插画', r'插画|插图|彩插'), ('设定', r'设定集|设定资料|含设定'),
    ]
    positive = re.sub(r'(?:未|不含|无|非|缺|去除|删减)(?:完本|全本|完结|完整版|精校|精排|插画|插图|彩插|设定集?)', '', label)
    return [name for name, pattern in flags if re.search(pattern, positive)]


def rank(edition):
    tags = edition['claims']
    return ('完本' in tags, '精校' in tags, '精排' in tags, sum(tag in tags for tag in ('插画', '设定')))


def search(payload):
    source, query = payload['source'], payload['query']
    if source == LIGHT:
        return public_catalog.handle('search', payload)
    if source != ZLIB:
        raise ValueError('未知小说来源')
    if not isinstance(query, str) or not re.fullmatch(r'[^/\\\x00-\x1f]{1,100}', query) or query.strip() in ('', '.', '..'):
        raise ValueError('无效书名')
    with browser.session(ZLIB) as page:
        results = browser.z_books(page, query.strip())
    message = '仅列出前 30 条结果中的 EPUB。'
    books = []
    now = int(time.time())
    with closing(database()) as connection, connection:
        connection.execute('DELETE FROM choices WHERE expires < ?', (now,))
        connection.execute('DELETE FROM choices WHERE rowid NOT IN (SELECT rowid FROM choices ORDER BY rowid DESC LIMIT 200)')
        for title, author, rows in results:
            editions = []
            for row in rows:
                item = 'nov_' + uuid.uuid4().hex
                connection.execute('INSERT INTO choices VALUES (?,?,?,?,?,?,?,?)',
                                   (item, ZLIB, row['ref'], title, author, row['label'], row['cover'], now + 86400))
                editions.append(dict(itemId=item, label=row['label'], language=row['language'], size=row['size'],
                                     hasCover=bool(row['cover']), claims=claims(row['label']), recommended=False))
            editions.sort(key=rank, reverse=True)
            if editions and editions[0]['claims'] and (len(editions) == 1 or rank(editions[0]) > rank(editions[1])):
                editions[0]['recommended'] = True
            if editions:
                books.append(dict(title=title, author=author, editions=editions))
    return dict(available=True, books=books, message=message)


def choice(connection, item, source):
    row = connection.execute('SELECT ref,title,author,label FROM choices WHERE item=? AND source=? AND expires>=?',
                             (item, source, time.time())).fetchone()
    if not row:
        raise Unavailable('选择已失效，请重新搜索。')
    return row


def validate(payload):
    source, items = payload['source'], payload['itemIds']
    if (not isinstance(items, list) or len(items) != 1 or source != ZLIB):
        raise Unavailable('当前仅支持从 Z-Library 选择单个 EPUB 版本。')
    with closing(database()) as connection:
        selections = [choice(connection, item, source) for item in items]
    keys = [hashlib.sha256(f'{source}:{row[0]}'.encode()).hexdigest() for row in selections]
    with browser.session(source) as page:
        browser.verify_edition(page, selections[0])
    return dict(available=True, selectionKeys=keys)


def staged(payload):
    task, item = payload['taskId'], payload['itemId']
    root = Path(os.environ.get('BOOKS_STAGING_ROOT', ''))
    if not root.is_absolute() or not root.is_dir() or root.is_symlink() or not re.fullmatch('[A-Za-z0-9_-]{1,128}', task):
        raise Unavailable('暂存位置不可用。')
    folder = root / task
    if folder.is_symlink() or folder.resolve().parent != root.resolve():
        raise Unavailable('任务目录无效。')
    return folder / (item + '.epub')


def reset_attempt(task, item):
    with closing(database()) as connection, connection:
        connection.execute('DELETE FROM attempts WHERE task=? AND item=?', (task, item))


def receipt(payload):
    artifact = staged(payload)
    with closing(database()) as connection:
        row = connection.execute('SELECT source FROM attempts WHERE task=? AND item=?',
                                 (payload['taskId'], payload['itemId'])).fetchone()
    if row != (payload['source'],) or artifact.is_symlink() or not artifact.is_file():
        raise Unavailable('上次获取结果待核实，未再次下载。')
    return dict(artifactId=artifact.name, sizeBytes=artifact.stat().st_size)


def download(payload):
    task, item, source = payload['taskId'], payload['itemId'], payload['source']
    artifact = staged(payload)
    folder = artifact.parent
    folder.mkdir(mode=0o700, exist_ok=True)
    with closing(database()) as connection:
        existing = connection.execute('SELECT source FROM attempts WHERE task=? AND item=?', (task, item)).fetchone()
        if existing:
            return receipt(payload)
        selection = choice(connection, item, source)
        if artifact.exists() or artifact.is_symlink():
            raise Unavailable('暂存中已有同名文件，未覆盖。')

        def register():
            with connection:
                connection.execute('INSERT INTO attempts VALUES (?,?,?)', (task, item, source))

        with browser.session(source) as page:
            temporary = folder / (uuid.uuid4().hex + '.part')
            browser.acquire(page, source, selection, temporary, register)
            if temporary.is_symlink() or not zipfile.is_zipfile(temporary):
                raise Unavailable('下载文件不是有效的 EPUB 压缩包。')
            os.link(temporary, artifact)
            temporary.unlink()
    return dict(artifactId=artifact.name, sizeBytes=artifact.stat().st_size)


def status(source):
    if source == LIGHT:
        return public_catalog.handle('status', {'source': LIGHT})
    if source != ZLIB:
        raise ValueError('未知小说来源')
    with browser.session(ZLIB) as page:
        browser.check_library(page)
    return dict(available=True, message='已连接，获取时会再次核对版本和权限。')


def handle(action, payload):
    if action not in ('search', 'cover', 'status', 'validate', 'download', 'receipt'):
        raise ValueError('未知小说操作')
    try:
        if action == 'status':
            source = payload.get('source')
            if source:
                return status(source)
            checks = [handle('status', {'source': key}) for key in (ZLIB, LIGHT)]
            return dict(available=all(check['available'] for check in checks),
                        message='；'.join(name + '：' + check['message'] for name, check in zip(('Z-Library', '轻小说'), checks)))
        if action == 'search':
            return search(payload)
        if action == 'validate':
            return validate(payload)
        if not re.fullmatch('nov_[a-f0-9]{32}', payload['itemId']):
            raise ValueError('无效选择')
        if action == 'download':
            return download(payload)
        if action == 'receipt':
            return receipt(payload)
        with closing(database()) as connection:
            row = connection.execute('SELECT cover FROM choices WHERE item=? AND expires>=? AND source=?',
                                     (payload['itemId'], time.time(), ZLIB)).fetchone()
            return dict(image=row[0] if row else None)
    except Exception as error:
        if action == 'download' or not isinstance(error, Unavailable):
            logger.warning('novels handle error action=%s error=%s reason=%s',
                           action, type(error).__name__, _sanitize_error(error))
        message = str(error) if isinstance(error, Unavailable) else '小说来源暂时不可用，请检查常驻浏览器或稍后再试。'
        if action == 'status' and isinstance(error, browser.LibraryUnavailable):
            return dict(available=False, message=message, reason=error.reason)
        if action in ('status', 'search', 'validate'):
            return dict(available=False, message=message, **({'books': []} if action == 'search' else {}))
        raise ValueError(message) from None
