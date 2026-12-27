import os
import re
import stat
import zipfile
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from xml.etree import ElementTree

from .catalog import book_id, require
from .ownership import mount_identity


class Snapshot(dict):
    def __init__(self, empty):
        super().__init__()
        self.manual_only = empty
        self.unresolved = False

    def get(self, key, default=None):
        if self.unresolved and super().get(key) != 'OWNED':
            return 'UNKNOWN'
        return super().get(key, default)


def volume_index(metadata):
    series = []
    positions = []
    for node in metadata.findall('{*}meta'):
        if node.get('name') == 'calibre:series':
            series.append(node.get('content', '').strip())
        if node.get('name') == 'calibre:series_index':
            positions.append(node.get('content', '').strip())
        if node.get('property') == 'belongs-to-collection' and node.get('id'):
            reference = '#' + node.get('id')
            tags = [tag for tag in metadata.findall('{*}meta') if tag.get('refines') == reference]
            if any(tag.get('property') == 'collection-type' and tag.text == 'series' for tag in tags):
                series.append((node.text or '').strip())
                positions.extend((tag.text or '').strip() for tag in tags if tag.get('property') == 'group-position')
    if len(set(series)) != 1 or not all(series) or not positions:
        return None
    if not all(re.fullmatch(r'[1-9][0-9]{0,2}(?:\.0+)?', value) for value in positions):
        return None
    numbers = {int(value.split('.')[0]) for value in positions}
    return str(1000 + numbers.pop()) if len(numbers) == 1 else None


def xml(archive, name):
    entry, = [item for item in archive.infolist() if item.filename == name]
    require(0 < entry.file_size <= 4 * 1024**2)
    content = archive.read(entry).decode('utf-8-sig')
    require('<!DOCTYPE' not in content and '<!ENTITY' not in content)
    return ElementTree.fromstring(content)


def identifiers(archive):
    container = xml(archive, 'META-INF/container.xml')
    package, = container.findall('./{*}rootfiles/{*}rootfile')
    name = package.attrib['full-path']
    require(name.lower().endswith('.opf') and not name.startswith('/') and '..' not in name.split('/'))
    metadata, = xml(archive, name).findall('./{*}metadata')
    codes = [node.text for node in metadata.findall('{*}identifier') if node.get('id') == 'KSBN']
    sources = set()
    works = set()
    for node in metadata.findall('{*}source'):
        url = urlsplit(node.text or '')
        if url.scheme != 'https' or url.netloc != 'kxo.moe':
            continue
        work = re.fullmatch(r'/c/([1-9][0-9]{0,11})\.htm', url.path)
        if work:
            works.add(work[1])
        if url.path == '/getdownurl.php':
            params = parse_qs(url.query, keep_blank_values=True)
            series, = params['b']
            volume, = params['v']
            sources.add((book_id(series), book_id(volume)))
            works.add(series)
    require(len(works) <= 1 and len(sources) <= 1)
    if codes:
        code, = codes
        match = re.fullmatch(r'200([0-9]{5,9})([0-9]{4})[0-9X]', (code or '').strip())
        require(match)
        series, volume = map(int, match.groups())
        require(series and volume and match[1] == f'{series:05d}')
        key = str(series), str(volume)
        require((not works or works == {key[0]}) and (not sources or sources == {key}))
        return key, 'OWNED'
    index = volume_index(metadata)
    if sources:
        source, = sources
        require(index is None or source[1] == index)
        return source, 'OTHER'
    return (next(iter(works), None), index), 'AMBIGUOUS'


def census(root):
    def fail(error):
        raise error

    files = {}
    for folder, directories, names in os.walk(root, onerror=fail):
        require(not any((Path(folder) / name).is_symlink() for name in directories))
        for name in names:
            path = Path(folder) / name
            info = path.lstat()
            require(stat.S_ISREG(info.st_mode))
            if name in ('.books-publish.lock', '.DS_Store', 'ComicInfo.xml', 'metadata.opf', '.books-manga-root'):
                continue
            if name.lower() in ('cover.jpg', 'cover.png', 'cover.webp'):
                continue
            require(path.suffix.lower() == '.epub')
            files[path] = (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)
    return files


def shelf_identity(root):
    mount = mount_identity(root)
    marker = root / '.books-manga-root'
    with os.fdopen(os.open(marker, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as stream:
        info = os.fstat(stream.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and not info.st_mode & 0o022
                and stream.read(64) == b'medianexus-manga-v1\n')
        return mount, info.st_ino, info.st_ctime_ns


def inventory(book):
    try:
        root = Path(os.environ['BOOKS_MANGA_ROOT'])
        identity = shelf_identity(root)
        files = census(root)
        entries = Snapshot(empty=not files)
        for path in files:
            with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as stream, zipfile.ZipFile(stream) as archive:
                (series, volume), stock = identifiers(archive)
            if series is not None and series != book:
                continue
            if series is None:
                entries.manual_only = True
            if volume is None:
                entries.unresolved = True
                entries.manual_only = True
                continue
            entries[volume] = 'AMBIGUOUS' if volume in entries else stock
        require(files == census(root) and identity == shelf_identity(root))
        return entries
    except (OSError, KeyError, ValueError, RuntimeError, ElementTree.ParseError, zipfile.BadZipFile):
        return None
