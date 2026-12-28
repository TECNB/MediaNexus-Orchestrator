import fcntl
import json
import os
import re
import secrets
import tempfile
import zipfile
from pathlib import Path

from . import epub, shelf


def report():
    return dict(documents=0, images=0, checks=[], changes=[], issues=[], rechecked=False)


def result(state):
    return {key: state[key] for key in ('status', 'message', 'artifactId', 'details')}


def read_state(path):
    state = json.loads(path.read_text('utf-8'))
    if state.get('libraryVerified') is not True or state.get('library') not in ('manga', 'novels'):
        if state['status'] in ('READY', 'PUBLISHED', 'DONE') or state.get('destination'):
            state.update(status='REVIEW', message='检查记录缺少已核实的书库类型，请核对原件和落点')
        return state
    if state.get('destination') and state['status'] in ('READY', 'FAILED') and shelf.published(state):
        state.update(status='PUBLISHED', message='已核实书库文件，等待书架确认')
    return state


def check(file, state):
    epub.require(not file.is_symlink() and file.is_file() and 0 < file.stat().st_size <= 1024**3)
    original = shelf.fingerprint(file)
    state['originalHash'] = original
    details = state['details']
    with zipfile.ZipFile(file) as archive:
        edits, hashes = epub.inspect(archive, state, details)
        if details['changes']:
            with tempfile.NamedTemporaryFile(dir=file.parent) as temp:
                epub.rewrite(archive, edits, temp)
                temp.flush()
                second = report()
                with zipfile.ZipFile(temp.name) as copy:
                    _, after = epub.inspect(copy, state, second)
                epub.require(hashes == after and not second['changes'])
                details.update(rechecked=True, issues=second['issues'])
                details['checks'].append('副本已复验，原件保留，逐页正文摘要未变')
                fixed = file.parent / ('fixed-' + shelf.fingerprint(Path(temp.name)) + '.epub')
                try:
                    os.link(temp.name, fixed)
                except FileExistsError:
                    epub.require(shelf.fingerprint(fixed) == shelf.fingerprint(Path(temp.name)))
                state['artifactId'] = fixed.name
    epub.require(original == shelf.fingerprint(file))
    state['sha256'] = shelf.fingerprint(file.parent / state['artifactId'])
    if 'library' in state:
        state['libraryVerified'] = True
    if details['issues']:
        state.update(status='REVIEW', message='需核对同版资料，暂不入库')
    else:
        state.update(status='READY', message='副本复验通过' if details['rechecked'] else '文件检查通过')


def advance(action, payload, folder, record):
    artifact = payload['artifactId']
    epub.require(re.fullmatch(r'[A-Za-z0-9_-]{1,180}\.epub', artifact))
    epub.require(payload['source'] in ('ZLIBRARY', 'LIGHT_NOVEL', 'QUARK', 'KXO'))
    epub.require(type(payload['replaceExisting']) is bool and not record.is_symlink())
    state = read_state(record) if record.exists() else None

    def save():
        shelf.atomic_json(record, state)

    if state:
        epub.require(state['source'] == payload['source'] and artifact in (state['original'], state['artifactId']))
        epub.require(state['replaceExisting'] == payload['replaceExisting'])
        if state.get('destination') and state.get('libraryVerified') is not True:
            return result(state)
        if state['status'] == 'DONE' or (action != 'refresh' and state['status'] == 'PUBLISHED'):
            return result(state)
    else:
        epub.require(artifact == payload['itemId'].replace(':', '-') + '.epub')
    if action == 'inspect':
        original = state['original'] if state else artifact
        state = dict(itemId=payload['itemId'], source=payload['source'], original=original, artifactId=original, details=report(),
                     replaceExisting=payload['replaceExisting'], publication=secrets.token_hex(16))
        try:
            check(folder / original, state)
        except Exception:
            state.pop('library', None)
            state.pop('comicIdentity', None)
            state.pop('libraryVerified', None)
            state.update(status='FAILED', message='文件无法安全读取或复验失败，未入库', artifactId=original)
            state['details']['changes'] = []
    elif action == 'publish':
        if state and state['status'] == 'REVIEW' and state.get('libraryVerified') is not True:
            return result(state)
        epub.require(state and state['status'] == 'READY' and artifact == state['artifactId'])
        file = folder / artifact
        if shelf.fingerprint(file) != state['sha256']:
            state.update(status='FAILED', message='检查后文件已变化，请重新检查')
        elif state['replaceExisting']:
            state.update(status='REVIEW', message='无法确认进度、书签和批注能保留，已停止升级')
        else:
            try:
                if shelf.publish(file, state, save):
                    state.update(status='PUBLISHED', message='已保存，等待书架确认')
                else:
                    state.update(status='REVIEW', message='书架已有相同书名、版本或卷次，未覆盖')
            except Exception:
                state.update(status='FAILED', message='无法确认书库写入结果，请先核对书库')
    elif action == 'refresh':
        epub.require(state and state['status'] == 'PUBLISHED' and artifact == state['artifactId'])
        try:
            if shelf.visible(state, save):
                state.update(status='DONE', message='漫画已收录，首页可读取' if state['source'] == 'KXO' else '书架已可见')
            else:
                state.update(message='等待书架索引确认；只需重试刷新')
        except Exception:
            state.update(message='无法确认书架可见性，只需重试刷新')
    save()
    return result(state)


def handle(action, payload):
    if action not in ('status', 'detail', 'inspect', 'publish', 'refresh'):
        raise ValueError('不支持的检查操作')
    try:
        root = shelf.directory('BOOKS_STAGING_ROOT')
        if action == 'status':
            roots = [root, shelf.shelf('manga'), shelf.shelf('novels'), shelf.directory('BOOKS_REFRESH_ROOT')]
            read_only = os.environ.get('BOOKS_READ_ONLY') == 'true'
            epub.require(all(os.access(path, os.R_OK | os.X_OK) for path in roots))
            writable = (root,) if read_only else roots
            if read_only and os.environ.get('BOOKS_KXO_MANUAL_INGEST') == 'true':
                writable = (root, roots[1], roots[3])
                epub.require(not os.access(roots[2], os.W_OK))
            epub.require(all(os.access(path, os.W_OK) for path in writable))
            epub.require(all(not path.is_relative_to(other) for index, path in enumerate(roots)
                             for position, other in enumerate(roots) if index != position))
            return dict(available=True, message='书架目录只读可用' if read_only else '暂存、书库和刷新目录可用')
        task = payload['taskId']
        epub.require(re.fullmatch('[A-Za-z0-9_-]{1,128}', task))
        folder = root / task
        records = folder / '.inspection'
        epub.require(not folder.is_symlink() and not records.is_symlink())
        if action == 'detail':
            epub.require(set(payload) == {'taskId'})
            items = []
            for path in sorted(records.glob('*.json')):
                epub.require(not path.is_symlink())
                state = read_state(path)
                items.append(dict(itemId=state['itemId'], status=state['status'], message=state['message'], details=state['details']))
            return dict(items=items)
        epub.require(set(payload) == {'taskId', 'itemId', 'artifactId', 'replaceExisting', 'source'})
        item = payload['itemId']
        epub.require(re.fullmatch('[A-Za-z0-9_:-]{1,200}', item) and folder.is_dir())
        records.mkdir(mode=0o700, exist_ok=True)
        record = records / (epub.digest(item) + '.json')
        with os.fdopen(os.open(records / 'lock', os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600), 'w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            return advance(action, payload, folder, record)
    except Exception:
        if action == 'status':
            return dict(available=False, message='暂存、书库或刷新目录不可用')
        if action == 'detail':
            raise ValueError('无法读取检查记录') from None
        return dict(status='FAILED', message='暂存区、文件或阶段凭据无效', artifactId='', details=report())
