import hashlib
import ipaddress
import json
import os
import stat
import tempfile
from pathlib import Path

if __package__:
    from . import frozen, maintenance, maintenance_db
else:
    import frozen, maintenance, maintenance_db


BASE = 'f2193afb442fcf9bbdc64ec74f77ac3963236974'
PENDING = '.books-java-transition'
BASELINE = '.books-java-baseline'
LABEL = 'org.opencontainers.image.revision'
require = maintenance.require


def unique(api, java):
    identities = api.run('docker', 'ps', '-q', '--no-trunc').split()
    rows = api.run('docker', 'inspect', '--format', '{{.Id}} {{.Image}} {{index .Config.Labels "com.docker.compose.service"}}',
                   *identities, timeout=10).splitlines()
    require(len(rows) == len(identities) and [line.split()[0] for line in rows
            if line.split()[1] == java['Image'] or line.split()[2:] == [api.JAVA]] == [java['Id']], 'Java not unique')
    return maintenance_db.java_process(api, java)


def no_connections(database, address):
    network = Path('/proc') / str(database['State']['Pid']) / 'net'
    peer = ipaddress.IPv4Address(address).packed[::-1].hex().upper()
    for table in ('tcp', 'tcp6'):
        for row in (network / table).read_text().splitlines()[1:]:
            fields = row.split()
            if fields[1].endswith(':0CEA') and fields[2].split(':')[0] in (peer, '0000000000000000FFFF0000' + peer):
                require(fields[3] == '06', 'old JDBC socket remains')


def stop(api, java, process):
    require(maintenance.generation(api.live(api.JAVA)) == maintenance.generation(java)
            and unique(api, java) == process, 'Java generation drift')
    api.run('docker', 'stop', '--timeout', '-1', java['Id'], timeout=90)
    stopped = api.docker('inspect', java['Id'])
    state = stopped['State']
    require(stopped['Id'] == java['Id'] and stopped['Image'] == java['Image'] and state['Status'] == 'exited'
            and state['StartedAt'] == java['State']['StartedAt'] and not state['Running'] and not state['Pid']
            and not state['OOMKilled'] and not state['Error'] and state['ExitCode'] in (0, 143)
            and not process.exists(), 'unconfirmed Java exit; reconcile without replay')


def dependencies(api, owner):
    require(api.retained_owner('KXO').accepted == owner.accepted and api.grant_present(owner)
            and api.verify_consumers([owner]), 'KXO grant or owner changed')
    marker = (owner.directory / 'manual-ingest').lstat()
    return [maintenance.generation(api.docker('inspect', name)) for name in (api.WORKER, api.BROKER)] + [
        maintenance.generation(api.live(api.WEB)), marker.st_dev, marker.st_ino,
        *[hashlib.sha256((api.SITE / name).read_bytes()).hexdigest() for name in ('books.env', 'compose.yaml')]]


def verify_baseline(api, owners):
    worker = api.docker('inspect', api.WORKER)
    if worker['Config']['Labels'][LABEL] != BASE:
        return
    path = api.SITE / BASELINE
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
            and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size < 16384, 'unsafe Java transition evidence')
    record = json.loads(path.read_bytes())
    java = api.live(api.JAVA)
    owner, = owners
    require(record['phase'] == 'ACTIVE' and record['old_exited'] and record['old'][0] != java['Id']
            and record['new'] == maintenance.generation(java) and record['owner'] == owner.accepted
            and record['dependencies'] == dependencies(api, owner) and record['versions'] == maintenance.versions(api)
            and record['database'] == list(maintenance_db.target(api, java)[2:]), 'Java transition drift')
    unique(api, java)


def compatible_client(before, after):
    actions = '"validate", "download", "receipt", "redownloadStatus", "redownload")'
    stages = 'Set.of("download", "redownload", "inspect", "publish", "refresh")'
    lease = '    public long stageLeaseMs() { return (settings.stageSeconds() + settings.querySeconds() + 10) * 1000L; }\n\n'
    require(after.count(actions) == after.count(stages) == after.count(lease) == 1
            and after.replace(actions, '"validate", "download", "receipt")').replace(stages,
                'Set.of("download", "inspect", "publish", "refresh")').replace(lease, '') == before,
            'unreviewed worker client protocol')


def upgrade(api, backend, frontend, *, guards=None):
    task = frozen.task()
    base = frozen.BASE if task else BASE
    baseline = api.SITE / (frozen.RECORD if task else BASELINE)
    pending = api.SITE / PENDING
    require(not os.path.lexists(pending) and not os.path.lexists(baseline), 'prior Java transition')
    owner, = api.check_owners('false')
    require(owner.source == 'KXO' and owner.revision == (base if task else maintenance.LEGACY), 'unexpected KXO generation')
    java = api.live(api.JAVA)
    require(all(item['Config']['Labels'][LABEL] == base for item in (java, api.docker('inspect', api.WORKER),
            api.docker('inspect', api.BROKER))) and api.live(api.WEB)['Config']['Labels'][LABEL] == (frozen.WEB_BASE if task else frontend),
            'unexpected Java baseline')
    repo = api.ROOT / 'MediaNexus-Orchestrator'
    worker_files = [] if task else ['integrations/books/worker.py']
    git = ('git', '--no-replace-objects', '-C', str(repo))
    changed = api.run(*git, 'diff', '--name-only', base, backend, '--',
            *worker_files, 'integrations/books/inspection', 'integrations/books/browser_runtime/bridge.py',
            'src/main/java/com/medianexus/orchestrator/integration/books', 'src/main/java/com/medianexus/orchestrator/mapper/BooksTaskMapper.java',
            'src/main/java/com/medianexus/orchestrator/service/BooksTaskRunner.java', 'src/main/resources')
    if changed:
        require(task and changed == 'src/main/java/com/medianexus/orchestrator/integration/books/BooksWorkerClient.java',
                'worker protocol drift')
        compatible_client(*(api.run(*git, 'cat-file', 'blob', revision + ':' + changed) for revision in (base, backend)))
    api.write_capability(owner)
    shared, private = api.bindings()
    require(api.existing_shelf(backend, {**shared, **private}, True), 'shelf drift')
    api.healthy(api.JAVA, java['Image'])
    process = unique(api, java)
    database = maintenance_db.target(api, java)
    address = java['NetworkSettings']['Networks'][maintenance_db.NETWORK]['IPAddress']
    path = api.SITE / 'images.env'
    require(not path.is_symlink() and path.is_file(), 'invalid image config')
    before = path.read_bytes()
    line = ('WEBSITE_JAVA_IMAGE=' + java['Image']).encode()
    require(before.splitlines().count(line) == 1 and before.count(line) == 1, 'Java image drift')
    record = dict(old=maintenance.generation(java), owner=owner.accepted, dependencies=dependencies(api, owner),
                  versions=[backend, frontend], database=list(database[2:]))
    image = api.build('medianexus-orchestrator', backend, repo)
    if task:
        require(guards is not None and maintenance.versions(api) == [backend, frontend], 'frozen versions drift')
        books = api.SITE / 'books.env'
        require(not books.is_symlink() and books.is_file(), 'invalid books config')
        original = books.read_bytes()
        flag = b'BOOKS_KXO_MANUAL_INGEST=true\n'
        require(original.splitlines(keepends=True).count(flag) == 1 and original.count(flag) == 1, 'manual config drift')
        readonly = original.replace(flag, b'')
        record['task'] = task
        record['proof'] = guards.enter_context(maintenance.admission(api, [owner], image=image))
    require(dependencies(api, owner) == record['dependencies'] and path.read_bytes() == before
            and maintenance_db.target(api, api.live(api.JAVA)) == database, 'prebuild drift')
    backup = Path(tempfile.mkdtemp(prefix='before-books-java-', dir=api.SITE))
    api.atomic(backup / 'images.env', before)
    if task:
        api.atomic(backup / 'books.env', original)
    maintenance.sync_directory(backup)
    record.update(backup=backup.name, target=image)

    def save(phase):
        record['phase'] = phase
        api.atomic(pending, json.dumps(record, sort_keys=True).encode())
        maintenance.sync_directory(api.SITE)
        print('BOOKS_JAVA', phase, flush=True)

    def start(data, expected):
        api.atomic(path, data)
        api.run(*api.COMPOSE, 'up', '-d', '--no-deps', '--no-build', '--pull', 'never', api.JAVA, timeout=100)
        current = api.live(api.JAVA)
        require(current['Image'] == expected and current['Id'] != java['Id'], 'unexpected Java replacement')
        if task:
            frozen.readonly(current)
        return current

    save('STOPPING')
    stop(api, java, process)
    record['old_exited'] = True
    save('EXITED')
    if task:
        require(books.read_bytes() == original, 'books config changed')
        api.atomic(books, readonly)
        maintenance.sync_directory(api.SITE)
        record['dependencies'][-2] = hashlib.sha256(readonly).hexdigest()
        frozen.check_config(api)
    database_container = api.docker('inspect', 'oracle-mysql')
    require(maintenance.generation(database_container)[:2] == list(database[2:4]), 'database drift')
    try:
        no_connections(database_container, address)
    except RuntimeError:
        save('RESTORING')
        if task:
            start(before, java['Image'])
        else:
            api.run('docker', 'start', java['Id'], timeout=45)
        api.healthy(api.JAVA, java['Image'])
        require(dependencies(api, owner) == record['dependencies'], 'restoration drift')
        save('RESTORED')
        raise
    save('SWITCHING')
    current = start(before.replace(line, ('WEBSITE_JAVA_IMAGE=' + image).encode()), image)
    record['new'] = maintenance.generation(current)
    save('VERIFYING')
    try:
        api.healthy(api.JAVA, image)
    except RuntimeError:
        save('RESTORING')
        stop(api, current, unique(api, current))
        start(before, java['Image'])
        api.healthy(api.JAVA, java['Image'])
        require(dependencies(api, owner) == record['dependencies'], 'restoration drift')
        save('RESTORED')
        raise
    require(dependencies(api, owner) == record['dependencies'] and maintenance_db.target(api, api.live(api.JAVA))[2:] == database[2:]
            and maintenance.generation(api.live(api.JAVA)) == record['new'], 'unexpected Java or dependency change')
    unique(api, current)
    if task:
        require(frozen.snapshot(api, current) == record['proof'], 'frozen evidence drift after switch')
        maintenance.idle_worker(api)
    save('ACTIVE')
    pending.rename(baseline)
    maintenance.sync_directory(api.SITE)
