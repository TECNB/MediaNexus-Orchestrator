import os
import re
import socket
import stat
from pathlib import Path

from ..novels import owner
from . import checks


def endpoint(source):
    if source == 'ZLIBRARY':
        path = owner.socket_path()
    elif source == 'KXO':
        path = Path(os.environ['BOOKS_KXO_SOCKET_DIR']) / 'kxo.sock'
    else:
        raise ValueError('unknown browser source')
    directory = path.parent
    info = directory.lstat()
    if (not directory.is_absolute() or directory.resolve() != directory or not stat.S_ISDIR(info.st_mode)
            or info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o700):
        raise ValueError('unsafe browser socket directory')
    return path


def request(source, action, value=None):
    path = endpoint(source)
    info = path.lstat()
    if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o600:
        raise ValueError('unsafe browser socket')
    with socket.socket(socket.AF_UNIX) as connection:
        connection.settimeout(5 if action == 'health' else 40)
        connection.connect(str(path))
        with connection.makefile('rwb') as stream:
            owner.send(stream, [action, value])
            reply = owner.read(stream, 8 * 1024 * 1024)
    if isinstance(reply, dict) and reply.get('ok') is False:
        failure = checks.Failure(reply.get('code'), reply.get('status') if source == 'ZLIBRARY' else None)
        if source == 'KXO' and set(reply) == {'ok', 'code', 'kxo_stage', 'kxo_detail'}:
            stage = {'status': 'LOGIN', 'search': 'SEARCH'}.get(action)
            if stage == reply['kxo_stage']:
                failure.kxo_detail = checks.kxo_detail(source, stage, failure.code, reply['kxo_detail'])
        raise failure
    if not isinstance(reply, dict) or reply.get('ok') is not True:
        raise ValueError('browser unavailable')
    return reply['result']


def kxo_query(action, value):
    if action == 'status' and value is None:
        return {}
    if action == 'search' and isinstance(value, str) and re.fullmatch(r'[^/\\\x00-\x1f\x7f]{1,80}', value) and value.strip():
        return {'query': value.strip()}
    if action == 'volumes' and isinstance(value, str) and re.fullmatch('[1-9][0-9]{0,11}', value):
        return {'bookId': value}
    raise ValueError('unsupported manga query')


def manga_request(action, payload):
    value = payload.get('query') if action == 'search' else payload.get('bookId')
    expected = kxo_query(action, value)
    if set(expected) != set(payload):
        raise ValueError('unexpected manga fields')
    try:
        result = request('KXO', action, value)
        if not isinstance(result, dict):
            raise ValueError('invalid manga response')
        return result
    except checks.Failure as error:
        if action == 'status':
            return dict(available=False, message=str(error))
        raise
    except (OSError, ValueError, KeyError, owner.browser.Unavailable):
        if action == 'status':
            return dict(available=False, message='漫画专属浏览器未连接')
        raise ValueError('漫画专属浏览器不可用') from None
