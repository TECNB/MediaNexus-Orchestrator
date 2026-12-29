import fcntl
import hashlib
import json
import os
import shutil
import tempfile
import zipfile
from pathlib import Path

from . import refresh
from .epub import digest, normalized, package, require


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


def metadata(path):
    with zipfile.ZipFile(path) as archive:
        return {key: normalized(value) for key, value in package(archive)[2].items()}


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
    return (book['title'] == old['title'] or book['identifier'] == old['identifier']
            or (book['series'] and book['volume'] and book['series'] == old['series']
                and book['volume'] == old['volume']))


def locate_novel_replacement(root, book):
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
    folder = root / digest(book['title'])
    return folder, folder / (digest(book['title']) + '.epub')


def locate(root, book, state):
    folders = set()
    manga = state['library'] == 'manga'
    if manga:
        from ..manga.inventory import identifiers
        series, volume = state['comicIdentity']
    for folder, dirs, files in os.walk(root, onerror=raise_error):
        require(not any((Path(folder) / name).is_symlink() for name in dirs))
        for name in files:
            path = Path(folder) / name
            if path.suffix.lower() != '.epub':
                continue
            require(not path.is_symlink() and path.is_file())
            if manga:
                with zipfile.ZipFile(path) as archive:
                    (old_series, old_volume), _ = identifiers(archive)
                if old_series == series:
                    if old_volume == volume:
                        return None
                    folders.add(path.parent)
                continue
            old = metadata(path)
            require(old['title'])
            if _novel_matches(book, old):
                return None
    if len(folders) > 1:
        return None
    if folders:
        return folders.pop()
    return root / digest('KXO:' + series if manga else book['title'])


def raise_error(error):
    raise error


def publish(file, state, save):
    require(state.get('libraryVerified') is True)
    root = shelf(state['library'])
    require(not file.resolve().is_relative_to(root))
    book = metadata(file)
    identity = digest(book['title'])
    if state['library'] == 'manga':
        from ..manga.inventory import identifiers
        with zipfile.ZipFile(file) as archive:
            (series, volume), stock = identifiers(archive)
        require(stock == 'OWNED' and state['comicIdentity'] == [series, volume])
        identity = f'KXO-{series}-{int(volume):012d}'
    with os.fdopen(os.open(root / '.books-publish.lock', os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600), 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if state['source'] == 'KXO':
            from ..manga.inventory import inventory
            current = inventory(series)
            if current is None or current.get(volume, 'MISSING') != 'MISSING':
                return False
        replace_novel = state['library'] == 'novels' and state.get('replaceExisting') is True
        if replace_novel:
            folder, target = locate_novel_replacement(root, book)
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
        folder = locate(root, book, state)
        if folder is None:
            return False
        target = folder / (identity + '.epub')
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
    return path.exists() and fingerprint(path) == state['sha256']


def visible(state, save):
    require(published(state))
    root = shelf(state['library'])
    path = Path(state['destination'])
    queue = directory('BOOKS_REFRESH_ROOT')
    stage = directory('BOOKS_STAGING_ROOT')
    require(all(not queue.is_relative_to(other) and not other.is_relative_to(queue) for other in (root, stage)))
    relative = path.relative_to(root)
    service_name = refresh.SERVICES[state['library']][0]
    if f'BOOKS_{service_name}_LIBRARY_ID' not in os.environ:
        return False
    binding = refresh.Library(state['library'], relative, path.stat().st_size).binding
    require(state.get('libraryBinding', binding) == binding)
    state['libraryBinding'] = binding
    save()
    verify_first = state['source'] == 'KXO'
    if verify_first:
        require(state['library'] == 'manga')
    if not refresh.confirm(state['library'], relative, path.stat().st_size,
                           verify_first_page=verify_first, sync_suwayomi=verify_first):
        return False
    require(published(state))
    return True
