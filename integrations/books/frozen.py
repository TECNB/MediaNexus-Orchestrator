import fcntl
import hashlib
import json
import os
import re
import stat
from datetime import datetime
from uuid import UUID

if __package__:
    from . import maintenance_db
else:
    import maintenance_db


RECORD = '.books-kxo-frozen'
FORWARD = '.books-kxo-forward-v1'
PRESERVED = '420cb00f-cef6-4e02-9c0e-36f7b0538d39'
ORIGIN = ['4dc1ccaef754d82ed9f2edee76661a48f6a5cac6', 'efcad19f9dd00326415ff872a07f64c81a6da0e6']
PRIVACY = ['3dad980546fb219af094a914d9844ca05bdb4332', 'ee4f9ca57526d7291d65bd8e9f50876287677fd2']
RUNNING = ['0f53b55aa05a16e24ac3b097357858327754423b', PRIVACY[1]]
BASE = 'ef98da5615ee63e200f84ab26958a514124a3cdd'
WEB_BASE = 'd0e2cd681062f2a27b8448d6237353a42b4e13d4'
MODES = ('INGEST_DISABLE', 'MAINT_DETACH', 'MAINT_RECOVER', 'MAINT_RETIRE', 'KXO_SMOKE',
         'KXO_PREPARE', 'KXO_MANUAL', 'KXO_FINISH', 'KXO_ROLLBACK', 'INGEST_ENABLE')


def task():
    value = os.environ.get('BOOKS_PRESERVE_TASK', '')
    if value and str(UUID(value)) != value:
        raise RuntimeError('invalid frozen task')
    return value


def require(condition):
    if not condition:
        raise RuntimeError('unverified frozen KXO evidence')


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


def evidence(root, identity):
    folder = root / identity
    require(str(UUID(identity)) == identity and folder.resolve(strict=True) == folder)
    info = folder.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == info.st_gid == 1001
            and stat.S_IMODE(info.st_mode) == 0o700 and info.st_dev == root.stat().st_dev)
    entries = set(folder.iterdir())
    markers = [path for path in entries if path.suffix == '.sent']
    require(len(markers) == 1)
    sent, = markers
    require(re.fullmatch(r'KXO-[1-9][0-9]{0,11}-[1-9][0-9]{0,11}\.sent', sent.name))
    item = sent.stem.replace('-', ':')
    intent = folder / ('.intent-' + digest(item))
    require(entries == {intent, sent})
    def stamp(entry):
        return [entry.st_dev, entry.st_ino, entry.st_ctime_ns, entry.st_mtime_ns]
    stamps = [stamp(info)]
    for path, size in ((intent, 64), (sent, 0)):
        entry = path.lstat()
        require(stat.S_ISREG(entry.st_mode) and entry.st_nlink == 1 and entry.st_size == size
                and entry.st_uid == entry.st_gid == 1001 and stat.S_IMODE(entry.st_mode) == 0o600
                and entry.st_dev == info.st_dev)
        stamps.append(stamp(entry))
    expected = digest(dict(taskId=identity, itemId=item, source='KXO', replaceExisting=False))
    require(intent.read_bytes() == expected.encode('ascii'))
    return item, digest([identity, item, stamps, expected])


def snapshot(api, java, image=None):
    identity = task()
    api.check_stage()
    entries = set(api.KXO_STAGE.iterdir())
    for path in entries:
        if path.name == identity:
            continue
        info = path.lstat()
        require(path.name in ('.lock-manga', '.lock-quark', '.lock-inspection', '.lock-novels')
                and stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size == 0
                and info.st_uid == info.st_gid == 1001 and stat.S_IMODE(info.st_mode) == 0o600)
    item, proof = evidence(api.KXO_STAGE, identity)
    database = maintenance_db.check_database(api, java, frozen=(identity, item), image=image)
    require(entries == set(api.KXO_STAGE.iterdir()) and evidence(api.KXO_STAGE, identity) == (item, proof))
    return digest([proof, database])


def protected(path):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
            and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size < (32768 if path.name == FORWARD else 16384))
    return json.loads(path.read_bytes())


def check_forward_tree(api, target):
    require(target[1] == PRIVACY[1] and re.fullmatch('[0-9a-f]{40}', target[0]))
    for index, name in enumerate(('MediaNexus-Orchestrator', 'MediaNexus')):
        git = ('git', '--no-replace-objects', '-C', str(api.ROOT / name))
        require(api.run(*git, 'rev-list', '-1', '--parents', PRIVACY[index]).split() == [PRIVACY[index], ORIGIN[index]])
        require(api.run(*git, 'rev-parse', 'origin/main') == target[index]
                and not api.run(*git, 'status', '--porcelain', '--ignored'))
    git = ('git', '--no-replace-objects', '-C', str(api.ROOT / 'MediaNexus-Orchestrator'))
    require(api.run(*git, 'rev-list', '-1', '--parents', target[0]).split() == [target[0], PRIVACY[0]])
    require(set(api.run(*git, 'diff', '--no-renames', '--name-only', PRIVACY[0], target[0]).splitlines()) == {
        'integrations/books/' + path for path in ('frozen.py', 'install.py', 'test_frozen.py', 'browser_runtime/README.md')})


def compare_original(original, record):
    require(original['phase'] == 'ACTIVE' and original['task'] == PRESERVED and original['old_exited'] is True
            and not {'verified', 'readonly_java', 'gate', 'enabled_java'}.intersection(original))
    expected = original.copy()
    if 'verified' in record:
        require(re.fullmatch('[a-f0-9]{64}', record['verified']))
        expected['verified'] = record['verified']
    if record['phase'] == 'RELEASING':
        prior = record['readonly_java']
        require('verified' in expected and re.fullmatch('[a-f0-9]{64}', record['gate'])
                and isinstance(prior, list) and len(prior) == 3 and re.fullmatch('[a-f0-9]{64}', prior[0])
                and re.fullmatch(r'\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{1,9}Z', prior[1])
                and re.fullmatch('sha256:[a-f0-9]{64}', prior[2]))
        expected.update(phase='RELEASING', readonly_java=prior, gate=record['gate'])
    require(digest(record) == digest(expected))


def forward(api, record):
    receipt = protected(api.SITE / FORWARD)
    target = api.maintenance.versions(api)
    compare_original(receipt['original'], record)
    require(task() == PRESERVED and record['versions'] == ORIGIN and receipt['target'] == target
            and evidence(api.KXO_STAGE, PRESERVED)[0] == 'KXO:20246:1001')
    check_forward_tree(api, target)
    return receipt


def target_versions(api, record):
    if task() == PRESERVED:
        return forward(api, record)['target']
    require(record['versions'] == api.maintenance.versions(api))
    return record['versions']


def read(api):
    record = protected(api.SITE / RECORD)
    require(record['phase'] == 'ACTIVE' and record['old_exited'] is True and record['task'] == task())
    target_versions(api, record)
    return record


def readonly(java, *, manual=False):
    env = java['Config']['Env']
    for key, expected in [('BOOKS_READ_ONLY', ['true']), ('BOOKS_MANGA_CRON', ['-']),
                          ('BOOKS_KXO_MANUAL_INGEST', ['true'] if manual else [])]:
        require([value.split('=', 1)[1] for value in env if value.startswith(key + '=')] == expected)
    require(not any(value.startswith(('MEDIANEXUS_BOOKS_', 'SPRING_APPLICATION_JSON=', 'SPRING_CONFIG_')) for value in env))


def check_config(api, *, generation=None):
    config = json.loads(api.run(*api.COMPOSE, 'config', '--format', 'json', timeout=12))
    env = config['services'][api.JAVA]['environment']
    require(env.get('BOOKS_KXO_THAW') == generation)
    readonly({'Config': {'Env': [key + '=' + str(value) for key, value in env.items()]}}, manual=generation is not None)


def check_run(api, record, java, *, baseline=False):
    if record['versions'] != ORIGIN or task() != PRESERVED:
        require(java['Config']['Labels']['org.opencontainers.image.revision'] == record['versions'][0])
        return
    receipt = forward(api, record)
    rows = [java, api.live(api.WEB), api.docker('inspect', api.WORKER), api.docker('inspect', api.BROKER)]
    revisions = [row['Config']['Labels']['org.opencontainers.image.revision'] for row in rows]
    generations = [api.maintenance.generation(row) for row in rows]
    if baseline:
        require(revisions == [*ORIGIN, ORIGIN[0], ORIGIN[0]] and generations == receipt['running'])
        require('verified' not in record and not api.verify_consumers([]))
        require(all(row['State']['Health']['Status'] == 'healthy' for row in rows[2:]))
        require(all('BOOKS_' + name + '_ALLOW_SCAN=false' in rows[3]['Config']['Env'] for name in ('KOMGA', 'GRIMMORY')))
        require(receipt['config'] == [hashlib.sha256((api.SITE / name).read_bytes()).hexdigest()
                                      for name in ('compose.yaml', 'books.env', 'images.env')])
        api.maintenance.idle_worker(api)
    else:
        backend, web = receipt['target']
        require(revisions[:3] == [backend, web, backend])
        require(revisions[3] == backend or (revisions[3] == ORIGIN[0] and generations[3] == receipt['running'][3]))


def verify(api, java, *, baseline=False):
    record = read(api)
    readonly(java)
    check_run(api, record, java, baseline=baseline)
    require(list(maintenance_db.target(api, java)[2:]) == record['database']
            and snapshot(api, java) == record['proof'])
    return record


def guard(api, mode):
    if not task():
        require(not os.path.lexists(api.SITE / RECORD))
        return
    if mode == 'JAVA_UPGRADE':
        require(not os.path.lexists(api.SITE / RECORD))
        return
    require(mode in MODES)
    if task() == PRESERVED:
        require(mode in ('KXO_PREPARE', 'KXO_MANUAL', 'KXO_FINISH', 'KXO_ROLLBACK', 'INGEST_ENABLE'))
    record = verify(api, api.live(api.JAVA), baseline=mode != 'INGEST_ENABLE')
    require(('verified' in record) == (mode == 'INGEST_ENABLE'))
    if mode == 'INGEST_ENABLE':
        require(not os.path.lexists(archive(api)))
        check_owner(api, record, manual=False)


def forward_recovery(before, old, java, web):
    images = before['images.env']
    for service, image in (('JAVA', java), ('WEB', web)):
        key = ('WEBSITE_' + service + '_IMAGE=').encode()
        current = key + old[service].encode()
        require(images.splitlines().count(current) == 1 and images.count(current) == 1)
        images = images.replace(current, key + image.encode())
    return {**before, 'images.env': images}


def archive(api):
    return api.SITE / ('.books-kxo-thawed-' + task())


def save(api, record):
    api.atomic(api.SITE / RECORD, json.dumps(record, sort_keys=True).encode())
    api.maintenance.sync_directory(api.SITE)


def check_owner(api, record, *, manual):
    owner = api.retained_owner('KXO', phase=b'READY')
    ready = owner.accepted
    old = record['owner']
    require(old['revision'] == BASE and ready['revision'] == target_versions(api, record)[0] != BASE
            and ready['profile'] == old['profile'] and ready['old'] == old['old']
            and not set(ready['containers']).intersection(old['containers'])
            and ready['handoff'] == 'login-only-v1' and api.grant_present(owner) is manual)
    if 'verified' in record:
        require(record['verified'] == digest(ready))
    api.maintenance.check_work(api, [owner], manual=manual)
    api.maintenance.idle_owner(api, owner)
    return digest(ready)


def finish_verified(api):
    record = read(api)
    require('verified' not in record)
    record['verified'] = check_owner(api, record, manual=False)
    save(api, record)


def prepare_release(api, java_image):
    record = read(api)
    require('verified' in record and not os.path.lexists(archive(api)))
    check_owner(api, record, manual=True)
    current = api.live(api.JAVA)
    require(current['Image'] == java_image)
    api.java_upgrade.unique(api, current)
    record.update(phase='RELEASING', readonly_java=api.maintenance.generation(current), gate=os.urandom(32).hex())
    return record


def release(api, record, capability):
    generation = record['gate']
    current = api.live(api.JAVA)
    require(api.maintenance.generation(current) == record['readonly_java'])
    java_image = current['Image']
    save(api, record)
    config = api.SITE / 'books.env'
    api.atomic(config, config.read_bytes() + (capability + 'BOOKS_KXO_THAW=' + generation + '\n').encode())
    api.maintenance.sync_directory(api.SITE)
    check_config(api, generation=generation)
    api.switch(api.JAVA, java_image)
    finish_release(api, record)


def finish_release(api, record, *, preview=False, pin=None):
    require(record['phase'] == 'RELEASING' and not os.path.lexists(archive(api))
            and protected(api.SITE / RECORD) == record)
    generation = record['gate']
    previous, _, java_image = record['readonly_java']
    enabled = api.live(api.JAVA)
    readonly(enabled, manual=True)
    process = api.java_upgrade.unique(api, enabled)
    marker = process / 'root/tmp' / ('books-thaw-' + generation)
    waiting = marker.with_suffix('.waiting')
    info = waiting.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size == 0
            and stat.S_IMODE(info.st_mode) == 0o600 and info.st_uid == process.stat().st_uid
            and not os.path.lexists(marker) and [value for value in enabled['Config']['Env']
            if value.startswith('BOOKS_KXO_THAW=')] == ['BOOKS_KXO_THAW=' + generation])
    owner = api.retained_owner('KXO', phase=b'READY')
    if pin is not None:
        check_generation(api, record, enabled, owner, process, info, pin)
    require(enabled['Id'] != previous and enabled['Image'] == java_image
            and api.verify_consumers([owner], released=True) and api.grant_present(owner)
            and digest(owner.accepted) == record['verified'] and api.maintenance.versions(api) == target_versions(api, record)
            and list(maintenance_db.target(api, enabled)[2:]) == record['database']
            and snapshot(api, enabled) == record['proof'])
    api.maintenance.idle_worker(api)
    if pin is not None:
        rows = [api.live(api.JAVA), api.live(api.WEB), api.docker('inspect', api.WORKER), api.docker('inspect', api.BROKER)]
        require(generation_pin(api, rows, api.java_upgrade.unique(api, rows[0]), waiting.lstat()) == pin
                and digest(api.retained_owner('KXO', phase=b'READY').accepted) == record['verified']
                and api.verify_consumers([owner], released=True) and api.grant_present(owner))
    require(protected(api.SITE / RECORD) == record and not os.path.lexists(archive(api))
            and not os.path.lexists(marker) and os.path.samestat(info, waiting.lstat()))
    if preview:
        print('KXO_THAW_PREVIEW_OK', flush=True)
        return
    record.update(phase='CHECKED', enabled_java=api.maintenance.generation(enabled))
    save(api, record)
    require(api.maintenance.generation(api.live(api.JAVA)) == record['enabled_java']
            and api.java_upgrade.unique(api, enabled) == process and os.path.samestat(info, waiting.lstat())
            and not os.path.lexists(marker))
    waiting.rename(marker)
    record.update(phase='THAWED')
    save(api, record)
    require(not os.path.lexists(archive(api)))
    (api.SITE / RECORD).rename(archive(api))
    api.maintenance.sync_directory(api.SITE)
    print('KXO_MANUAL_RESTORED_TASK_STILL_PAUSED', flush=True)


def generation_pin(api, rows, process, info):
    identity = digest([[api.maintenance.generation(row) for row in rows], process.name,
                       (process / 'stat').read_text().split()[21], info.st_dev, info.st_ino, info.st_ctime_ns])
    return digest([identity, protected(api.SITE / RECORD), protected(api.SITE / FORWARD)])


def check_generation(api, record, enabled, owner, process, info, pin):
    require(target_versions(api, record) == RUNNING and owner.revision == RUNNING[0]
            and owner.old_id == record['owner']['old'] and owner.identity == record['owner']['profile']
            and api.inventory('INGEST_COMPLETE', api.run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()) == ['KXO'])
    rows = [enabled, api.live(api.WEB), api.docker('inspect', api.WORKER), api.docker('inspect', api.BROKER)]
    require(generation_pin(api, rows, process, info) == pin and enabled['RestartCount'] == 0
            and not enabled['State']['OOMKilled'] and not enabled['State']['Error'])
    stamp = (api.SITE / RECORD).lstat().st_ctime
    prior, created, started = [datetime.fromisoformat(value[:26] + '+00:00').timestamp()
                               for value in (record['readonly_java'][1], enabled['Created'], enabled['State']['StartedAt'])]
    require(prior < stamp <= created <= started <= info.st_ctime < stamp + 20
            and info.st_ctime_ns == info.st_mtime_ns and all((api.SITE / name).lstat().st_ctime_ns < info.st_ctime_ns
            for name in (FORWARD, 'compose.yaml', 'books.env', 'images.env')))
    for row, version in zip(rows, [*RUNNING, RUNNING[0], RUNNING[0]]):
        require(row['Config']['Labels'][api.java_upgrade.LABEL] == version
                and api.docker('image', 'inspect', row['Image'])['Config']['Labels'][api.java_upgrade.LABEL] == version)
    require(all(row['State']['Health']['Status'] == 'healthy' for row in rows[2:]))
    check_config(api, generation=record['gate'])
    shared, private = api.bindings()
    require(api.existing_shelf(RUNNING[0], {**shared, **private}, True))
    api.healthy(api.JAVA, enabled['Image'])
    api.healthy(api.WEB, rows[1]['Image'])
    api.write_capability(owner)
    api.maintenance.idle_owner(api, owner)


def complete(api, action, pin):
    require(action in ('preview', 'complete') and task() == PRESERVED and re.fullmatch('[a-f0-9]{64}', pin))
    with (api.SITE / '.books-release.lock').open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(os.path.samestat(os.fstat(lock.fileno()), (api.SITE / '.books-release.lock').lstat())
                and not os.path.lexists(api.SITE / api.java_upgrade.PENDING))
        api.maintenance.unlocked(api.SITE)
        record = protected(api.SITE / RECORD)
        require(record['phase'] == 'RELEASING' and target_versions(api, record) == RUNNING)
        receipt = protected(api.SITE / FORWARD)
        require(set(receipt) == {'original', 'target', 'running', 'config'} and set(receipt['original']) == {
            'backup', 'database', 'dependencies', 'new', 'old', 'old_exited', 'owner', 'phase', 'proof', 'target', 'task', 'versions'})
        process = api.java_upgrade.unique(api, api.live(api.JAVA))
        admission = process / 'root/tmp/books-kxo-admission-v1'
        with os.fdopen(os.open(admission, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as lease:
            info = os.fstat(lease.fileno())
            require(os.path.samestat(info, admission.lstat()) and info.st_mode == stat.S_IFREG | 0o600
                    and info.st_uid == process.stat().st_uid and info.st_size == 0 and info.st_nlink == 1
                    and any(os.readlink(entry) == '/tmp/books-kxo-admission-v1' and os.path.samestat(info, entry.stat())
                            for entry in (process / 'fd').iterdir()))
            fcntl.lockf(lease, fcntl.LOCK_SH | fcntl.LOCK_NB)
            finish_release(api, record, preview=action == 'preview', pin=pin)


if __name__ == '__main__':
    import sys
    import install
    os.umask(0o077)
    complete(install, *sys.argv[1:])
