import json
import os
import re
import stat
import time
import zipfile
from dataclasses import dataclass
from pathlib import Path
from xml.etree.ElementTree import ParseError

from ..inspection import epub, shelf


ISBN = re.compile(r'(?i)(?:\[|【|\()?ISBN(?:-13)?[ :：-]*([0-9][0-9 -]{11,22}[0-9])(?:\]|】|\))?$')
UNKNOWN = ('UNKNOWN', '缺少可核实的版本或系列信息，请手动核对。')
UNCLASSIFIED = ('UNKNOWN', '暂时无法确认文件类型或对应书架，可手动选择后检查。')
CONFLICT = ('UNKNOWN', '同名书或版本信息有冲突，请手动核对。')
UNAVAILABLE = ('UNKNOWN', '书架不可用或书目不完整，暂时无法核对。')
PRESENT = ('PRESENT', '已核对书库中的同版文件。')
MISSING = ('MISSING', '已核对系列与版本，书库中没有这一卷。')
READ_ERRORS = (OSError, KeyError, ValueError, TypeError, RuntimeError, ParseError, zipfile.BadZipFile, EOFError)


def isbn(value):
    digits = re.sub(r'[- ]', '', value.lower().removeprefix('urn:isbn:'))
    if re.fullmatch(r'97[89][0-9]{10}', digits) and not sum(int(char) * (1 if index % 2 == 0 else 3)
                                                           for index, char in enumerate(digits)) % 10:
        return digits
    return ''


def volume(value):
    if re.fullmatch(r'[0-9]{1,5}(?:\.0+)?', value):
        return str(int(value.split('.')[0]))
    return value


@dataclass(frozen=True)
class Edition:
    title: str
    identifier: str
    series: str
    part: str
    author: str
    language: str
    publisher: str

    @property
    def family(self):
        return self.series, self.author, self.language, self.publisher


def metadata(path):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as stream, zipfile.ZipFile(stream) as archive:
        epub.require(archive.getinfo('mimetype').file_size == len(epub.MIME) and archive.read('mimetype') == epub.MIME)
        _, package, fields = epub.package(archive)
        info = package.find('{*}metadata')
        identifiers = {epub.normalized(node.text or '') for node in info.findall('{*}identifier')}
        numbers = {isbn(value) for value in identifiers} - {''}
        epub.require(len(numbers) <= 1)
        data = {key: epub.normalized(value) for key, value in fields.items()}
        epub.require(data['title'] and data['identifier'] and bool(data['series']) == bool(data['volume']))
        for tags, expected in ((('calibre:series', 'belongs-to-collection'), data['series']),
                               (('calibre:series_index', 'group-position'), data['volume'])):
            for node in info.findall('{*}meta'):
                if (node.get('name') or node.get('property')) in tags:
                    value = epub.normalized(node.get('content') or node.text or '')
                    epub.require(volume(value) == volume(expected))
        return Edition(data['title'], next(iter(numbers), data['identifier']), data['series'], volume(data['volume']),
                       data['creator'], data['language'], epub.normalized(info.findtext('{*}publisher', '')))


def census(root):
    files = {}
    pending = [root]
    count = 0
    while pending:
        directory = pending.pop()
        for path in directory.iterdir():
            count += 1
            info = path.lstat()
            epub.require(count <= 4096 and info.st_dev == root.stat().st_dev)
            if stat.S_ISDIR(info.st_mode):
                epub.require(directory == root)
                pending.append(path)
            else:
                epub.require(stat.S_ISREG(info.st_mode))
                if path.name.lower() in ('.books-publish.lock', '.ds_store', 'cover.jpg', 'cover.png', 'cover.webp', 'metadata.opf'):
                    continue
                epub.require(path.suffix.lower() == '.epub' and 0 < info.st_size <= 1024**3)
                files[path] = (info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)
    epub.require(files)
    return files


def novel_library():
    root = shelf.directory('BOOKS_NOVEL_ROOT')
    stage = shelf.directory('BOOKS_STAGING_ROOT')
    epub.require(not root.is_relative_to(stage) and not stage.is_relative_to(root))
    epub.require(root != Path('/') and root != Path.home() and root == Path(os.environ['BOOKS_NOVEL_ROOT']))
    files = census(root)
    books = [metadata(path) for path in files]
    epub.require(files == census(root))
    return books


def inspected(database, key):
    row = database.execute('SELECT item, task, original FROM imports WHERE id=?', (key,)).fetchone()
    if not row:
        return None
    item, task, original = row
    epub.require(re.fullmatch('[A-Za-z0-9_-]{1,128}', task))
    folder = shelf.directory('BOOKS_STAGING_ROOT') / task
    records = folder / '.inspection'
    epub.require(item in (key, epub.digest('missing:' + key)))
    record = records / (epub.digest(item) + '.json')
    epub.require(not folder.is_symlink() and not records.is_symlink() and not record.is_symlink())
    epub.require(record.is_file() and record.stat().st_size <= 1024**2)
    epub.require(0 <= time.time() - record.stat().st_mtime <= 7 * 86400)
    state = json.loads(record.read_text('utf-8'))
    epub.require(isinstance(state, dict) and state['source'] == 'QUARK' and state['itemId'] == item
                 and state['original'] == item + '.epub' and state['originalHash'] == original
                 and state['status'] in ('READY', 'PUBLISHED', 'DONE'))
    details = state['details']
    if (state.get('libraryVerified') is not True or state.get('library') != 'novels'
            or ('target' in state and state['target'] != 'novels') or state.get('comicIdentity') is not None
            or not isinstance(details, dict) or type(details.get('documents')) is not int
            or details['documents'] <= 0 or details.get('issues') != []):
        return None
    artifact = state['artifactId']
    epub.require(re.fullmatch('[a-f0-9]{64}', state['sha256']))
    epub.require(artifact in (item + '.epub', 'fixed-' + state['sha256'] + '.epub'))
    if artifact != state['original']:
        epub.require(details.get('rechecked') is True and shelf.fingerprint(folder / state['original']) == original)
    else:
        epub.require(original == state['sha256'])
    path = folder / artifact
    epub.require(shelf.fingerprint(path) == state['sha256'])
    return metadata(path)


def compare(books, candidate):
    matches = [book for book in books if book.identifier == candidate.identifier]
    related = [book for book in books if book.title == candidate.title or
               (candidate.series and book.series == candidate.series and book.part == candidate.part)]
    if matches or related:
        return PRESENT if matches == related == [candidate] else CONFLICT
    siblings = [book for book in books if book.series == candidate.series]
    if (not candidate.part or not all(candidate.family) or not siblings or not isbn(candidate.identifier)
            or any(book.family != candidate.family or not isbn(book.identifier) for book in siblings)
            or len({book.part for book in siblings}) != len(siblings)
            or len({book.identifier for book in siblings}) != len(siblings)
            or any(not book.series and candidate.series in book.title for book in books)):
        return UNKNOWN
    return MISSING


def reconcile(database, candidates):
    if not candidates:
        return {}
    result = {}
    books = None
    for key, (title, part, number) in candidates.items():
        try:
            candidate = inspected(database, key)
            if candidate is None:
                result[key] = UNCLASSIFIED
                continue
            if ((number and number != candidate.identifier) or (part and (title, part) != (candidate.series, candidate.part))):
                result[key] = CONFLICT
                continue
            if books is None:
                books = novel_library()
            result[key] = compare(books, candidate)
        except READ_ERRORS:
            result[key] = UNAVAILABLE
    return result
