import fcntl
import hashlib
import json
import os
import re
import shutil
import tempfile
import unicodedata
import zipfile
from pathlib import Path

from . import cbz, refresh
from .epub import digest, normalized, package, require


VOLUME_RE = re.compile(r'^(?:第\s*0*(\d+)\s*卷|卷\s*0*(\d+)|0*(\d+)\s*卷)$')
TITLE_SPLIT_RE = re.compile(r'^(.+?)\s+((?:第\s*\d+\s*[卷话話]|卷\s*\d+|话\s*\d+[\d-]*))$')


def safe_name(text, fallback, max_len=80):
    raw = str(text or '')
    cleaned = re.sub(r'[\x00-\x1f\x7f]', '', raw)
    cleaned = re.sub(r'[\\/:"*?<>|]+', ' ', cleaned)
    cleaned = re.sub(r'\.{2,}', ' ', cleaned)
    cleaned = ' '.join(cleaned.split()).strip('. ')
    if len(cleaned) > max_len:
        cleaned = cleaned[:max_len].rstrip('. ')
    if not cleaned or cleaned in ('.', '..'):
        return fallback
    return cleaned


def format_volume_name(label, volume_id):
    cleaned = safe_name(label, '')
    if cleaned:
        norm = unicodedata.normalize('NFKC', cleaned)
        match = VOLUME_RE.fullmatch(norm)
        if match:
            num = next(int(group) for group in match.groups() if group is not None)
            return f'卷{num:02d}'
        return cleaned
    return f'卷-{volume_id}'


def _manga_names(raw_book, volume_id):
    raw_series = (raw_book.get('series') or '').strip()
    raw_title = (raw_book.get('title') or '').strip()
    raw_volume = (raw_book.get('volume') or '').strip()
    if raw_series:
        series_title = raw_series
        label = raw_title
        if label.startswith(series_title):
            suffix = label[len(series_title):].lstrip(' -_·:：')
            if suffix:
                label = suffix
            elif re.fullmatch(r'\d+(?:\.0+)?', raw_volume):
                label = f'卷{int(float(raw_volume)):02d}'
    else:
        match = TITLE_SPLIT_RE.fullmatch(raw_title)
        if match:
            series_title, label = match.group(1).strip(), match.group(2).strip()
        else:
            series_title = raw_title
            label = f'卷{int(float(raw_volume)):02d}' if re.fullmatch(r'\d+(?:\.0+)?', raw_volume) else ''
    volume_name = format_volume_name(label, volume_id)
    return series_title, volume_name, label or volume_name


def fingerprint(path):
    require(not path.is_symlink() and path.is_file())
    result = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024**2), b''):
            result.update(chunk)
    return result.hexdigest()


def directory(key):
    path = Path(os.environ[key])
    require(path.is_absolute() and path.is_dir() and not path.is_symlink())
    return path.resolve()


def atomic_json(path, value):
    with tempfile.NamedTemporaryFile(dir=path.parent, mode='w', delete=False) as stream:
        json.dump(value, stream, ensure_ascii=False)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(stream.name, path)


def raw_metadata(path):
    with zipfile.ZipFile(path) as archive:
        return package(archive)[2]


def metadata(path):
    return {key: normalized(value) for key, value in raw_metadata(path).items()}


def shelf(target):
    root = directory({'manga': 'BOOKS_MANGA_ROOT', 'novels': 'BOOKS_NOVEL_ROOT'}[target])
    stage = directory('BOOKS_STAGING_ROOT')
    other_key = 'BOOKS_NOVEL_ROOT' if target == 'manga' else 'BOOKS_MANGA_ROOT'
    if other_key in os.environ:
        other = directory(other_key)
        require(not root.is_relative_to(other) and not other.is_relative_to(root))
    require(not stage.is_relative_to(root) and not root.is_relative_to(stage))
    return root


def _novel_matches(book, old):
    return (book['title'] == old['title']
            or (book['series'] and book['volume'] and book['series'] == old['series']
                and book['volume'] == old['volume']))


def _new_novel_folder(root, book, raw_book=None):
    raw_title = (raw_book or {}).get('title') or ''
    raw_creator = (raw_book or {}).get('creator') or ''
    fallback = digest(book['title'])[:12]
    base = safe_name(raw_title, fallback)
    folder = root / base
    if folder.exists():
        creator_tag = safe_name(raw_creator, '')
        suffix = creator_tag if creator_tag else digest(book['title'] + '|' + book.get('creator', ''))[:8]
        folder = root / f'{base}-{suffix}'
    return folder, safe_name(raw_title, fallback)


def locate_novel_replacement(root, book, raw_book=None):
    matches = []
    for folder, dirs, files in os.walk(root, onerror=raise_error):
        require(not any((Path(folder) / name).is_symlink() for name in dirs))
        for name in files:
            path = Path(folder) / name
            if path.suffix.lower() != '.epub':
                continue
            require(not path.is_symlink() and path.is_file())
            old = metadata(path)
            require(old['title'])
            if _novel_matches(book, old):
                matches.append(path)
    if len(matches) > 1:
        return None, None
    if len(matches) == 1:
        return matches[0].parent, matches[0]
    folder, filename = _new_novel_folder(root, book, raw_book)
    return folder, folder / (filename + '.epub')


def locate(root, book, state, raw_book=None):
    folders = set()
    manga = state['library'] == 'manga'
    if manga:
        from ..manga.inventory import identifiers
        series, volume = state['comicIdentity']
    for folder, dirs, files in os.walk(root, onerror=raise_error):
        require(not any((Path(folder) / name).is_symlink() for name in dirs))
        for name in files:
            path = Path(folder) / name
            suffix = path.suffix.lower()
            if manga:
                if suffix not in ('.cbz', '.epub'):
                    continue
                require(not path.is_symlink() and path.is_file())
                with zipfile.ZipFile(path) as archive:
                    (old_series, old_volume), _ = identifiers(archive)
                if old_series == series:
                    if old_volume == volume:
                        return None
                    folders.add(path.parent)
                continue
            if suffix != '.epub':
                continue
            require(not path.is_symlink() and path.is_file())
            old = metadata(path)
            require(old['title'])
            if _novel_matches(book, old):
                return None
    if len(folders) > 1:
        return None
    if folders:
        return folders.pop()
    if manga:
        series_title = _manga_names(raw_book or {}, volume)[0]
        folder_name = safe_name(series_title, digest('KXO:' + series)[:12])
        candidate = root / folder_name
        if candidate.exists():
            candidate = root / f'{folder_name}-{series}'
        return candidate
    return _new_novel_folder(root, book, raw_book)[0]


def raise_error(error):
    raise error


def publish(file, state, save):
    require(state.get('libraryVerified') is True)
    root = shelf(state['library'])
    require(not file.resolve().is_relative_to(root))
    raw_book = raw_metadata(file)
    book = {key: normalized(value) for key, value in raw_book.items()}
    if state['library'] == 'manga':
        from ..manga.inventory import identifiers
        with zipfile.ZipFile(file) as archive:
            (series, volume), stock = identifiers(archive)
        require(stock == 'OWNED' and state['comicIdentity'] == [series, volume])
    with os.fdopen(os.open(root / '.books-publish.lock', os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600), 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if state['source'] == 'KXO':
            from ..manga.inventory import inventory
            current = inventory(series)
            if current is None or current.get(volume, 'MISSING') != 'MISSING':
                return False
        if state['library'] == 'manga':
            folder = locate(root, book, state, raw_book)
            if folder is None:
                return False
            series_title, chapter_name, volume_label = _manga_names(raw_book, volume)
            target = folder / (chapter_name + '.cbz')
            if target.exists():
                chapter_name = f'{chapter_name}-{volume}'
                target = folder / (chapter_name + '.cbz')
            require(not folder.is_symlink() and not target.is_symlink())
            if target.exists():
                return False
            if not folder.exists():
                folder.mkdir(parents=True, exist_ok=True)
            os.chmod(folder, 0o775)
            state['destination'] = str(target)
            state['seriesFolder'] = folder.name
            state['chapterName'] = chapter_name
            save()
            cbz.convert_to_cbz(file, target, {
                'source': state['source'],
                'seriesId': series,
                'volumeId': volume,
                'title': series_title or folder.name,
                'label': volume_label,
                'sourceSha256': state['sha256'],
            })
            state['destinationSha256'] = fingerprint(target)
            save()
            return True
        replace_novel = state['library'] == 'novels' and state.get('replaceExisting') is True
        if replace_novel:
            folder, target = locate_novel_replacement(root, book, raw_book)
            if folder is None:
                return False
            require(not folder.is_symlink() and not target.is_symlink())
            if not folder.exists():
                folder.mkdir()
                folder.chmod(0o755)
            state['destination'] = str(target)
            save()
            temp_path = None
            try:
                with tempfile.NamedTemporaryFile(dir=folder, suffix='.part', delete=False) as temp:
                    temp_path = Path(temp.name)
                    with file.open('rb') as stream:
                        shutil.copyfileobj(stream, temp)
                    temp.flush()
                    os.fsync(temp.fileno())
                require(fingerprint(temp_path) == state['sha256'])
                os.chmod(temp_path, 0o644)
                os.replace(temp_path, target)
                temp_path = None
            finally:
                if temp_path is not None:
                    temp_path.unlink(missing_ok=True)
            return True
        folder = locate(root, book, state, raw_book)
        if folder is None:
            return False
        filename = safe_name(raw_book.get('title') or '', digest(book['title'])[:12])
        target = folder / (filename + '.epub')
        require(not folder.is_symlink() and not target.is_symlink())
        if target.exists():
            return False
        if not folder.exists():
            folder.mkdir()
            folder.chmod(0o755)
        state['destination'] = str(target)
        save()
        with tempfile.NamedTemporaryFile(dir=folder, suffix='.part') as temp:
            with file.open('rb') as stream:
                shutil.copyfileobj(stream, temp)
            temp.flush()
            os.fsync(temp.fileno())
            require(fingerprint(Path(temp.name)) == state['sha256'])
            os.chmod(temp.name, 0o644)
            os.link(temp.name, target)
        return True


def published(state):
    require(state.get('libraryVerified') is True)
    root = shelf(state['library'])
    path = Path(state['destination'])
    require(path.resolve().is_relative_to(root) and not path.parent.is_symlink())
    if not path.exists():
        return False
    if path.suffix.lower() == '.cbz':
        expected = state.get('destinationSha256')
        return bool(expected) and fingerprint(path) == expected
    return fingerprint(path) == state['sha256']


def visible(state, save):
    require(published(state))
    root = shelf(state['library'])
    path = Path(state['destination'])
    queue = directory('BOOKS_REFRESH_ROOT')
    stage = directory('BOOKS_STAGING_ROOT')
    require(all(not queue.is_relative_to(other) and not other.is_relative_to(queue) for other in (root, stage)))
    if state['library'] == 'manga':
        if 'BOOKS_AUTH_ROOT' not in os.environ or not (refresh.auth_root() / 'suwayomi.json').is_file():
            return False
        from . import suwayomi
        if not suwayomi.confirm_local(state):
            return False
        require(published(state))
        return True
    relative = path.relative_to(root)
    service_name = refresh.SERVICES[state['library']][0]
    if f'BOOKS_{service_name}_LIBRARY_ID' not in os.environ:
        return False
    binding = refresh.Library(state['library'], relative, path.stat().st_size).binding
    require(state.get('libraryBinding', binding) == binding)
    state['libraryBinding'] = binding
    save()
    if not refresh.confirm(state['library'], relative, path.stat().st_size):
        return False
    require(published(state))
    return True
