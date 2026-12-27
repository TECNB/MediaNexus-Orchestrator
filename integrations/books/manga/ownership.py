import fcntl
import os
import re
import stat
from contextlib import contextmanager
from pathlib import Path

from .catalog import require


def mount_identity(root):
    require(root.is_absolute() and root != Path('/') and root.resolve(strict=True) == root and root.is_dir())
    mounts = []
    for line in Path('/proc/self/mountinfo').read_text('utf-8').splitlines():
        fields = line.split()
        path = re.sub(r'\\([0-7]{3})', lambda match: chr(int(match[1], 8)), fields[4])
        if path == str(root):
            mounts.append(fields[0])
    require(len(mounts) == 1)
    info = root.stat()
    return mounts[0], info.st_dev, info.st_ino


@contextmanager
def exclusive_profile():
    root = Path(os.environ['KXO_PROFILE'])
    identity = mount_identity(root)
    require(root.stat().st_uid == os.geteuid() and not root.stat().st_mode & 0o077)
    for key in ('BOOKS_MANGA_ROOT', 'BOOKS_STAGING_ROOT'):
        other = Path(os.environ[key]).resolve(strict=True)
        require(root != other and root not in other.parents and other not in root.parents)
    marker = root / '.kxo-worker-owner'
    with os.fdopen(os.open(marker, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as lease:
        info = os.fstat(lease.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == os.geteuid()
                and not info.st_mode & 0o077 and lease.read(64) == b'kxo-worker-exclusive-v1\n')
        fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(os.path.samestat(info, marker.lstat()) and mount_identity(root) == identity)
        for name in ('SingletonLock', 'SingletonSocket', 'SingletonCookie', 'DevToolsActivePort'):
            try:
                (root / name).lstat()
            except FileNotFoundError:
                continue
            raise ValueError('漫画专用浏览器未完成交接')
        require(stat.S_ISREG((root / 'Local State').lstat().st_mode))
        require(stat.S_ISDIR((root / 'Default').lstat().st_mode))
        yield root
