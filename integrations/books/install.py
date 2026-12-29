import fcntl
import hashlib
import http.client
import json
import os
import re
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
import time
from contextlib import ExitStack
from pathlib import Path

if __package__:
    from . import frozen, java_upgrade, maintenance
    from .browser_runtime import handoff, resident
else:
    import frozen, java_upgrade, maintenance
    from browser_runtime import handoff, resident


SITE = Path('/srv/media/replicas/runtime/website-stage1')
ROOT = Path('/srv/media/deploy-repos')
LIBRARY = Path('/srv/media/books/library')
LEGACY_KXO_STAGE = Path('/srv/media/books/kxo-stage')
KXO_STAGE = SITE.parent / 'kxo-stage'
INGEST = ('INGEST_ENABLE', 'INGEST_DISABLE')
MANUAL = 'BOOKS_KXO_MANUAL_INGEST'
NETWORK = 'oracle-books-private'
WORKER = 'oracle-books-worker'
BROKER = 'oracle-books-shelf'
AUTH = Path('/srv/media/books-shelf-auth')
JAVA = 'medianexus_orchestrator'
WEB = 'medianexus_web'
COMPOSE = ['docker', 'compose', '--project-directory', str(SITE), '--env-file', str(SITE / 'images.env'),
           '-f', str(SITE / 'compose.yaml')]


def require(condition, stage):
    if not condition:
        raise RuntimeError(stage)


def run(*args, **kwargs):
    return subprocess.check_output(args, text=True, **kwargs).strip()


def docker(*args):
    return json.loads(run('docker', *args))[0]


def atomic(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(stream.name, path)


def build(name, revision, context, recipe='Dockerfile'):
    started = time.monotonic()
    tag = name + ':' + revision[:7]
    subprocess.run(['docker', 'build', '--platform', 'linux/arm64', '-f', str(context / recipe), '--label',
                    'org.opencontainers.image.revision=' + revision, '-t', tag, str(context)], check=True)
    image = docker('image', 'inspect', tag)
    require(image['Config']['Labels']['org.opencontainers.image.revision'] == revision, 'image revision')
    print('BUILT', name, image['Id'][:19], round(time.monotonic() - started, 1), 's', flush=True)
    return image['Id']


def live(service):
    return docker('inspect', 'oracle-' + service.replace('_', '-'))


def healthy(service, expected):
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        connection = http.client.HTTPConnection('127.0.0.1', 8081, timeout=4)
        try:
            connection.request('GET', '/java-api/api/v1/health' if service == JAVA else '/')
            response = connection.getresponse()
            if response.status == 200 and (service == WEB or json.loads(response.read())['data']['status'] == 'UP'):
                current = live(service)
                if current['Image'] == expected and current['State']['Running']:
                    print('HEALTH_UP', service, expected[:19], flush=True)
                    return
        except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError):
            pass
        finally:
            connection.close()
        time.sleep(2)
    raise RuntimeError('health ' + service)


def switch(service, image):
    started = time.monotonic()
    if service == JAVA and os.environ.get('BOOKS_HANDOFF') in (*maintenance.MODES, *INGEST, 'KXO_FINISH'):
        current = live(service)
        if current['State']['Running']:
            run('docker', 'stop', '--timeout', '-1', current['Id'], timeout=90)
    subprocess.run([*COMPOSE, 'up', '-d', '--no-deps', service], check=True)
    healthy(service, image)
    print('SWITCH', service, round(time.monotonic() - started, 1), 's', flush=True)


def prepare_compose(original):
    import yaml

    config = yaml.safe_load(original)
    java = config['services'][JAVA]
    network = {'external': True, 'name': NETWORK}
    attachment = {'aliases': ['books-java']}
    settings = {'path': './books.env', 'required': True}
    if 'books_private' in config['networks']:
        require(config['networks']['books_private'] == network and java['networks']['books_private'] == attachment
                and settings in java['env_file'], 'unexpected books configuration')
        return original
    require(settings not in java['env_file'] and not (SITE / 'books.env').exists(), 'unknown books environment')
    config['networks']['books_private'] = network
    java['networks']['books_private'] = attachment
    java['env_file'].append(settings)
    updated = original.replace(b'    env_file:\n', b'    env_file:\n    - path: ./books.env\n      required: true\n', 1)
    updated = updated.replace(b'    networks:\n', b'    networks:\n      books_private:\n        aliases: [books-java]\n', 1)
    updated += b'\n  books_private:\n    external: true\n    name: oracle-books-private\n'
    java['env_file'].insert(0, java['env_file'].pop())
    require(yaml.safe_load(updated) == config, 'unexpected website compose layout')
    return updated


def bindings():
    require(AUTH.resolve(strict=True) == AUTH and stat.S_IMODE(AUTH.stat().st_mode) == 0o700
            and AUTH.stat().st_uid == AUTH.stat().st_gid == 29161, 'authorization isolation')
    shared, private = {}, {}
    for name, target, root in [('KOMGA', 'manga', '/data/manga'), ('GRIMMORY', 'novels', '/books')]:
        file = AUTH / (name.lower() + '.binding.json')
        info = file.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_uid == info.st_gid == 29161 and info.st_nlink == 1
                and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size < 4096, 'binding permissions')
        data = json.loads(file.read_bytes())
        require(set(data) == {'userId', 'libraryId', 'root'} and data['root'] == root, 'binding schema')
        service = docker('inspect', 'oracle-' + name.lower())
        require(any(mount['Source'] == str(LIBRARY / target) and mount['Destination'] == root
                    for mount in service['Mounts']), 'library mount mismatch')
        for key in ('userId', 'libraryId'):
            require(re.fullmatch('[A-Za-z0-9_-]{1,80}' if name == 'KOMGA' else '[1-9][0-9]{0,17}', str(data[key])), 'binding id')
        shared[f'BOOKS_{name}_LIBRARY_ID'] = str(data['libraryId'])
        shared[f'BOOKS_{name}_LIBRARY_ROOT'] = root
        private[f'BOOKS_{name}_USER_ID'] = str(data['userId'])
    return shared, private


def ingest_mounts(folder, queue=None):
    return ['--mount', f'type=bind,src={LIBRARY / "manga"},dst=/library/manga',
            '--mount', f'type=bind,src={LIBRARY / "novels"},dst=/library/novels,readonly',
            '--mount', f'type=bind,src={queue or folder / "refresh"},dst=/refresh',
            '--mount', f'type=bind,src={KXO_STAGE},dst=/stage']


def common_mounts(folder, queue=None):
    args = []
    for name in ('manga', 'novels'):
        args.extend(['--mount', f'type=bind,src={LIBRARY / name},dst=/library/{name},readonly'])
    args.extend(['--mount', f'type=bind,src={queue or folder / "refresh"},dst=/refresh,readonly'])
    return args


def refresh_queue(broker):
    mount, = [entry for entry in broker['Mounts'] if entry['Destination'] == '/refresh']
    path = Path(mount['Source'])
    require(path.parent.parent == SITE and path.parent.name.startswith('books-runtime-') and path.name == 'refresh'
            and path.resolve(strict=True) == path and mount['Type'] == 'bind' and not mount['RW'], 'refresh queue drift')
    info = path.stat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == 1001 and info.st_gid == 29161
            and stat.S_IMODE(info.st_mode) == 0o750, 'refresh permissions changed')
    return path


def existing_shelf(backend, settings, manual=False):
    broker = docker('inspect', BROKER)
    revision = broker['Config']['Labels'].get('org.opencontainers.image.revision', '')
    require(re.fullmatch('[a-f0-9]{40}', revision) and broker['State']['Running'], 'shelf baseline')
    mounts = {entry['Destination']: Path(entry['Source']) for entry in broker['Mounts']}
    folder = mounts['/run/books-shelf'].parent
    env = dict(pair.split('=', 1) for pair in broker['Config']['Env'])
    require(folder.parent == SITE and folder.name.startswith('books-runtime-') and folder.resolve(strict=True) == folder
            and mounts == {'/run/books-shelf': folder / 'shelf', '/authorization': AUTH, '/refresh': refresh_queue(broker),
                           '/library/manga': LIBRARY / 'manga', '/library/novels': LIBRARY / 'novels'}
            and all(entry['Type'] == 'bind' and entry['RW'] == (entry['Destination'] in ('/authorization', '/run/books-shelf'))
                    for entry in broker['Mounts']) and all(env.get(key) == value for key, value in settings.items())
            and env.get('BOOKS_KOMGA_ALLOW_SCAN') == ('true' if manual else 'false')
            and env.get('BOOKS_GRIMMORY_ALLOW_SCAN') == 'false',
            'shelf drift')
    run('docker', 'exec', BROKER, 'python', '-m', 'integrations.books.inspection.broker', 'health')
    if run('git', '--no-replace-objects', '-C', str(ROOT / 'MediaNexus-Orchestrator'), 'diff', '--name-only', revision, backend, '--',
           'integrations/books/Shelf.Dockerfile', 'integrations/books/inspection'):
        return None
    print('BOOKS_SHELF_RETAINED', revision[:12], flush=True)
    return folder


def confirm_admin(folder, owners, revision):
    receipt = folder / 'admin.release'
    expected = revision + ' ' + ','.join(owner.source for owner in owners)
    with receipt.open('x+') as record:
        record.write(expected + '\n')
        record.flush()
        print('BOOKS_AWAIT_ADMIN_API', receipt, expected, flush=True)
        try:
            initial = record.tell()
            handoff.wait_for(lambda: os.fstat(record.fileno()).st_size > initial, 'admin acceptance timeout', 240)
            fcntl.flock(record, fcntl.LOCK_EX)
            record.seek(0)
            require(record.read(512) == expected + '\nVERIFIED\n', 'admin acceptance failed')
        finally:
            receipt.unlink()
    print('BOOKS_ADMIN_API_CONFIRMED', flush=True)


def start_broker(image, folder, settings, queue=None):
    socket_dir = folder / 'shelf'
    socket_dir.mkdir(mode=0o700)
    os.chown(socket_dir, 29161, 29161)
    socket_dir.chmod(0o750)
    if queue is None:
        queue = folder / 'refresh'
        queue.mkdir(mode=0o700)
        os.chown(queue, 1001, 29161)
        queue.chmod(0o750)
    args = ['docker', 'create', '--name', BROKER, '--restart', 'unless-stopped', '--init', '--read-only',
            '--user', '29161:29161', '--network', 'oracle-books', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
            '--memory', '256m', '--cpus', '0.5', '--pids-limit', '32', '--label', 'media.books=shelf',
            '--log-opt', 'max-size=2m', '--log-opt', 'max-file=2', *common_mounts(folder, queue),
            '--mount', f'type=bind,src={AUTH},dst=/authorization', '--mount', f'type=bind,src={socket_dir},dst=/run/books-shelf']
    for key in settings:
        args.extend(['--env', key])
    run(*args, image, env={**os.environ, **settings})
    run('docker', 'start', BROKER)
    handoff.wait_for(lambda: (socket_dir / 'ready').is_file() and (socket_dir / 'confirm.sock').is_socket(), 'shelf readiness', 25)
    for action in ('health', 'verify'):
        print(run('docker', 'exec', BROKER, 'python', '-m', 'integrations.books.inspection.broker', action), flush=True)


def start_worker(image, token, folder, shared, owners, queue=None):
    java = dict(pair.split('=', 1) for pair in live(JAVA)['Config']['Env'])
    env = {'BOOKS_WORKER_TOKEN': token, 'BOOKS_QUERY_SECONDS': '45', **shared}
    for key in ('MEDIANEXUS_SMARTSTRM_USERNAME', 'MEDIANEXUS_SMARTSTRM_PASSWORD'):
        require(java.get(key), 'SmartSTRM authorization missing')
        env[key] = java[key]
    manual = shared.get(MANUAL) == 'true'
    label = 'media.books=kxo-manual' if manual else 'media.books=readonly'
    if manual:
        require('KXO' in source_list(owners).split(','), 'manual ingest requires KXO')
        env['BOOKS_STAGE_SECONDS'] = '300'
    mounts = ingest_mounts(folder, queue) if manual else common_mounts(folder, queue)
    args = ['docker', 'create', '--name', WORKER, '--restart', 'unless-stopped', '--init', '--read-only',
            '--network', NETWORK, '--network-alias', 'books-ingress', '--network-alias', 'books-worker',
            '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--memory', '512m', '--cpus', '1',
            '--pids-limit', '64', '--log-opt', 'max-size=2m', '--log-opt', 'max-file=2', '--label', label]
    args.extend(['--group-add', '29161', *mounts, '--mount',
                 f'type=bind,src={folder / "shelf"},dst=/run/books-shelf,readonly'])
    for owner in owners:
        destination = '/run/books-' + owner.source.lower()
        args.extend(['--mount', f'type=bind,src={owner.directory},dst={destination},readonly'])
        env[f'BOOKS_{owner.source}_SOCKET_DIR'] = destination
    for key in env:
        args.extend(['--env', key])
    for directory in (('catalog', 'tmp') if manual else ('stage', 'catalog', 'tmp')):
        args.extend(['--tmpfs', '/' + directory + ':rw,nosuid,nodev,noexec,size=32m,uid=1001,gid=1001,mode=0700'])
    run(*args, image, env={**os.environ, **env})
    run('docker', 'network', 'connect', 'oracle-services', WORKER)
    run('docker', 'start', WORKER)
    for attempt in range(15):
        if subprocess.run(['docker', 'exec', WORKER, 'python', '-m', 'integrations.books.probe']).returncode == 0:
            break
        time.sleep(1)
    else:
        raise RuntimeError('worker health')
    run('docker', 'exec', WORKER, 'python', '-m', 'integrations.books.probe', '--source', '--shelf')
    print('BOOKS_AUTH_DIRECTORY_QUARK_OK', flush=True)


def browser_sources(mode):
    if mode == 'false' or mode in INGEST:
        return ()
    if mode == 'true':
        return ('KXO', 'ZLIBRARY')
    require(mode in ('KXO', 'ZLIBRARY'), 'invalid browser selection')
    return (mode,)


SOURCES = ('KXO', 'ZLIBRARY')
CONTINUATIONS = ('KXO_MANUAL', 'KXO_FINISH', 'KXO_ROLLBACK')


def probe_contract(source):
    if source == 'KXO':
        require(callable(getattr(handoff, 'verify_handoff', None)) and not hasattr(handoff, 'verify_catalog'),
                'KXO login-only handoff required; preserve legacy recovery')
        return 'login-only-v1'
    require(source == 'ZLIBRARY', 'invalid browser source')
    return 'zlibrary-handoff-v1'


def check_pending(pending, mode, backend):
    if mode == 'KXO_PREPARE':
        probe_contract('KXO')
        return
    pending.resume()
    if mode == 'KXO_FINISH':
        probe_contract('KXO')
        image = docker('image', 'inspect', pending.image)
        require(image['Id'] == pending.image and image['Config']['Labels']['org.opencontainers.image.revision'] == backend
                and pending.revision == backend, 'KXO probe generation mismatch')


def ready_file(source):
    return SITE / ('.books-ready-' + source.lower() + '.json')


def source_list(owners):
    names = [owner.source for owner in owners]
    require(len(set(names)) == len(names) and set(names) <= set(SOURCES), 'duplicate or invalid source')
    return ','.join(source for source in SOURCES if source in names)


def inventory(mode, names):
    ready = [source for source in SOURCES if os.path.lexists(ready_file(source))]
    selected = 'KXO' if mode.startswith('KXO_') else mode
    require(selected not in ready, 'selected browser already active')
    expected = ready + (['KXO'] if mode in CONTINUATIONS else [])
    pairs = {'oracle-books-owner-' + source.lower() + suffix for source in expected for suffix in ('', '-egress')}
    require({name for name in names if name.startswith('oracle-books-owner-')} == pairs,
            'existing browser owners require verified receipts')
    return ready


def read_ready(source):
    path = ready_file(source)
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == 0
            and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size < 4096, 'unsafe browser receipt')
    record = json.loads(path.read_bytes())
    require(record['source'] == source and record['protocol'] == 'books-readonly-v1'
            and record['handoff'] == probe_contract(source)
            and record['actions'] == ['health', 'status', 'search']
            and re.fullmatch('[a-f0-9]{40}', record['revision']), 'unknown browser protocol')
    return record


def verify_ipc(owner):
    backups = set()
    identities = run('docker', 'ps', '-aq', '--no-trunc').split()
    require(owner.created[-1] in identities, 'missing browser owner')
    rows = run('docker', 'inspect', '--format', '{{.Id}} {{.Name}} {{.State.Running}} {{json .Mounts}}', *identities)
    seen = set()
    protected = owner.directory.parent if owner.source == 'KXO' else owner.directory
    for row in rows.splitlines():
        identity, name, running, mounts = row.split(' ', 3)
        seen.add(identity)
        if identity == owner.created[-1]:
            continue
        for entry in json.loads(mounts):
            if not entry.get('Source'):
                continue
            path = Path(entry['Source']).resolve()
            if not (path.is_relative_to(protected) or protected.is_relative_to(path)):
                continue
            if owner.source == 'KXO' and owner.archived_bind(identity, entry) is True:
                continue
            backup = running == 'false' and re.fullmatch('/' + WORKER + r'-before-books-[a-z0-9_]+', name)
            require((name == '/' + WORKER or backup) and path == owner.directory and entry['Type'] == 'bind'
                    and not entry['RW'] and entry['Destination'] == '/run/books-' + owner.source.lower()
                    and docker('inspect', identity)['Config']['Labels'].get('media.books') in ('readonly', 'kxo-manual'),
                    'unexpected browser socket consumer')
            if backup:
                state = docker('inspect', identity)['State']
                require(state['Status'] == 'exited' and state['Pid'] == 0 and not state['Running'], 'backup still active')
                backups.add(identity)
    require(seen == set(identities), 'incomplete browser mount inventory')
    return sorted(backups)


def owner_identity(owner, revision):
    require(owner.profile_identity() == owner.identity, 'browser volume changed')
    old = docker('inspect', owner.original)
    require(old['Id'] == owner.old_id and old['Image'] == handoff.OLD_IMAGE and old['State']['Status'] == 'exited'
            and old['HostConfig']['RestartPolicy']['Name'] == 'no', 'original launcher changed')
    owner.no_other_mounts(resident=owner.created[-1])
    if owner.source == 'KXO':
        owner.verify_marker()
        state = owner.state.lstat()
        require(stat.S_ISREG(state.st_mode) and state.st_uid == 0 and state.st_nlink == 1
                and stat.S_IMODE(state.st_mode) == 0o600 and state.st_size < 4096, 'unsafe KXO operation')
        operation = json.loads(owner.state.read_bytes())
        owner.select_ipc(operation)
        require(operation['revision'] == revision and operation['containers'] == owner.created
                and operation['identity'] == owner.identity and operation['old'] == owner.old_id
                and operation['network'] == owner.network_id and operation['image'] == owner.image
                and operation['marker'] == owner.lease, 'KXO operation drift')
    else:
        require(not os.path.lexists(owner.marker), 'unexpected browser marker')
    verify_ipc(owner)
    image = docker('image', 'inspect', owner.image)
    require(image['Id'] == owner.image and image['Config']['Labels']['org.opencontainers.image.revision'] == revision,
            'browser image provenance')
    network = docker('network', 'inspect', owner.network)
    require(network['Id'] == owner.network_id and network['Internal'] and network['Driver'] == 'bridge'
            and set(network['Containers']) == set(owner.created) and len(owner.created) == 2, 'browser network changed')
    gateway, runtime = [docker('inspect', owner.name + suffix) for suffix in ('-egress', '')]
    for current, identity in zip((gateway, runtime), owner.created):
        host = current['HostConfig']
        config = current['Config']
        require(current['Id'] == identity and current['Image'] == owner.image and current['State']['Running']
                and not current['RestartCount'] and config['User'] == '1001:1001' and host['ReadonlyRootfs']
                and not host['Privileged'] and not host['PortBindings'] and not host['CapAdd'] and host['CapDrop'] == ['ALL']
                and host['RestartPolicy']['Name'] == 'no' and 'no-new-privileges' in host['SecurityOpt']
                and 'BOOKS_BROWSER_SOURCE=' + owner.source in config['Env'] and 'BOOKS_READ_ONLY=true' in config['Env'],
                'browser identity or isolation changed')
    require(set(gateway['NetworkSettings']['Networks']) == {owner.network, owner.original} and not gateway['Mounts']
            and set(runtime['NetworkSettings']['Networks']) == {owner.network} and runtime['Config']['Cmd'] == ['serve']
            and 'BOOKS_PROFILE_ID=' + owner.identity in runtime['Config']['Env']
            and 'BOOKS_' + owner.source + '_SOCKET_DIR=/ipc' in runtime['Config']['Env'], 'browser routing changed')
    mounts = {'/profile': (str(owner.profile), True), '/ipc': (str(owner.directory), True)}
    if owner.source == 'KXO':
        mounts.update({'/control': (str(owner.control), True), '/library/manga': (str(LIBRARY / 'manga'), False)})
    actual = {entry['Destination']: (entry['Source'], entry['RW']) for entry in runtime['Mounts'] if entry['Type'] == 'bind'}
    require(actual == mounts and all(entry['Type'] == 'bind' or (entry['Type'] == 'tmpfs' and entry['Destination'] == '/tmp')
                                     for entry in runtime['Mounts']), 'browser mount drift')
    directory = owner.directory.lstat()
    endpoint = (owner.directory / (owner.source.lower() + '.sock')).lstat()
    require(owner.directory.resolve(strict=True) == owner.directory and stat.S_ISDIR(directory.st_mode)
            and directory.st_uid == endpoint.st_uid == 1001 and stat.S_IMODE(directory.st_mode) == 0o700
            and stat.S_ISSOCK(endpoint.st_mode) and stat.S_IMODE(endpoint.st_mode) == 0o600, 'browser socket drift')
    require(runtime['State']['Health']['Status'] == 'healthy', 'browser not healthy')
    if owner.source == 'KXO':
        require(operation['started'] == [item['State']['StartedAt'] for item in (gateway, runtime)], 'KXO generation drift')
    return dict(source=owner.source, revision=revision, protocol='books-readonly-v1', handoff=probe_contract(owner.source),
                actions=['health', 'status', 'search'],
                folder=owner.directory.parent.name, old=owner.old_id, profile=owner.identity, marker=owner.lease,
                containers=owner.created, started=[item['State']['StartedAt'] for item in (gateway, runtime)],
                network=owner.network_id, image=owner.image, ipc=[directory.st_dev, directory.st_ino, endpoint.st_ino])


def retained_owner(source, *, phase=b'READY'):
    record = read_ready(source)
    revision = record['revision']
    repo = str(ROOT / 'MediaNexus-Orchestrator')
    git = ('git', '--no-replace-objects', '-C', repo)
    run(*git, 'merge-base', '--is-ancestor', revision, 'HEAD')
    wire = ['novels/owner.py'] if source == 'ZLIBRARY' else ['browser_runtime/bridge.py', 'browser_runtime/manual_control.py']
    require(not run(*git, 'diff', '--no-ext-diff', '--name-only', revision, 'HEAD', '--',
                    *('integrations/books/' + path for path in wire)), 'browser wire contract needs review')
    if source == 'KXO':
        owner = resident.Resident(SITE, revision)
    else:
        require(re.fullmatch(r'books-runtime-[a-z0-9_]+', record['folder']), 'invalid browser folder')
        owner = handoff.Handoff(source, record['image'], None, SITE / record['folder'])
    owner.old_id, owner.identity, owner.lease = record['old'], record['profile'], record['marker']
    owner.created, owner.image, owner.network_id = record['containers'], record['image'], record['network']
    require(owner_identity(owner, revision) == record, 'browser generation changed')
    owner.accepted = record
    if source == 'KXO':
        with owner.controller() as channel:
            resident.exchange(channel, b'STATUS', phase)
    return owner


def grant_present(owner):
    path = owner.directory / 'manual-ingest'
    if not os.path.lexists(path):
        return False
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
            and stat.S_IMODE(info.st_mode) == 0o444 and info.st_size == len(b'KXO_MANUAL_ONLY\n')
            and path.read_bytes() == b'KXO_MANUAL_ONLY\n', 'invalid KXO grant')
    return True


def check_stage_parent():
    for parent in KXO_STAGE.parents:
        info = parent.lstat()
        require(stat.S_ISDIR(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022,
                'unsafe KXO stage parent')
        if parent == KXO_STAGE.parent:
            require(stat.S_IMODE(info.st_mode) == 0o700, 'private KXO stage parent required')


def stage_identity():
    info = KXO_STAGE.lstat()
    require(KXO_STAGE.resolve(strict=True) == KXO_STAGE and stat.S_ISDIR(info.st_mode)
            and info.st_uid == info.st_gid == 1001 and stat.S_IMODE(info.st_mode) == 0o700,
            'private persistent KXO stage required')
    require(info.st_dev == KXO_STAGE.parent.stat().st_dev, 'unexpected KXO stage filesystem')
    return f'{KXO_STAGE} {info.st_dev}:{info.st_ino}\n'.encode()


def stage_mounts():
    identities = run('docker', 'ps', '-q', '--no-trunc').split()
    require(identities, 'missing running services')
    rows = run('docker', 'inspect', '--format', '{{.Name}} {{json .Mounts}}', *identities).splitlines()
    require(len(rows) == len(identities), 'incomplete stage inventory')
    for row in rows:
        name, mounts = row.split(' ', 1)
        for entry in json.loads(mounts):
            if not entry.get('Source'):
                continue
            path = Path(entry['Source']).resolve()
            if path.is_relative_to(KXO_STAGE) or KXO_STAGE.is_relative_to(path):
                require(name == '/' + WORKER and path == KXO_STAGE and entry['Destination'] == '/stage'
                        and entry['Type'] == 'bind' and entry['RW'], 'shared KXO stage')


def check_stage(*, initialize=False, preview=False):
    receipt = SITE / '.books-kxo-stage'
    check_stage_parent()
    try:
        LEGACY_KXO_STAGE.lstat()
    except FileNotFoundError:
        pass
    else:
        raise RuntimeError('legacy KXO stage requires reconciliation')
    stage_mounts()
    fresh = initialize and not os.path.lexists(receipt)
    if not os.path.lexists(KXO_STAGE):
        require(fresh, 'missing persistent KXO stage; reconcile before retry')
        if preview:
            return
        KXO_STAGE.mkdir(mode=0o700)
        descriptor = os.open(KXO_STAGE, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            require(os.fstat(descriptor).st_uid == 0, 'unexpected stage owner')
            os.fchown(descriptor, 1001, 1001)
        finally:
            os.close(descriptor)
    else:
        require(not fresh, 'unregistered KXO stage or intents require reconciliation')
    identity = stage_identity()
    if fresh:
        require(not any(KXO_STAGE.iterdir()), 'existing KXO intents require reconciliation')
        with receipt.open('xb') as stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(identity)
            stream.flush()
            os.fsync(stream.fileno())
    info = receipt.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == 0 and stat.S_IMODE(info.st_mode) == 0o600
            and info.st_size == len(identity) and receipt.read_bytes() == identity, 'KXO stage generation changed')


def write_capability(owner):
    require(owner.source == 'KXO' and owner.accepted['handoff'] == 'login-only-v1', 'manual ingest requires verified KXO')
    files = ['browser_runtime/runtime.py', 'browser_runtime/bridge.py', 'manga/__init__.py']
    hashes = []
    for path in files:
        data = subprocess.check_output(['git', '--no-replace-objects', '-C', str(ROOT / 'MediaNexus-Orchestrator'),
                                        'cat-file', 'blob', owner.accepted['revision'] + ':integrations/books/' + path])
        hashes.append(hashlib.sha256(data).hexdigest())
    program = '''import hashlib, pathlib, sys
root = pathlib.Path('/app/integrations/books')
sys.path.insert(0, '/app')
from integrations.books.browser_runtime import runtime, bridge
from integrations.books import manga
if not (callable(bridge.ingest_approved) and callable(manga.authorize) and 'authorize' in runtime.kxo_dispatch.__code__.co_consts):
    raise SystemExit(1)
for name in sys.argv[1:]:
    print(hashlib.sha256((root / name).read_bytes()).hexdigest())'''
    actual = run('docker', 'exec', owner.created[-1], 'python3', '-I', '-B', '-c', program, *files, timeout=10)
    require(actual.splitlines() == hashes, 'KXO owner has no reviewed manual capability')


def ingest_plan(mode, owners, previous):
    owner = next((item for item in owners if item.source == 'KXO'), None)
    require(not (previous or mode in INGEST) or owner is not None, 'manual grant requires an active KXO owner')
    marked = owner is not None and grant_present(owner)
    require(not marked or previous, 'unexpected KXO grant')
    if mode == 'INGEST_ENABLE':
        require(not previous and not marked, 'disable previous manual configuration first')
    if mode == 'INGEST_DISABLE':
        require(previous, 'manual ingest is already disabled')
    manual = mode == 'INGEST_ENABLE' or (previous and marked and mode != 'INGEST_DISABLE')
    if manual:
        write_capability(owner)
        check_stage(initialize=not previous, preview=True)
        if not previous and not frozen.task() and KXO_STAGE.exists():
            require(not any(entry.is_dir() or entry.is_symlink() for entry in KXO_STAGE.iterdir()),
                    'unresolved stage requires explicit frozen maintenance')
    return owner, manual


def verify_consumers(owners, *, released=False):
    selected = source_list(owners)
    java = live(JAVA)['Config']['Env']
    require([item for item in java if item.startswith('BOOKS_BROWSER_SOURCES=')] == ['BOOKS_BROWSER_SOURCES=' + selected],
            'website browser selection drift')
    worker = docker('inspect', WORKER)
    expected = {'/run/books-' + owner.source.lower(): str(owner.directory) for owner in owners}
    actual = {entry['Destination']: entry for entry in worker['Mounts']
              if entry['Destination'] in ('/run/books-kxo', '/run/books-zlibrary')}
    label = worker['Config']['Labels'].get('media.books')
    manual = label == 'kxo-manual'
    require(label in ('readonly', 'kxo-manual') and (not manual or 'KXO' in selected.split(',')), 'unknown worker')
    for env in (java, worker['Config']['Env']):
        frozen_java = env is java and not released and frozen.task() and (os.path.lexists(SITE / frozen.RECORD)
                      or os.path.lexists(SITE / java_upgrade.PENDING))
        require([item for item in env if item.startswith(MANUAL + '=')] == ([MANUAL + '=true'] if manual and not frozen_java else []),
                'manual worker configuration drift')
    if manual:
        require([item for item in java if item.startswith('BOOKS_MANGA_CRON=')] == ['BOOKS_MANGA_CRON=-'],
                'manual ingest cannot enable scheduled jobs')
        check_stage()
        verify_manual_mounts(worker)
    else:
        require(not any(entry['RW'] for entry in worker['Mounts'] if entry['Type'] != 'tmpfs'), 'readonly worker mounts drift')
    require(worker['State']['Running'] and 'BOOKS_READ_ONLY=true' in java and 'BOOKS_READ_ONLY=true' in worker['Config']['Env']
            and set(actual) == set(expected) and all(
        entry['Type'] == 'bind' and not entry['RW'] and entry['Source'] == expected[path] for path, entry in actual.items()),
        'worker browser mounts changed')
    for source in SOURCES:
        prefix = 'BOOKS_' + source + '_SOCKET_DIR='
        path = '/run/books-' + source.lower()
        require([item for item in worker['Config']['Env'] if item.startswith(prefix)] ==
                ([prefix + path] if path in expected else []), 'worker browser selection drift')
    return manual


def verify_manual_mounts(worker):
    broker = docker('inspect', BROKER)
    env = broker['Config']['Env']
    queue = refresh_queue(broker)
    require('BOOKS_KOMGA_ALLOW_SCAN=true' in env
            and 'BOOKS_GRIMMORY_ALLOW_SCAN=false' in env, 'manual shelf drift')
    mounts = {entry['Destination']: (entry['Source'], entry['RW']) for entry in worker['Mounts'] if entry['Type'] == 'bind'}
    require(worker['HostConfig']['ReadonlyRootfs'] and not worker['HostConfig']['Privileged']
            and worker['Config']['User'] == '1001:1001'
            and all(entry['Type'] == 'bind' or (entry['Type'] == 'tmpfs' and entry['Destination'] in ('/catalog', '/tmp'))
                    for entry in worker['Mounts'])
            and mounts.get('/library/novels') == (str(LIBRARY / 'novels'), False)
            and {key: value for key, (value, writable) in mounts.items() if writable} == {
                '/stage': str(KXO_STAGE), '/library/manga': str(LIBRARY / 'manga'), '/refresh': str(queue)},
            'manual worker write scope drift')


def check_owners(mode):
    names = run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()
    owners = [retained_owner(source) for source in inventory(mode, names)]
    if owners or (SITE / 'books.env').exists():
        verify_consumers(owners)
    return owners


def release_plan(mode):
    frozen.guard(sys.modules[__name__], mode)
    if mode in maintenance.MODES:
        return maintenance.plan(sys.modules[__name__], mode)
    maintenance.unlocked(SITE)
    require(mode in ('false', 'ZLIBRARY', 'KXO_PREPARE', 'KXO_SMOKE', *CONTINUATIONS, *INGEST), 'unknown release mode')
    owners = check_owners(mode)
    require(owners or mode not in INGEST, 'manual grant requires an active KXO owner')
    records = [owner.accepted for owner in owners]
    if owners:
        previous = docker('inspect', WORKER)['Config']['Labels']['media.books'] == 'kxo-manual'
        if previous:
            require(mode == 'INGEST_DISABLE', 'disable manual ingest before site changes')
            java_upgrade.verify_baseline(sys.modules[__name__], owners)
            with maintenance.admission(sys.modules[__name__], owners, preview=True):
                pass
        _, manual = ingest_plan(mode, owners, previous)
        records.append([previous, manual])
    if mode in CONTINUATIONS:
        revision = run('git', '--no-replace-objects', '-C', str(ROOT / 'MediaNexus-Orchestrator'), 'rev-parse', 'HEAD')
        pending = resident.Resident(SITE, revision)
        check_pending(pending, mode, revision)
        records.append(hashlib.sha256(pending.state.read_bytes()).hexdigest())
    elif not any(owner.source == 'KXO' for owner in owners):
        require(not os.path.lexists(SITE / '.books-kxo-resident'), 'unresolved KXO operation')
    return (source_list(owners) or 'none') + ':' + hashlib.sha256(json.dumps(records, sort_keys=True).encode()).hexdigest()


def recheck(kept):
    for owner in kept:
        require(retained_owner(owner.source).accepted == owner.accepted, 'retained browser changed during release')


def register_owner(owner, revision):
    handoff.wait_for(lambda: docker('inspect', owner.created[-1])['State']['Health']['Status'] == 'healthy',
                     'new browser not healthy', 40)
    record = owner_identity(owner, revision)
    path = ready_file(owner.source)
    with path.open('x') as stream:
        try:
            os.fchmod(stream.fileno(), 0o600)
            json.dump(record, stream)
            stream.flush()
            os.fsync(stream.fileno())
        except BaseException:
            path.unlink()
            raise
    return path


def verify_kxo_transition(repo, backend, frontend, mode, owner):
    require(mode in ('KXO_MANUAL', 'KXO_FINISH', 'KXO_ROLLBACK') and
            owner == '627c1b880d02543e123d6bdb3381f835dc9ad184' and
            frontend == 'bea07d5068f5cbcbee518bff7fe60e35c3c38cbb' and
            re.fullmatch('[a-f0-9]{40}', backend), 'unapproved resident transition')

    def git(*args):
        return run('git', '--no-replace-objects', '-C', str(repo), *args)

    def parent(revision):
        row = git('rev-list', '--parents', '-1', revision).split()
        require(len(row) == 2 and row[0] == revision, 'linear transition required')
        return row[1]

    def paths(before, after):
        raw = git('diff-tree', '-r', '--no-renames', '--no-ext-diff', '--no-commit-id', '--raw', '-z', before, after)
        fields = raw.split('\0')
        require(fields[-1] == '' and len(fields) % 2 == 1, 'invalid tree delta')
        result = {}
        for item, path in zip(fields[:-1:2], fields[1::2]):
            old_mode, mode, _, _, change = item.split()
            require(mode == '100644' and (old_mode, change) in ((':100644', 'M'), (':000000', 'A'))
                    and path not in result, 'unexpected file kind')
            result[path] = change
        return result

    require(git('rev-parse', 'HEAD', 'refs/remotes/origin/main').splitlines() == [backend, backend], 'backend drift')
    client = parent(backend)
    require(parent(client) == owner, 'unexpected client base')
    approved = {
        'integrations/books/browser_runtime/manual_client.py': ('M', '304852530309f894a0c142bfbfde75360883ef4ee7e93c4bd8c8ee89c0241c9b'),
        'integrations/books/browser_runtime/test_display.py': ('M', '326895a8f8b6cd556c0a719dc1e25c234da490cb57e174535954873058606e63'),
        'integrations/books/test_manual_client.py': ('A', 'b421aac2424355013d3cb1235d91414f8d277d624d95b30c687f05381d86e7f7'),
    }
    require(paths(owner, client) == {path: kind for path, (kind, _) in approved.items()}, 'non-client change')
    require(paths(client, backend) == {'integrations/books/install.py': 'M'}, 'unexpected adapter change')
    for path, (_, digest) in approved.items():
        content = subprocess.check_output(['git', '--no-replace-objects', '-C', str(repo), 'cat-file', 'blob', backend + ':' + path])
        actual = repo / path
        mode_bits = actual.lstat().st_mode
        require(hashlib.sha256(content).hexdigest() == digest and stat.S_ISREG(mode_bits)
                and not mode_bits & 0o111 and actual.read_bytes() == content, 'client content drift')


def install(backend, frontend, mode, owner_revision=None):
    with ExitStack() as guards:
        return install_guarded(backend, frontend, mode, owner_revision, guards)


def install_guarded(backend, frontend, mode, owner_revision, guards):
    require(mode == os.environ.get('BOOKS_HANDOFF'), 'browser selection mismatch')
    frozen.guard(sys.modules[__name__], mode)
    require(mode not in ('true', 'KXO'), 'KXO requires explicit resident preparation')
    permanent = mode in ('KXO_SMOKE', 'KXO_PREPARE', 'KXO_MANUAL', 'KXO_FINISH', 'KXO_ROLLBACK')
    maintaining = mode in maintenance.MODES
    browsers = () if permanent or maintaining or mode == 'JAVA_UPGRADE' else browser_sources(mode)
    for repo, revision in [('MediaNexus-Orchestrator', backend), ('MediaNexus', frontend)]:
        require(re.fullmatch('[a-f0-9]{40}', revision) and run('git', '-C', str(ROOT / repo), 'rev-parse', 'HEAD') == revision
                and not run('git', '-C', str(ROOT / repo), 'status', '--porcelain'), 'source mismatch')
    if owner_revision is not None:
        require(mode != 'KXO_FINISH', 'legacy finish requires the original approved installer')
        verify_kxo_transition(ROOT / 'MediaNexus-Orchestrator', backend, frontend, mode, owner_revision)
        require(run('git', '-C', str(ROOT / 'MediaNexus'), 'rev-parse', 'refs/remotes/origin/main') == frontend,
                'frontend drift')
    if maintaining:
        require(owner_revision is None, 'maintenance cannot use a transition installer')
        operation = maintenance.Operation(sys.modules[__name__], mode)
        if operation.finalize_only:
            return operation.finish_recovery()
        if operation.unchanged:
            return operation.cancel_unchanged()
        if mode == 'MAINT_RETIRE':
            return operation.retire()
    else:
        maintenance.unlocked(SITE)
    if mode == 'JAVA_UPGRADE':
        require(owner_revision is None, 'unexpected transition')
        if frozen.task():
            return java_upgrade.upgrade(sys.modules[__name__], backend, frontend, guards=guards)
        return java_upgrade.upgrade(sys.modules[__name__], backend, frontend)
    if mode == 'KXO_SMOKE':
        with tempfile.TemporaryDirectory(dir='/run') as assets:
            image, policy = handoff.build(Path(assets), backend, desktop=True)
            handoff.offline_smoke('KXO', image, policy)
        print('KXO_SMOKE_ONLY_NOT_LIVE', flush=True)
        return
    pending = None
    current = run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()
    kept = [retained_owner(source) for source in inventory(mode, current)]
    if maintaining:
        require([item.accepted for item in kept] == [operation.owner.accepted], 'maintenance owner drift')
        if mode == 'MAINT_RECOVER':
            kept = []
    was_manual = verify_consumers(kept) if kept or (SITE / 'books.env').exists() else False
    require(not was_manual or mode == 'INGEST_DISABLE', 'disable manual ingest before site changes')
    grant_owner, manual = ingest_plan(mode, kept, was_manual)
    if permanent:
        pending = resident.Resident(SITE, owner_revision if owner_revision is not None else backend)
        for service in (live(JAVA), docker('inspect', WORKER)):
            settings = service['Config']['Env']
            require(service['State']['Running'] and 'BOOKS_READ_ONLY=true' in settings
                    and not any(key.startswith('BOOKS_KXO_SOCKET_DIR=') for key in settings), 'site must be detached')
        require('BOOKS_BROWSER_SOURCES=' + source_list(kept) in live(JAVA)['Config']['Env'], 'active browser drift')
        check_pending(pending, mode, backend)
        if mode == 'KXO_PREPARE':
            shared, private = bindings()
            require(not was_manual and existing_shelf(backend, {**shared, **private}),
                    'refresh the readonly shelf before KXO preparation')
            return pending.prepare()
        if owner_revision is not None:
            require(run('docker', 'image', 'inspect', '--format', '{{index .Config.Labels "org.opencontainers.image.revision"}}',
                        pending.image) == owner_revision, 'resident image revision drift')
        if mode == 'KXO_MANUAL':
            with pending.controller() as channel:
                return resident.manual_connection(channel)
        if mode == 'KXO_ROLLBACK':
            return pending.rollback()
    files = ['compose.yaml', 'images.env', 'books.env']
    require(all(not (SITE / name).is_symlink() for name in files), 'unexpected config link')
    before = {name: (SITE / name).read_bytes() for name in files if (SITE / name).is_file()}
    config = prepare_compose(before['compose.yaml'])
    old = {service: live(service)['Image'] for service in (JAVA, WEB)}
    for service, key in [(JAVA, 'JAVA'), (WEB, 'WEB')]:
        require(f'WEBSITE_{key}_IMAGE={old[service]}' in before['images.env'].decode().splitlines(), 'live image drift')
        healthy(service, old[service])
    for name in ('manga', 'novels'):
        directory = LIBRARY / name
        require(directory.resolve(strict=True) == directory and directory.is_dir(), 'library mount')
    known = run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()
    require(inventory(mode, known) == (['KXO'] if maintaining else [owner.source for owner in kept]), 'browser inventory drift')
    shared, private = bindings()
    previous_broker = BROKER in known
    queue = None
    if previous_broker:
        require(docker('inspect', BROKER)['Config']['Labels'].get('media.books') == 'shelf', 'unknown shelf broker')
        queue = refresh_queue(docker('inspect', BROKER))
    previous = WORKER in known
    require(previous == ('books.env' in before), 'worker ownership mismatch')
    if previous:
        expected_label = 'kxo-manual' if was_manual else 'readonly'
        require(docker('inspect', WORKER)['Config']['Labels'].get('media.books') == expected_label, 'unknown worker')
    existed = NETWORK in run('docker', 'network', 'ls', '--format', '{{.Name}}').splitlines()
    if existed:
        network = docker('network', 'inspect', NETWORK)
        require(network['Internal'] and network['Labels'].get('media.books') == 'readonly' and
                all(row['Name'] in (WORKER, 'oracle-medianexus-orchestrator') for row in network['Containers'].values()), 'network ownership')
    context = Path(__file__).resolve().parent
    retained = existing_shelf(backend, {**shared, **private}, was_manual) if previous_broker else None
    require(not maintaining or (retained and previous and existed and not was_manual), 'readonly baseline required')
    require(mode != 'INGEST_ENABLE' or retained, 'refresh the readonly shelf before enabling manual ingest')
    require(not pending or (retained and previous and existed), 'resident requires existing healthy books service')
    if manual or was_manual:
        require(previous and previous_broker and existed, 'manual ingest requires existing books service')
        if manual != was_manual:
            retained = None
        if manual:
            private['BOOKS_KOMGA_ALLOW_SCAN'] = 'true'
            shared[MANUAL] = 'true'
    broker = None if retained else build('medianexus-books-shelf', backend, context, 'Shelf.Dockerfile')
    worker = build('medianexus-books', backend, context)
    java = build('medianexus-orchestrator', backend, ROOT / 'MediaNexus-Orchestrator')
    web = old[WEB] if live(WEB)['Config']['Labels'].get('org.opencontainers.image.revision') == frontend else build(
        'medianexus-web', frontend, ROOT / 'MediaNexus')
    forward = mode == 'KXO_FINISH' and frozen.task() == frozen.PRESERVED
    if forward:
        frozen.guard(sys.modules[__name__], mode)
        recovery = frozen.forward_recovery(before, {'JAVA': old[JAVA], 'WEB': old[WEB]}, java, web)
    require(all((SITE / name).read_bytes() == data for name, data in before.items()) and
            all(live(service)['Image'] == image for service, image in old.items()), 'concurrent website change')
    backup = Path(tempfile.mkdtemp(prefix='before-books-', dir=SITE))
    for name in before:
        shutil.copy2(SITE / name, backup / name)
    print('ROLLBACK_CONFIG', backup.name, flush=True)
    saved = WORKER + '-' + backup.name
    saved_broker = BROKER + '-' + backup.name
    folder = Path(tempfile.mkdtemp(prefix='books-runtime-', dir=SITE))
    owners = []
    registered = []
    switched = []
    configuring = False
    token = secrets.token_hex(32)
    approvals = ExitStack()
    created_grant = None
    thaw = bool(frozen.task() and mode == 'INGEST_ENABLE')
    committing = False
    if thaw:
        frozen.guard(sys.modules[__name__], mode)
    if was_manual:
        recheck(kept)
        guards.enter_context(maintenance.admission(sys.modules[__name__], kept))
        java_upgrade.verify_baseline(sys.modules[__name__], kept)
    if maintaining:
        operation.begin(backup.name)
    try:
        recheck(kept)
        if manual:
            check_stage(initialize=not was_manual)
        if previous_broker and not retained:
            run('docker', 'stop', '--timeout', '-1', BROKER, timeout=55)
            run('docker', 'rename', BROKER, saved_broker)
        if pending:
            approvals.enter_context(pending.approval())
            owners.append(pending)
        if not retained:
            settings = {**shared, **private}
            settings.pop(MANUAL, None)
            start_broker(broker, folder, settings, queue)
        if browsers:
            with tempfile.TemporaryDirectory(dir='/run') as assets:
                try:
                    browser, policy = handoff.build(Path(assets), backend)
                except Exception as error:
                    print('BROWSERS_DISABLED_BUILD', type(error).__name__, flush=True)
                    if len(browsers) == 1:
                        raise RuntimeError('single browser build failed') from None
                else:
                    for source in browsers:
                        owner = handoff.Handoff(source, browser, policy, folder)
                        started = time.monotonic()
                        try:
                            owner.launch()
                        except Exception as error:
                            code = error.code if isinstance(error, handoff.checks.Failure) else 'HANDOFF_FAILED'
                            print('BROWSER_DISABLED', source, owner.stage, code, flush=True)
                            try:
                                owner.restore()
                            except Exception as recovery:
                                print('BROWSER_RECOVERY_REQUIRED', source, type(recovery).__name__, flush=True)
                                raise
                            if len(browsers) == 1:
                                raise RuntimeError('single browser handoff failed') from None
                        else:
                            owners.append(owner)
                        finally:
                            print('BROWSER_HANDOFF_MS', source, round((time.monotonic() - started) * 1000), flush=True)
        if len(browsers) == 1:
            require(source_list(owners) == mode, 'single browser not confirmed')
        active = operation.target if maintaining else kept + owners
        sources = source_list(active)
        recheck(kept)
        if not existed:
            run('docker', 'network', 'create', '--internal', '--label', 'media.books=readonly', NETWORK)
        if previous:
            if maintaining or mode in (*INGEST, 'KXO_FINISH'):
                if maintaining:
                    operation.before_switch()
                run('docker', 'stop', '--timeout', '-1', operation.worker if maintaining else WORKER, timeout=55)
            else:
                run('docker', 'stop', WORKER)
            run('docker', 'rename', WORKER, saved)
        if manual:
            check_stage()
            require(grant_present(grant_owner) == was_manual, 'manual grant changed')
        start_worker(worker, token, retained or folder, shared, active, queue=queue)
        if manual:
            current_worker = docker('inspect', WORKER)
            require(current_worker['Image'] == worker, 'manual worker image drift')
            verify_manual_mounts(current_worker)
            run('docker', 'exec', current_worker['Id'], 'python', '-B', '-c',
                'import os, sys; sys.exit(not (os.getuid() == 1001 and all(os.access(path, os.W_OK | os.X_OK) '
                'for path in ("/library/manga", "/refresh", "/stage"))))', timeout=10)
            run('docker', 'exec', current_worker['Id'], 'python', '-B', '-c',
                'from integrations.books import worker; from integrations.books.browser_runtime import bridge; '
                'raise SystemExit(0 if callable(worker.manual_kxo) and callable(bridge.authorize_volume) else 1)', timeout=10)
            if thaw:
                run('docker', 'exec', current_worker['Id'], 'python', '-B', '-c',
                    'from integrations.books import worker; '
                    'raise SystemExit(not (callable(worker.redownload) and callable(worker.redownload_status) '
                    'and {"redownload", "redownloadStatus"} <= worker.ACTIONS["manga"]))', timeout=10)
        configuring = True
        capability = 'BOOKS_KXO_MANUAL_INGEST=true\nBOOKS_STAGE_SECONDS=310\n' if manual else ''
        initial = '' if thaw else capability
        atomic(SITE / 'books.env', (f'BOOKS_WORKER_TOKEN={token}\nBOOKS_READ_ONLY=true\nBOOKS_MANGA_CRON=-\n'
                                    f'BOOKS_BROWSER_SOURCES={sources}\nBOOKS_QUERY_SECONDS=50\n{initial}').encode())
        atomic(SITE / 'compose.yaml', config)
        images = before['images.env'].replace(old[JAVA].encode(), java.encode()).replace(old[WEB].encode(), web.encode())
        atomic(SITE / 'images.env', images)
        run(*COMPOSE, 'config', '--quiet')
        if frozen.task():
            frozen.check_config(sys.modules[__name__])
        if maintaining:
            operation.stage_target(java, web, worker)
        for service, image in [(JAVA, java), (WEB, web)]:
            if old[service] == image and service == WEB:
                continue
            switched.append(service)
            switch(service, image)
        healthy(JAVA, java)
        require(verify_consumers(active) == manual, 'manual capability drift')
        if frozen.task():
            frozen.verify(sys.modules[__name__], live(JAVA))
        if owners:
            confirm_admin(folder, owners, backend)
        recheck(kept)
        for owner in owners:
            registered.append(register_owner(owner, owner_revision or backend))
        if manual:
            check_stage()
            if not was_manual:
                marker = grant_owner.directory / 'manual-ingest'
                with marker.open('xb') as stream:
                    created_grant = marker
                    stream.write(b'KXO_MANUAL_ONLY\n')
                    stream.flush()
                    os.fchmod(stream.fileno(), 0o444)
                    os.fsync(stream.fileno())
            require(grant_present(grant_owner), 'manual grant revoked')
        if frozen.task() and mode == 'KXO_FINISH':
            committing = True
        approvals.close()
        if committing:
            frozen.finish_verified(sys.modules[__name__])
        if thaw:
            maintenance.sync_directory(grant_owner.directory)
            decision = frozen.prepare_release(sys.modules[__name__], java)
            committing = True
            frozen.release(sys.modules[__name__], decision, capability)
        if was_manual and not manual and grant_present(grant_owner):
            (grant_owner.directory / 'manual-ingest').unlink()
        if maintaining:
            operation.switched(active)
    except BaseException:
        if committing or (maintaining and operation.committing) or isinstance(sys.exc_info()[1], subprocess.TimeoutExpired):
            print('KXO_MAINTENANCE_RECONCILE_REQUIRED', flush=True)
            raise
        if created_grant is not None:
            created_grant.unlink(missing_ok=True)
        approvals.__exit__(*sys.exc_info())
        for path in registered:
            path.unlink()
        print('RESTORING_PREVIOUS_SITE', flush=True)
        if forward and switched:
            before = recovery
            old = {JAVA: java, WEB: web}
            switched = [JAVA, WEB]
            print('KXO_FORWARD_RECONCILE_REQUIRED', flush=True)
        if configuring:
            for name in files:
                if name in before:
                    atomic(SITE / name, before[name])
                else:
                    (SITE / name).unlink(missing_ok=True)
        current = run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()
        if WORKER in current and (not previous or saved in current):
            require(docker('inspect', WORKER)['Image'] == worker, 'worker changed')
            if maintaining or mode in (*INGEST, 'KXO_FINISH'):
                run('docker', 'stop', '--timeout', '-1', WORKER, timeout=55)
                run('docker', 'rm', WORKER)
            else:
                run('docker', 'rm', '-f', WORKER)
        if saved in current:
            run('docker', 'rename', saved, WORKER)
        if BROKER in current and not retained and (not previous_broker or saved_broker in current):
            require(docker('inspect', BROKER)['Image'] == broker, 'broker changed')
            run('docker', 'stop', '--timeout', '-1', BROKER, timeout=55)
            run('docker', 'rm', BROKER)
        if saved_broker in current:
            run('docker', 'rename', saved_broker, BROKER)
        if previous_broker and not retained and not docker('inspect', BROKER)['State']['Running']:
            run('docker', 'start', BROKER)
        if previous and not docker('inspect', WORKER)['State']['Running']:
            run('docker', 'start', WORKER)
        for owner in reversed(owners):
            if owner is not pending:
                owner.restore()
        for service in switched:
            switch(service, old[service])
        if saved_broker in current:
            handoff.wait_for(lambda: subprocess.run(['docker', 'exec', BROKER, 'python', '-m',
                             'integrations.books.inspection.broker', 'health'], timeout=8).returncode == 0,
                             'previous shelf recovery', 25)
        if not existed and NETWORK in run('docker', 'network', 'ls', '--format', '{{.Name}}').splitlines():
            run('docker', 'network', 'rm', NETWORK)
        recheck(kept)
        if kept:
            verify_consumers(kept)
        if maintaining:
            operation.switched(kept, rollback=True)
        print('ROLLBACK_OK', flush=True)
        raise
    print('BOOKS_RELEASE_OK', flush=True)


if __name__ == '__main__':
    os.umask(0o077)
    path = SITE / '.books-release.lock'
    inherited = len(sys.argv) == 5 or os.environ.get('BOOKS_RELEASE_LOCK') == '9'
    with (os.fdopen(9, 'rb') if inherited else path.open('a')) as lock:
        require(os.path.samestat(os.fstat(lock.fileno()), path.stat()), 'release lock mismatch')
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        install(*sys.argv[1:])
