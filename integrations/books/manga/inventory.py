import json
import os
import re
import stat
import zipfile
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from xml.etree import ElementTree

from .catalog import book_id, require


def mount_identity(root):
    require(root.is_absolute() and root != Path('/') and root.resolve(strict=True) == root and root.is_dir())
    info = root.stat()
    mountinfo = Path('/proc/self/mountinfo')
    if mountinfo.is_file():
        mounts = []
        for line in mountinfo.read_text('utf-8').splitlines():
            fields = line.split()
            path = re.sub(r'\\([0-7]{3})', lambda match: chr(int(match[1], 8)), fields[4])
            if path == str(root):
                mounts.append(fields[0])
        if len(mounts) == 1:
            return mounts[0], info.st_dev, info.st_ino
    return info.st_dev, info.st_ino


OPF = '{http://www.idpf.org/2007/opf}'
DC = '{http://purl.org/dc/elements/1.1/}'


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
    return f'position:{numbers.pop()}' if len(numbers) == 1 else None


def xml(archive, name):
    entry, = [item for item in archive.infolist() if item.filename == name]
    require(0 < entry.file_size <= 4 * 1024**2)
    content = archive.read(entry).decode('utf-8-sig')
    require('<!DOCTYPE' not in content and '<!ENTITY' not in content)
    return ElementTree.fromstring(content)


def legacy_identity(package, metadata, identifiers):
    node, = identifiers
    key = node.get('id')
    require(package.tag == OPF + 'package' and metadata.tag == OPF + 'metadata'
            and node.tag == DC + 'identifier' and len(node) == 0
            and key == package.get('unique-identifier') == node.get(OPF + 'scheme')
            and key.casefold() in ('ksbn', 'kbookid')
            and sum(item.get('id') == key for item in package.iter()) == 1)
    publisher, = metadata.findall('{*}publisher')
    rights, = metadata.findall('{*}rights')
    require(publisher.tag == DC + 'publisher' and (publisher.text or '').strip().lower() == 'kox.moe'
            and rights.tag == DC + 'rights' and re.search(r'(?<![a-z0-9.-])kox\.moe(?![a-z0-9.-])', rights.text or '', re.I)
            and not metadata.findall('{*}source'))
    match = re.fullmatch(r'(200([0-9]{5})([0-9]{4})[0-9])-[0-9]{10}', (node.text or '').strip())
    require(match and sum(int(digit) * (3 if index % 2 else 1)
                          for index, digit in enumerate(match[1])) % 10 == 0)
    series, volume = int(match[2]), int(match[3])
    require(series and volume)
    return (str(series), str(volume)), 'LEGACY'


def identifiers(archive):
    try:
        meta_entry = archive.getinfo('kxo-meta.json')
    except KeyError:
        meta_entry = None
    if meta_entry is not None:
        require(0 < meta_entry.file_size <= 64 * 1024)
        data = json.loads(archive.read(meta_entry).decode('utf-8'))
        require(isinstance(data, dict))
        series = book_id(str(data.get('seriesId', '')))
        volume = book_id(str(data.get('volumeId', '')))
        stock = data.get('stock', 'OWNED')
        require(stock in ('OWNED', 'OTHER'))
        return (series, volume), stock
    container = xml(archive, 'META-INF/container.xml')
    rootfile, = container.findall('./{*}rootfiles/{*}rootfile')
    name = rootfile.attrib['full-path']
    require(name.lower().endswith('.opf') and not name.startswith('/') and '..' not in name.split('/'))
    package = xml(archive, name)
    metadata, = package.findall('./{*}metadata')
    nodes = metadata.findall('{*}identifier')
    if any(node.get('id', '').casefold() == 'kbookid' or
           (node.get('id', '').casefold() == 'ksbn' and '-' in (node.text or '')) for node in nodes):
        return legacy_identity(package, metadata, nodes)
    codes = [node.text for node in nodes if node.get('id') == 'KSBN']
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
            if name in ('.books-publish.lock', '.DS_Store', '.noxml', 'details.json',
                        'ComicInfo.xml', 'metadata.opf', '.books-manga-root'):
                continue
            if name.lower() in ('cover.jpg', 'cover.jpeg', 'cover.png', 'cover.webp'):
                continue
            require(path.suffix.lower() in ('.cbz', '.epub'))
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
        legacy_works = set()
        confirmed_works = set()
        for path in files:
            with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as stream, zipfile.ZipFile(stream) as archive:
                (series, volume), stock = identifiers(archive)
            if stock == 'LEGACY':
                legacy_works.add(series)
                stock = 'AMBIGUOUS'
            elif stock == 'OWNED':
                confirmed_works.add(series)
            if series is not None and series != book:
                continue
            if series is None:
                entries.manual_only = True
            if volume is None:
                entries.unresolved = True
                entries.manual_only = True
                continue
            entries[volume] = 'AMBIGUOUS' if volume in entries else stock
        if not legacy_works.issubset(confirmed_works):
            entries.unresolved = entries.manual_only = True
        require(files == census(root) and identity == shelf_identity(root))
        return entries
    except (OSError, KeyError, ValueError, RuntimeError, ElementTree.ParseError, zipfile.BadZipFile):
        return None
