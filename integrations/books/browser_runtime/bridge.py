import os
import re
import socket
import stat
from pathlib import Path

from ..manga import is_candidate_id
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
        connection.settimeout({'health': 5, 'authorize': 85}.get(action, 40))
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
    if (action == 'volumes' and isinstance(value, dict) and set(value) == {'candidateId'}
            and is_candidate_id(value['candidateId'])):
        return value
    raise ValueError('unsupported manga query')


def ingest_approved():
    path = endpoint('KXO').parent / 'manual-ingest'
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as marker:
        info = os.fstat(marker.fileno())
        return (stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
                and stat.S_IMODE(info.st_mode) == 0o444 and marker.read(32) == b'KXO_MANUAL_ONLY\n')


def authorize_volume(item):
    result = request('KXO', 'authorize', item)
    if not isinstance(result, str):
        raise ValueError('未确认漫画授权')
    return result


def handle(action, payload):
    from .. import manga
    if action == 'download':
        return manga.download(payload, authorize_volume)
    if action == 'receipt':
        return manga.receipt(payload)
    return manga_request(action, payload)


def manga_request(action, payload):
    value = payload.get('query') if action == 'search' else payload.get('bookId')
    if action == 'volumes' and 'candidateId' in payload:
        value = payload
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
