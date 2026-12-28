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
    from .browser_runtime import handoff, resident
else:
    from browser_runtime import handoff, resident


SITE = Path('/srv/media/replicas/runtime/website-stage1')
ROOT = Path('/srv/media/deploy-repos')
LIBRARY = Path('/srv/media/books/library')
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


def common_mounts(folder):
    args = []
    for name in ('manga', 'novels'):
        args.extend(['--mount', f'type=bind,src={LIBRARY / name},dst=/library/{name},readonly'])
    args.extend(['--mount', f'type=bind,src={folder / "refresh"},dst=/refresh,readonly'])
    return args


def existing_shelf(backend, settings):
    broker = docker('inspect', BROKER)
    revision = broker['Config']['Labels'].get('org.opencontainers.image.revision', '')
    require(re.fullmatch('[a-f0-9]{40}', revision) and broker['State']['Running'], 'shelf baseline')
    if run('git', '-C', str(ROOT / 'MediaNexus-Orchestrator'), 'diff', '--name-only', revision, backend, '--',
           'integrations/books/Shelf.Dockerfile', 'integrations/books/inspection'):
        return None
    mounts = {entry['Destination']: Path(entry['Source']) for entry in broker['Mounts']}
    folder = mounts['/run/books-shelf'].parent
    env = dict(pair.split('=', 1) for pair in broker['Config']['Env'])
    require(folder.parent == SITE and folder.name.startswith('books-runtime-') and folder.resolve(strict=True) == folder
            and mounts == {'/run/books-shelf': folder / 'shelf', '/authorization': AUTH, '/refresh': folder / 'refresh',
                           '/library/manga': LIBRARY / 'manga', '/library/novels': LIBRARY / 'novels'}
            and all(env.get(key) == value for key, value in settings.items())
            and all(env.get('BOOKS_' + source + '_ALLOW_SCAN') == 'false' for source in ('KOMGA', 'GRIMMORY')),
            'shelf drift')
    run('docker', 'exec', BROKER, 'python', '-m', 'integrations.books.inspection.broker', 'health')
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


def start_broker(image, folder, settings):
    socket_dir = folder / 'shelf'
    socket_dir.mkdir(mode=0o700)
    os.chown(socket_dir, 29161, 29161)
    socket_dir.chmod(0o750)
    refresh = folder / 'refresh'
    refresh.mkdir(mode=0o700)
    os.chown(refresh, 1001, 29161)
    refresh.chmod(0o750)
    args = ['docker', 'create', '--name', BROKER, '--restart', 'unless-stopped', '--init', '--read-only',
            '--user', '29161:29161', '--network', 'oracle-books', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
            '--memory', '256m', '--cpus', '0.5', '--pids-limit', '32', '--label', 'media.books=shelf',
            '--log-opt', 'max-size=2m', '--log-opt', 'max-file=2', *common_mounts(folder),
            '--mount', f'type=bind,src={AUTH},dst=/authorization', '--mount', f'type=bind,src={socket_dir},dst=/run/books-shelf']
    for key in settings:
        args.extend(['--env', key])
    run(*args, image, env={**os.environ, **settings})
    run('docker', 'start', BROKER)
    handoff.wait_for(lambda: (socket_dir / 'ready').is_file() and (socket_dir / 'confirm.sock').is_socket(), 'shelf readiness', 25)
    for action in ('health', 'verify'):
        print(run('docker', 'exec', BROKER, 'python', '-m', 'integrations.books.inspection.broker', action), flush=True)


def start_worker(image, token, folder, shared, owners):
    java = dict(pair.split('=', 1) for pair in live(JAVA)['Config']['Env'])
    env = {'BOOKS_WORKER_TOKEN': token, 'BOOKS_QUERY_SECONDS': '45', **shared}
    for key in ('MEDIANEXUS_SMARTSTRM_USERNAME', 'MEDIANEXUS_SMARTSTRM_PASSWORD'):
        require(java.get(key), 'SmartSTRM authorization missing')
        env[key] = java[key]
    args = ['docker', 'create', '--name', WORKER, '--restart', 'unless-stopped', '--init', '--read-only',
            '--network', NETWORK, '--network-alias', 'books-ingress', '--network-alias', 'books-worker',
            '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--memory', '512m', '--cpus', '1',
            '--pids-limit', '64', '--log-opt', 'max-size=2m', '--log-opt', 'max-file=2', '--label', 'media.books=readonly']
    args.extend(['--group-add', '29161', *common_mounts(folder), '--mount',
                 f'type=bind,src={folder / "shelf"},dst=/run/books-shelf,readonly'])
    for owner in owners:
        destination = '/run/books-' + owner.source.lower()
        args.extend(['--mount', f'type=bind,src={owner.directory},dst={destination},readonly'])
        env[f'BOOKS_{owner.source}_SOCKET_DIR'] = destination
    for key in env:
        args.extend(['--env', key])
    for directory in ('stage', 'catalog', 'tmp'):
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
    if mode == 'false':
        return ()
    if mode == 'true':
        return ('KXO', 'ZLIBRARY')
    require(mode in ('KXO', 'ZLIBRARY'), 'invalid browser selection')
    return (mode,)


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
    require(mode == os.environ.get('BOOKS_HANDOFF'), 'browser selection mismatch')
    require(mode not in ('true', 'KXO'), 'KXO requires explicit resident preparation')
    permanent = mode in ('KXO_SMOKE', 'KXO_PREPARE', 'KXO_MANUAL', 'KXO_FINISH', 'KXO_ROLLBACK')
    browsers = () if permanent else browser_sources(mode)
    for repo, revision in [('MediaNexus-Orchestrator', backend), ('MediaNexus', frontend)]:
        require(re.fullmatch('[a-f0-9]{40}', revision) and run('git', '-C', str(ROOT / repo), 'rev-parse', 'HEAD') == revision
                and not run('git', '-C', str(ROOT / repo), 'status', '--porcelain'), 'source mismatch')
    if owner_revision is not None:
        verify_kxo_transition(ROOT / 'MediaNexus-Orchestrator', backend, frontend, mode, owner_revision)
        require(run('git', '-C', str(ROOT / 'MediaNexus'), 'rev-parse', 'refs/remotes/origin/main') == frontend,
                'frontend drift')
    if mode == 'KXO_SMOKE':
        with tempfile.TemporaryDirectory(dir='/run') as assets:
            image, policy = handoff.build(Path(assets), backend, desktop=True)
            handoff.offline_smoke('KXO', image, policy)
        print('KXO_SMOKE_ONLY_NOT_LIVE', flush=True)
        return
    pending = None
    if permanent:
        pending = resident.Resident(SITE, owner_revision if owner_revision is not None else backend)
        current = set(run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines())
        expected = set() if mode == 'KXO_PREPARE' else {pending.name, pending.name + '-egress'}
        require({name for name in current if name.startswith('oracle-books-owner-')} == expected,
                'unexpected browser ownership')
        for service in (live(JAVA), docker('inspect', WORKER)):
            settings = service['Config']['Env']
            require(service['State']['Running'] and 'BOOKS_READ_ONLY=true' in settings
                    and not any(key.startswith('BOOKS_KXO_SOCKET_DIR=') for key in settings), 'site must be detached')
        require('BOOKS_BROWSER_SOURCES=' in live(JAVA)['Config']['Env'], 'active browser not supported')
        if mode == 'KXO_PREPARE':
            return pending.prepare()
        pending.resume()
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
    allowed = {pending.name, pending.name + '-egress'} if pending else set()
    require({name for name in known if name.startswith('oracle-books-owner-')} == allowed,
            'existing browser owners require explicit retention plan')
    shared, private = bindings()
    previous_broker = BROKER in known
    if previous_broker:
        require(docker('inspect', BROKER)['Config']['Labels'].get('media.books') == 'shelf', 'unknown shelf broker')
    previous = WORKER in known
    require(previous == ('books.env' in before), 'worker ownership mismatch')
    if previous:
        require(docker('inspect', WORKER)['Config']['Labels'].get('media.books') == 'readonly', 'unknown worker')
    existed = NETWORK in run('docker', 'network', 'ls', '--format', '{{.Name}}').splitlines()
    if existed:
        network = docker('network', 'inspect', NETWORK)
        require(network['Internal'] and network['Labels'].get('media.books') == 'readonly' and
                all(row['Name'] in (WORKER, 'oracle-medianexus-orchestrator') for row in network['Containers'].values()), 'network ownership')
    context = Path(__file__).resolve().parent
    retained = existing_shelf(backend, {**shared, **private}) if (browsers or pending) and previous_broker else None
    require(not pending or (retained and previous and existed), 'resident requires existing healthy books service')
    broker = None if retained else build('medianexus-books-shelf', backend, context, 'Shelf.Dockerfile')
    worker = build('medianexus-books', backend, context)
    java = build('medianexus-orchestrator', backend, ROOT / 'MediaNexus-Orchestrator')
    web = old[WEB] if live(WEB)['Config']['Labels'].get('org.opencontainers.image.revision') == frontend else build(
        'medianexus-web', frontend, ROOT / 'MediaNexus')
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
    switched = []
    configuring = False
    token = secrets.token_hex(32)
    approvals = ExitStack()
    if previous_broker and not retained:
        run('docker', 'stop', BROKER)
        run('docker', 'rename', BROKER, saved_broker)
    try:
        if pending:
            approvals.enter_context(pending.approval())
            owners.append(pending)
        if not retained:
            start_broker(broker, folder, {**shared, **private})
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
        sources = ','.join(owner.source for owner in owners)
        if len(browsers) == 1:
            require(sources == mode, 'single browser not confirmed')
        if not existed:
            run('docker', 'network', 'create', '--internal', '--label', 'media.books=readonly', NETWORK)
        if previous:
            run('docker', 'stop', WORKER)
            run('docker', 'rename', WORKER, saved)
        start_worker(worker, token, retained or folder, shared, owners)
        configuring = True
        atomic(SITE / 'books.env', (f'BOOKS_WORKER_TOKEN={token}\nBOOKS_READ_ONLY=true\nBOOKS_MANGA_CRON=-\n'
                                    f'BOOKS_BROWSER_SOURCES={sources}\nBOOKS_QUERY_SECONDS=50\n').encode())
        atomic(SITE / 'compose.yaml', config)
        images = before['images.env'].replace(old[JAVA].encode(), java.encode()).replace(old[WEB].encode(), web.encode())
        atomic(SITE / 'images.env', images)
        run(*COMPOSE, 'config', '--quiet')
        for service, image in [(JAVA, java), (WEB, web)]:
            if old[service] == image and service == WEB:
                continue
            switched.append(service)
            switch(service, image)
        healthy(JAVA, java)
        if owners:
            confirm_admin(folder, owners, backend)
        approvals.close()
    except BaseException:
        approvals.__exit__(*sys.exc_info())
        print('RESTORING_PREVIOUS_SITE', flush=True)
        if configuring:
            for name in files:
                if name in before:
                    atomic(SITE / name, before[name])
                else:
                    (SITE / name).unlink(missing_ok=True)
        current = run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()
        if WORKER in current and (not previous or saved in current):
            require(docker('inspect', WORKER)['Image'] == worker, 'worker changed')
            run('docker', 'rm', '-f', WORKER)
        if saved in current:
            run('docker', 'rename', saved, WORKER)
        if previous and not docker('inspect', WORKER)['State']['Running']:
            run('docker', 'start', WORKER)
        if BROKER in current and not retained:
            require(docker('inspect', BROKER)['Image'] == broker, 'broker changed')
            run('docker', 'stop', BROKER)
            run('docker', 'rm', BROKER)
        if previous_broker and not retained:
            run('docker', 'rename', saved_broker, BROKER)
            run('docker', 'start', BROKER)
        for owner in reversed(owners):
            if owner is not pending:
                owner.restore()
        for service in switched:
            switch(service, old[service])
        if not existed and NETWORK in run('docker', 'network', 'ls', '--format', '{{.Name}}').splitlines():
            run('docker', 'network', 'rm', NETWORK)
        print('ROLLBACK_OK', flush=True)
        raise
    print('BOOKS_RELEASE_OK', flush=True)


if __name__ == '__main__':
    os.umask(0o077)
    path = SITE / '.books-release.lock'
    with (os.fdopen(9, 'rb') if len(sys.argv) == 5 else path.open('a')) as lock:
        require(os.path.samestat(os.fstat(lock.fileno()), path.stat()), 'release lock mismatch')
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        install(*sys.argv[1:])
