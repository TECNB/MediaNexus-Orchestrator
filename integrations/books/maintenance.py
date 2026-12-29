import fcntl
import hashlib
import io
import json
import os
import re
import stat
import subprocess
import tempfile
from contextlib import contextmanager, redirect_stdout
from pathlib import Path

if __package__:
    from . import frozen
    from .maintenance_db import check_database, java_process
    from .browser_runtime import manual_control, resident
else:
    import frozen
    from maintenance_db import check_database, java_process
    from browser_runtime import manual_control, resident


MODES = ('MAINT_DETACH', 'MAINT_RECOVER', 'MAINT_RETIRE')
LEGACY = 'b0859eee116b9de3eb7a86095c679b2d37d8150e'
JOURNAL = '.books-kxo-maintenance'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def unlocked(site):
    require(not os.path.lexists(site / JOURNAL), 'KXO maintenance unresolved')


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


@contextmanager
def admission(api, owners, *, preview=False, image=None):
    java = api.live(api.JAVA)
    if frozen.task() and image is None:
        record = frozen.read(api)
        owner, = owners
        require(record['new'] == generation(java) and record['owner'] == owner.accepted
                and api.grant_present(owner) and record['dependencies'] == api.java_upgrade.dependencies(api, owner),
                'frozen Java baseline changed')
        check_work(api, owners, manual=True)
        yield
        return
    process = java_process(api, java)
    gate = process / 'root/tmp/books-kxo-admission-v1'
    info = gate.lstat()
    require(stat.S_ISREG(info.st_mode) and stat.S_IMODE(info.st_mode) == 0o600 and info.st_nlink == 1
            and info.st_size == 0 and info.st_uid == process.stat().st_uid
            and any(os.readlink(item) == '/tmp/books-kxo-admission-v1' and os.path.samestat(info, item.stat())
                    for item in (process / 'fd').iterdir()), 'missing live Java admission gate')
    with os.fdopen(os.open(gate, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as lease:
        require(os.path.samestat(info, os.fstat(lease.fileno())), 'admission gate changed')
        if not preview:
            fcntl.lockf(lease, fcntl.LOCK_SH | fcntl.LOCK_NB)
        proof = None
        if image is not None:
            require(frozen.task() and not preview, 'explicit frozen task required')
            proof = frozen.snapshot(api, java, image)
            worker = idle_worker(api)
        else:
            worker = check_work(api, owners, manual=True)
        current = api.live(api.JAVA)
        require(current['Id'] == java['Id'] and current['State']['StartedAt'] == java['State']['StartedAt']
                and os.path.samestat(info, gate.lstat()) and api.docker('inspect', api.WORKER)['Id'] == worker,
                'admission generation changed')
        yield proof


def check_work(api, owners, *, manual=False):
    require(api.verify_consumers(owners) is manual, 'unexpected manual ingest state')
    java = api.live(api.JAVA)
    settings = java['Config']['Env']
    require(java['State']['Running'] and [item for item in settings if item.startswith('BOOKS_MANGA_CRON=')]
            == ['BOOKS_MANGA_CRON=-'], 'scheduled work not disabled')
    broker = api.docker('inspect', api.BROKER)
    for key in ('BOOKS_KOMGA_ALLOW_SCAN', 'BOOKS_GRIMMORY_ALLOW_SCAN'):
        expected = 'true' if manual and key == 'BOOKS_KOMGA_ALLOW_SCAN' else 'false'
        require([item for item in broker['Config']['Env'] if item.startswith(key + '=')] == [key + '=' + expected],
                'shelf capability drift')
    if frozen.task():
        frozen.verify(api, java)
        return idle_worker(api)
    api.check_stage()
    for entry in api.KXO_STAGE.iterdir():
        info = entry.lstat()
        require(entry.name in ('.lock-manga', '.lock-quark', '.lock-inspection', '.lock-novels')
                and stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size == 0
                and info.st_uid == info.st_gid == 1001 and stat.S_IMODE(info.st_mode) == 0o600,
                'reconcile persistent intents before maintenance')
    check_database(api, java)
    return idle_worker(api)


def idle_worker(api):
    worker = api.docker('inspect', api.WORKER)
    net = Path('/proc') / str(worker['State']['Pid']) / 'net'
    states = [row.split()[3] for table in ('tcp', 'tcp6') for row in (net / table).read_text().splitlines()[1:]
              if row.split()[1].endswith(f':{8786:04X}')]
    require(states.count('0A') == 1 and set(states) <= {'0A', '06'}, 'worker busy or unknown')
    return worker['Id']


def protocol(api, owner):
    legacy = owner.revision == LEGACY
    files = ['runtime.py', 'manual_control.py', 'bridge.py']
    if legacy:
        require(owner.identity == '2064:2228747' and owner.old_id.startswith('f2528718e573')
                and owner.directory.name == 'kxo', 'not the registered legacy generation')
    else:
        files.append('maintenance_control.py')
        require(owner.directory.name != 'kxo', 'unreviewed resident protocol')
    base = 'integrations/books/browser_runtime/'
    for name in files:
        blob = subprocess.check_output(['git', '--no-replace-objects', '-C', str(api.ROOT / 'MediaNexus-Orchestrator'),
                                        'cat-file', 'blob', owner.revision + ':' + base + name])
        if name == 'maintenance_control.py':
            require(blob == Path(resident.__file__).with_name(name).read_bytes(), 'maintenance protocol drift')
        if name == 'runtime.py' and not legacy:
            require(b'from .maintenance_control import MaintenanceControl' in blob
                    and b'serve(source, control=MaintenanceControl())' in blob, 'missing maintenance dispatch')
        path = '/app/' + base + name
        require(api.run('docker', 'exec', owner.created[-1], 'sha256sum', path, timeout=8)
                == hashlib.sha256(blob).hexdigest() + '  ' + path, 'runtime provenance mismatch')
    return legacy


def idle_owner(api, owner):
    identity = owner.created[-1]
    members = api.run('docker', 'top', identity, '-eo', 'pid', timeout=8).split()[1:]
    require(members and all(pid.isdecimal() for pid in members), 'invalid process inventory')
    processes = {pid: (Path('/proc') / pid / 'comm').read_text().strip() for pid in members}
    require('x11vnc' not in processes.values(), 'desktop active')
    display_pid, = [pid for pid, name in processes.items() if name == 'Xvfb']
    proc = Path('/proc') / display_pid
    sockets = {os.readlink(entry) for entry in (proc / 'fd').iterdir()}
    rows = [line.split() for line in (proc / 'net/unix').read_text().splitlines()[1:]]
    for path in ('/ipc/kxo.sock', '/control/manual.sock'):
        endpoint, = [row for row in rows if row[-1] == path]
        require(endpoint[3:6] == ['00010000', '0001', '01'], 'pending browser connection')
    display, = [row[-1].split('/X')[-1] for row in rows if re.fullmatch(r'/tmp/\.X11-unix/X\d+', row[-1])
                and row[3:6] == ['00010000', '0001', '01'] and 'socket:[' + row[6] + ']' in sockets]
    require(api.run('docker', 'exec', '--user', '1001:1001', '-e', 'DISPLAY=:' + display, identity,
                    'python3', '-I', '-B', '-c', manual_control.IDLE, timeout=8) == 'IDLE', 'desktop not idle')
    marker = owner.marker.lstat()
    locks = [row.split() for row in Path('/proc/locks').read_text().splitlines()]
    device = f'{os.major(marker.st_dev):02x}:{os.minor(marker.st_dev):02x}:{marker.st_ino}'
    lock, = [row for row in locks if device in row]
    require(lock[1:4] == ['FLOCK', 'ADVISORY', 'WRITE'] and lock[4] in members and lock[5:] == [device, '0', 'EOF'],
            'exclusive browser lease not proven')


def sync_directory(folder):
    descriptor = os.open(folder, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def plan(api, mode):
    with redirect_stdout(io.StringIO()):
        operation = Operation(api, mode)
    return 'KXO:' + digest([mode, operation.record, operation.worker])


def versions(api):
    revisions = [api.run('git', '--no-replace-objects', '-C', str(api.ROOT / repo), 'rev-parse', 'HEAD')
                 for repo in ('MediaNexus-Orchestrator', 'MediaNexus')]
    require(all(re.fullmatch('[0-9a-f]{40}', revision) for revision in revisions), 'invalid maintenance versions')
    return revisions


def generation(container):
    require(container['State']['Running'], 'inactive service')
    return [container['Id'], container['State']['StartedAt'], container['Image']]


class Operation:
    committing = False
    unchanged = False
    finalize_only = False

    def __init__(self, api, mode):
        self.api = api
        self.path = api.SITE / JOURNAL
        revisions = versions(api)
        shared, private = api.bindings()
        require(api.existing_shelf(revisions[0], {**shared, **private}, False), 'readonly shelf baseline required')
        sources = api.inventory(mode, api.run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines())
        if mode == 'MAINT_DETACH':
            unlocked(api.SITE)
            self.record = {'ready': api.read_ready('KXO'), 'phase': 'ATTACHED', 'versions': revisions}
        else:
            info = self.path.lstat()
            require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and stat.S_IMODE(info.st_mode) == 0o600
                    and info.st_nlink == 1 and info.st_size < 16384, 'unsafe maintenance record')
            self.record = json.loads(self.path.read_bytes())
            require(self.record['versions'] == revisions, 'maintenance versions changed')
        phase = self.record['phase']
        ready = self.record['ready']
        if mode == 'MAINT_RETIRE' and phase == 'DESKTOP_RESTORED':
            require(not sources, 'unexpected owner after restoration')
            self.worker = check_work(api, [])
            self.verify_desktop()
            return
        require(mode in MODES and sources == ['KXO'] and ready == api.read_ready('KXO'), 'maintenance generation changed')
        if mode == 'MAINT_RECOVER':
            self.finalize_only = phase in ('RECOVERING', 'AWAIT_ADMIN', 'READONLY_RESTORED')
            require(self.finalize_only or phase in ('DETACHED', 'DETACHING'), 'cannot reattach after drain')
        if mode == 'MAINT_RETIRE':
            require(phase in ('DETACHED', 'DRAINING', 'QUIET', 'STOPPING', 'EXITED'), 'reconcile maintenance first')
        self.attached = mode == 'MAINT_DETACH'
        if phase in ('STOPPING', 'EXITED'):
            self.owner = resident.Resident(api.SITE, ready['revision'])
            self.worker = check_work(api, [])
            self.verify_target('detached')
            self.load_state(ready)
            self.exited()
            return
        expected = b'QUIESCED' if phase in ('DRAINING', 'QUIET') else b'READY'
        self.owner = api.retained_owner('KXO', phase=expected)
        require(self.owner.accepted == ready, 'ready drift')
        self.load_state(ready)
        self.target = [] if self.attached else [self.owner]
        if mode == 'MAINT_RECOVER' and phase == 'DETACHING':
            self.unchanged = api.docker('inspect', api.WORKER)['Id'] == self.record['worker_before']
        self.worker = check_work(api, [self.owner] if self.attached or self.unchanged or self.finalize_only else [])
        self.legacy = protocol(api, self.owner)
        require(not self.legacy or phase not in ('DRAINING', 'QUIET'), 'invalid legacy evidence')
        self.owner.validate()
        idle_owner(api, self.owner)
        if self.finalize_only or self.unchanged:
            self.verify_target('original' if self.unchanged else 'target')
        elif phase != 'ATTACHED':
            self.verify_target('detached' if phase != 'DETACHING' else 'target')

    def load_state(self, ready):
        owner = self.owner
        info = owner.folder.lstat()
        require(stat.S_ISDIR(info.st_mode) and info.st_uid == 0 and stat.S_IMODE(info.st_mode) == 0o700,
                'unsafe operation directory')
        info = owner.state.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
                and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size < 4096, 'unsafe operation record')
        state = json.loads(owner.state.read_bytes())
        if self.record['phase'] == 'ATTACHED':
            self.record['operation'] = digest(state)
        require(self.record['operation'] == digest(state), 'operation drift')
        owner.select_ipc(state)
        owner.created, owner.started, owner.old_id = ready['containers'], ready['started'], ready['old']
        owner.image, owner.network_id = ready['image'], ready['network']
        owner.identity, owner.lease, owner.restart = ready['profile'], ready['marker'], state['restart']
        owner.changed = owner.owner_started = True
        require(not self.api.grant_present(owner), 'manual authorization remains')
        owner.verify_marker()

    def save(self, phase):
        self.record['phase'] = phase
        data = json.dumps(self.record, sort_keys=True).encode()
        require(len(data) < 16384, 'maintenance evidence too large')
        self.api.atomic(self.path, data)
        sync_directory(self.path.parent)
        print('KXO_MAINTENANCE', phase, flush=True)

    def archive(self, phase):
        if self.record['phase'] != phase:
            self.save(phase)
        self.path.rename(self.path.with_name(JOURNAL + '-' + os.urandom(12).hex()))
        sync_directory(self.path.parent)

    def begin(self, backup):
        self.record['original'] = self.snapshot()
        self.record.pop('target', None)
        self.record.setdefault('backups', []).append(backup)
        self.record['worker_before'] = self.worker
        self.save('DETACHING' if self.attached else 'RECOVERING')

    def snapshot(self, images=None):
        api = self.api
        worker = api.docker('inspect', api.WORKER)
        files = {name: hashlib.sha256((api.SITE / name).read_bytes()).hexdigest()
                 for name in ('compose.yaml', 'images.env', 'books.env')}
        token, = [line for line in (api.SITE / 'books.env').read_text().splitlines() if line.startswith('BOOKS_WORKER_TOKEN=')]
        require(re.fullmatch('BOOKS_WORKER_TOKEN=[0-9a-f]{64}', token), 'invalid worker generation')
        services = [api.live(api.JAVA), api.live(api.WEB)] if images is None else []
        for item in [worker, *services[:1]]:
            require([line for line in item['Config']['Env'] if line.startswith('BOOKS_WORKER_TOKEN=')] == [token],
                    'worker generation mismatch')
        return dict(files=files, worker=generation(worker), images=images or [item['Image'] for item in services],
                    services=[generation(item) for item in services])

    def stage_target(self, java, web, worker):
        target = self.snapshot([java, web])
        require(target['worker'][2] == worker and target['worker'][0] != self.worker, 'unexpected replacement worker')
        self.record['target'] = target
        self.save(self.record['phase'])

    def verify_target(self, key):
        expected = self.record[key]
        actual = self.snapshot()
        require(all(actual[name] == expected[name] for name in ('files', 'worker', 'images'))
                and (not expected['services'] or actual['services'] == expected['services']), 'maintenance target drift')
        for service, image in zip((self.api.JAVA, self.api.WEB), actual['images']):
            self.api.healthy(service, image)
        self.api.run('docker', 'exec', actual['worker'][0], 'python', '-m', 'integrations.books.probe', timeout=35)
        require(actual == self.snapshot(), 'site changed during verification')
        return actual

    def finish_recovery(self):
        api = self.api
        self.committing = True
        self.record['target'] = self.verify_target('target')
        if self.record['phase'] != 'READONLY_RESTORED':
            self.save('AWAIT_ADMIN')
            with tempfile.TemporaryDirectory(prefix='books-recovery-', dir=api.SITE) as folder:
                api.confirm_admin(Path(folder), [self.owner], self.record['versions'][0])
        require(check_work(api, [self.owner]) == self.record['target']['worker'][0]
                and api.retained_owner('KXO', phase=b'READY').accepted == self.owner.accepted
                and not api.grant_present(self.owner) and versions(api) == self.record['versions'], 'recovery drift')
        self.verify_target('target')
        self.archive('READONLY_RESTORED')

    def cancel_unchanged(self):
        api = self.api
        backup = self.record['backups'][-1]
        require(self.unchanged and re.fullmatch('before-books-[a-z0-9_]+', backup), 'unverified rollback')
        for name in ('compose.yaml', 'images.env', 'books.env'):
            require((api.SITE / name).read_bytes() == (api.SITE / backup / name).read_bytes(), 'partial site switch')
        self.record['target'] = self.verify_target('original')
        self.finish_recovery()

    def before_switch(self):
        require(check_work(self.api, [self.owner] if self.attached else []) == self.worker, 'worker changed')
        require(self.api.retained_owner('KXO').accepted == self.owner.accepted, 'owner changed')
        idle_owner(self.api, self.owner)

    def switched(self, active, *, rollback=False):
        check_work(self.api, active)
        require(self.api.retained_owner('KXO').accepted == self.owner.accepted, 'owner changed')
        self.committing = True
        if rollback:
            original = self.record['original']
            current = self.snapshot()
            require(current['files'] == original['files'] and current['images'] == original['images']
                    and current['worker'][::2] == original['worker'][::2], 'rollback target drift')
            self.record['target'] = current
        if active:
            self.finish_recovery()
        else:
            self.record['detached'] = self.verify_target('target')
            self.save('DETACHED')

    def exited(self):
        owner = self.owner
        proof = 'SERIAL_HEALTH' if owner.revision == LEGACY else 'QUIESCED_STATUS'
        require(self.record.get('proof') == proof, 'no recorded drain evidence')
        runtime = self.api.docker('inspect', owner.created[-1])
        state = runtime['State']
        require(runtime['Id'] == owner.created[-1] and runtime['Image'] == owner.image and not runtime['RestartCount']
                and state['StartedAt'] == owner.started[-1] and state['Status'] == 'exited' and state['Pid'] == 0
                and not state['Running'] and not state['OOMKilled'] and not state['Error'] and state['ExitCode'] == 0
                and not os.path.lexists(owner.directory / 'kxo.sock') and not os.path.lexists(owner.control / 'manual.sock'),
                'normal owner exit not confirmed; never replay stop')
        gateway = self.api.docker('inspect', owner.created[0])
        require(gateway['Id'] == owner.created[0] and gateway['Image'] == owner.image
                and gateway['State']['StartedAt'] == owner.started[0] and gateway['State']['Running']
                and not gateway['RestartCount'], 'gateway generation changed')
        owner.no_other_mounts(resident=owner.created[-1])
        require(self.api.verify_ipc(owner) == self.record['ipc_backups'], 'backup inventory changed')
        require(owner.profile_identity() == owner.identity, 'profile changed during exit')
        owner.verify_marker()

    def verify_desktop(self):
        api, ready = self.api, self.record['ready']
        owner = resident.Resident(api.SITE, ready['revision'])
        owner.old_id, owner.restart = ready['old'], self.record['restart']
        owner.check_launcher_after_restore()
        require(generation(api.docker('inspect', owner.old_id)) == self.record['desktop'] and owner.original_healthy()
                and owner.profile_identity() == ready['profile'] and not os.path.lexists(owner.marker)
                and not os.path.lexists(owner.folder), 'restored desktop drift')
        receipt = api.SITE / self.record['retired_ready']
        require(re.fullmatch(r'\.retired-ready-kxo-[0-9a-f]{24}', receipt.name) and receipt.parent == api.SITE
                and stat.S_ISREG(receipt.lstat().st_mode) and receipt.stat().st_uid == 0 and receipt.stat().st_nlink == 1
                and stat.S_IMODE(receipt.stat().st_mode) == 0o600 and json.loads(receipt.read_bytes()) == ready,
                'retired receipt drift')
        self.verify_target('detached')

    def retire(self):
        phase = self.record['phase']
        if phase == 'DESKTOP_RESTORED':
            return self.archive(phase)
        owner, api = self.owner, self.api
        if phase not in ('STOPPING', 'EXITED'):
            self.record['ipc_backups'] = api.verify_ipc(owner)
            self.record['ipc_name'] = owner.directory.name
            if self.legacy:
                require(not api.run('docker', 'exec', owner.created[-1], 'python3', '-m',
                                    'integrations.books.browser_runtime.runtime', 'health', timeout=10),
                        'legacy serial barrier failed')
                self.record['proof'] = 'SERIAL_HEALTH'
            else:
                if phase == 'DETACHED':
                    self.save('DRAINING')
                    with owner.controller() as channel:
                        channel.sendall(b'DRAIN\n')
                        response = manual_control.command(channel)
                    if response == b'BUSY':
                        require(api.retained_owner('KXO', phase=b'READY').accepted == owner.accepted
                                and not api.grant_present(owner) and check_work(api, []) == self.worker,
                                'unverified busy generation')
                        self.save('DETACHED')
                        raise RuntimeError('DRAIN busy; still detached')
                    require(response == b'QUIET', 'unknown drain result')
                    self.save('QUIET')
                self.record['proof'] = 'QUIESCED_STATUS'
            require(check_work(api, []) == self.worker and not api.grant_present(owner)
                    and api.verify_ipc(owner) == self.record['ipc_backups'], 'maintenance drift')
            expected = b'READY' if self.legacy else b'QUIESCED'
            require(api.retained_owner('KXO', phase=expected).accepted == owner.accepted, 'owner changed')
            idle_owner(api, owner)
            self.save('STOPPING')
            api.run('docker', 'stop', '--timeout', '-1', owner.created[-1], timeout=55)
        self.exited()
        self.save('EXITED')
        require(api.read_ready('KXO') == self.record['ready'] and check_work(api, []) == self.worker, 'release drift')
        self.record['restart'] = owner.restart
        self.record['retired_ready'] = '.retired-ready-kxo-' + os.urandom(12).hex()
        self.save('RESTORING')
        owner.retire(exited=owner.created[-1])
        require(api.read_ready('KXO') == self.record['ready'], 'receipt changed')
        self.record['desktop'] = generation(api.docker('inspect', owner.old_id))
        api.ready_file('KXO').rename(api.SITE / self.record['retired_ready'])
        self.archive('DESKTOP_RESTORED')
