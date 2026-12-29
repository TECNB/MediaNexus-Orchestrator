import json
import os
import sqlite3
import tempfile
import time
import unittest
from contextlib import ExitStack
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import Mock, patch

from . import frozen, install, maintenance


TASK = '11111111-1111-4111-8111-111111111111'
ITEM = 'KXO:12:34'


class EvidenceTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        self.root = Path(stack.enter_context(tempfile.TemporaryDirectory())).resolve()
        stack.enter_context(patch.dict(os.environ, BOOKS_PRESERVE_TASK=TASK))
        self.api = Mock(KXO_STAGE=self.root, SITE=self.root.parent)
        self.folder = self.root / TASK
        self.folder.mkdir(mode=0o700)
        self.sent = self.folder / 'KXO-12-34.sent'
        self.sent.touch(mode=0o600)
        self.intent = self.folder / ('.intent-' + frozen.digest(ITEM))
        self.intent.touch(mode=0o600)
        self.intent.write_text(frozen.digest(dict(source='KXO', taskId=TASK, itemId=ITEM, replaceExisting=False)))
        original = Path.lstat
        def owned(path):
            info = original(path)
            if self.root not in path.parents:
                return info
            return Mock(st_mode=info.st_mode, st_dev=info.st_dev, st_ino=info.st_ino, st_size=info.st_size,
                        st_nlink=info.st_nlink, st_mtime_ns=info.st_mtime_ns, st_ctime_ns=info.st_ctime_ns,
                        st_uid=1001, st_gid=1001)
        stack.enter_context(patch.object(Path, 'lstat', owned))
        self.query = stack.enter_context(patch.object(frozen.maintenance_db, 'check_database', return_value='a' * 64))

    def snapshot(self):
        return frozen.snapshot(self.api, 'java')

    def test_preserve_and_detect_same_name_replacement(self):
        first = self.snapshot()
        self.assertEqual(first, self.snapshot())
        self.query.assert_called_with(self.api, 'java', frozen=(TASK, ITEM), image=None)
        self.sent.rename(self.root.parent / (self.root.name + '-old'))
        self.addCleanup((self.root.parent / (self.root.name + '-old')).unlink)
        self.sent.touch(mode=0o600)
        self.assertNotEqual(first, self.snapshot())
        self.query.return_value = 'b' * 64
        self.assertNotEqual(first, self.snapshot())

    def test_reject_foreign_task_partial_payload_or_corrupt_intent(self):
        for path in (self.root / 'another', self.folder / 'tmp', self.folder / 'KXO-12-34.epub'):
            path.touch()
            with self.assertRaises(RuntimeError):
                self.snapshot()
            path.unlink()
        self.intent.write_text('a' * 64)
        with self.assertRaises(RuntimeError):
            self.snapshot()
        self.query.assert_not_called()

    def test_missing_or_linked_marker(self):
        self.sent.unlink()
        with self.assertRaises(RuntimeError):
            self.snapshot()
        self.sent.symlink_to(self.intent)
        with self.assertRaises(RuntimeError):
            self.snapshot()

    def test_drift_during_read(self):
        self.query.side_effect = lambda *args, **kwargs: self.sent.write_bytes(b'x')
        with self.assertRaises(RuntimeError):
            self.snapshot()


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        site = Path(stack.enter_context(tempfile.TemporaryDirectory())).resolve()
        stack.enter_context(patch.dict(os.environ, BOOKS_PRESERVE_TASK=TASK))
        self.api = api = Mock(SITE=site, atomic=install.atomic, JAVA='java', WORKER='worker', BROKER='broker')
        api.maintenance.generation = maintenance.generation
        api.maintenance.check_work = maintenance.check_work
        api.maintenance.idle_worker = stack.enter_context(patch.object(maintenance, 'idle_worker'))
        api.maintenance.versions.return_value = ['new', 'web']
        api.grant_present.return_value = api.verify_consumers.return_value = False
        old = dict(profile='profile', old='desktop', revision=frozen.BASE, containers=['old'])
        self.owner = api.retained_owner.return_value
        self.owner.accepted = dict(old, revision='new', containers=['new'], handoff='login-only-v1')
        self.record = site / frozen.RECORD
        self.config = site / 'books.env'
        self.config.write_text('BOOKS_READ_ONLY=true\nBOOKS_MANGA_CRON=-\n')
        self.java = dict(Id='readonly', State=dict(Running=True, StartedAt='now'), Image='image',
                         Config=dict(Env=self.config.read_text().splitlines(), Labels={'org.opencontainers.image.revision':'new'}))
        api.live.return_value = self.java
        api.docker.return_value = {'Config': {'Env': ['BOOKS_KOMGA_ALLOW_SCAN=false', 'BOOKS_GRIMMORY_ALLOW_SCAN=false']}}
        self.process = site / 'proc'
        (self.process / 'root/tmp').mkdir(parents=True)
        api.java_upgrade.unique.return_value = self.process
        api.switch.side_effect = self.start
        self.proof = stack.enter_context(patch.object(frozen, 'snapshot', return_value='proof'))
        stack.enter_context(patch.object(frozen.maintenance_db, 'target', return_value=('id','start','db')))
        stack.enter_context(patch.object(frozen, 'check_config'))
        original = Path.lstat
        def owned(path):
            info = original(path)
            if path != self.record:
                return info
            return Mock(st_mode=info.st_mode, st_uid=0, st_nlink=1, st_size=info.st_size)
        stack.enter_context(patch.object(Path, 'lstat', owned))
        frozen.save(api, dict(phase='ACTIVE', versions=['new','web'], task=TASK, old_exited=True,
                              owner=old, database=['db'], proof='proof'))

    def prepare(self):
        frozen.finish_verified(self.api)
        frozen.guard(self.api, 'INGEST_ENABLE')
        self.api.grant_present.return_value = self.api.verify_consumers.return_value = True
        self.api.docker.return_value['Config']['Env'][0] = 'BOOKS_KOMGA_ALLOW_SCAN=true'

    def start(self, service, image):
        phase = json.loads(self.record.read_text())
        self.assertEqual(phase['phase'], 'RELEASING')
        self.marker = self.process / 'root/tmp' / ('books-thaw-' + phase['gate'])
        self.marker.with_suffix('.waiting').touch(mode=0o600)
        self.api.live.return_value = dict(self.java, Id='enabled', Config={'Env': self.config.read_text().splitlines()})

    def release(self):
        decision = frozen.prepare_release(self.api, 'image')
        frozen.release(self.api, decision, 'BOOKS_KXO_MANUAL_INGEST=true\n')

    def test_verified_finish_to_manual_only(self):
        with self.assertRaises(RuntimeError):
            frozen.guard(self.api, 'INGEST_ENABLE')
        self.prepare()
        self.release()
        self.assertFalse(self.record.exists())
        self.assertTrue(self.marker.is_file())
        archive = json.loads(frozen.archive(self.api).read_text())
        self.assertEqual((archive['phase'], archive['proof'], archive['task']), ('THAWED','proof',TASK))
        self.api.switch.assert_called_once_with('java','image')

    def test_generation_or_task_changed_before_release(self):
        self.prepare()
        self.owner.accepted['containers'] = ['other']
        with self.assertRaises(RuntimeError):
            self.release()
        self.owner.accepted['containers'] = ['new']
        self.proof.return_value = 'changed'
        with self.assertRaises(RuntimeError):
            self.release()
        self.api.switch.assert_not_called()

    def test_late_drift_never_opens_gate_or_replays(self):
        self.prepare()
        self.proof.side_effect = ['proof', 'changed']
        with self.assertRaises(RuntimeError):
            self.release()
        self.assertFalse(self.marker.exists())
        self.assertEqual(json.loads(self.record.read_text())['phase'], 'RELEASING')
        with self.assertRaises(RuntimeError):
            self.release()
        self.api.switch.assert_called_once()

    def test_busy_before_commit_keeps_readonly(self):
        self.prepare()
        self.api.maintenance.idle_worker.side_effect = RuntimeError('busy')
        with self.assertRaisesRegex(RuntimeError, 'busy'):
            self.release()
        self.api.switch.assert_not_called()
        self.assertNotIn('MANUAL', self.config.read_text())


class ForwardTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        site = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        stack.enter_context(patch.dict(os.environ, BOOKS_PRESERVE_TASK=frozen.PRESERVED))
        self.api = api = Mock(SITE=site, ROOT=site)
        self.target = ['a' * 40, frozen.PRIVACY[1]]
        api.maintenance.versions.return_value = self.target
        api.maintenance.generation.side_effect = lambda row: row['Id']
        api.verify_consumers.return_value = False
        self.record = dict(versions=frozen.ORIGIN, task=frozen.PRESERVED, proof='proof', old_exited=True, phase='ACTIVE')
        self.receipt = dict(original=self.record.copy(), target=self.target.copy(), running=list(range(4)), config=[])
        for name in ('compose.yaml', 'books.env', 'images.env'):
            (site / name).write_bytes(b'')
            self.receipt['config'].append(frozen.hashlib.sha256(b'').hexdigest())
        stack.enter_context(patch.object(frozen, 'protected', side_effect=lambda path: self.receipt if path.name == frozen.FORWARD else self.record))
        stack.enter_context(patch.object(frozen, 'evidence', return_value=('KXO:20246:1001', 'stamp')))
        self.tree = stack.enter_context(patch.object(frozen, 'check_forward_tree'))
        self.label = 'org.opencontainers.image.revision'
        self.rows = [dict(Id=index, Config=dict(Labels={self.label: sha}, Env=['BOOKS_KOMGA_ALLOW_SCAN=false',
                     'BOOKS_GRIMMORY_ALLOW_SCAN=false']), State=dict(Health=dict(Status='healthy')))
                     for index, sha in enumerate([*frozen.ORIGIN, frozen.ORIGIN[0], frozen.ORIGIN[0]])]
        api.live.return_value = self.rows[1]
        api.docker.side_effect = lambda action, name: self.rows[2 if name == api.WORKER else 3]

    def test_only_whole_baseline_or_whole_target(self):
        check = lambda baseline: frozen.check_run(self.api, self.record, self.rows[0], baseline=baseline)
        check(True)
        self.rows[0]['Config']['Labels'][self.label] = self.target[0]
        for baseline in (True, False):
            with self.assertRaises(RuntimeError):
                check(baseline)
        self.rows[1]['Config']['Labels'][self.label] = self.target[1]
        self.rows[2]['Config']['Labels'][self.label] = self.target[0]
        check(False)
        self.rows[3]['Id'] = 9
        with self.assertRaises(RuntimeError):
            check(False)

    def test_partial_sync_and_mutated_proof(self):
        self.assertEqual(frozen.read(self.api)['versions'], frozen.ORIGIN)
        for index in (0, 1):
            versions = self.target.copy()
            versions[index] = frozen.ORIGIN[index]
            self.api.maintenance.versions.return_value = versions
            with self.assertRaises(RuntimeError):
                frozen.read(self.api)
        self.api.maintenance.versions.return_value = self.target
        self.record['proof'] = 'other'
        with self.assertRaises(RuntimeError):
            frozen.read(self.api)

    def test_restart_and_config_drift(self):
        self.rows[0]['Id'] = 7
        with self.assertRaises(RuntimeError):
            frozen.check_run(self.api, self.record, self.rows[0], baseline=True)
        self.rows[0]['Id'] = 0
        (self.api.SITE / 'books.env').write_bytes(b'changed')
        with self.assertRaises(RuntimeError):
            frozen.check_run(self.api, self.record, self.rows[0], baseline=True)

    def test_no_privacy_downgrade_on_recovery(self):
        before = {'images.env': b'WEBSITE_JAVA_IMAGE=a\nWEBSITE_WEB_IMAGE=b\n', 'books.env': b'detached'}
        result = frozen.forward_recovery(before, {'JAVA':'a', 'WEB':'b'}, 'c', 'd')
        self.assertEqual(result, {'images.env': b'WEBSITE_JAVA_IMAGE=c\nWEBSITE_WEB_IMAGE=d\n', 'books.env': b'detached'})
        with self.assertRaises(RuntimeError):
            frozen.forward_recovery(before, {'JAVA':'wrong', 'WEB':'b'}, 'c', 'd')


class CompleteTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        site = Path(stack.enter_context(tempfile.TemporaryDirectory())).resolve()
        stack.enter_context(patch.dict(os.environ, BOOKS_PRESERVE_TASK=frozen.PRESERVED))
        self.api = api = Mock(SITE=site, JAVA='java', WEB='web', WORKER='worker', BROKER='broker', atomic=install.atomic)
        api.java_upgrade.PENDING = '.books-java-transition'
        api.java_upgrade.LABEL = 'org.opencontainers.image.revision'
        api.maintenance.generation = maintenance.generation
        api.maintenance.versions.return_value = frozen.RUNNING
        api.inventory.return_value = ['KXO']
        api.verify_consumers.return_value = api.grant_present.return_value = True
        api.bindings.return_value = ({}, {})
        self.owner = owner = api.retained_owner.return_value
        owner.revision, owner.old_id, owner.identity = frozen.RUNNING[0], 'desktop', 'profile'
        owner.accepted = dict(revision=owner.revision, containers=['resident'])
        self.original = dict(versions=frozen.ORIGIN, task=frozen.PRESERVED, phase='ACTIVE', old_exited=True,
                             backup='backup', dependencies=[], new=[], old=[], target='target', database=['db'],
                             owner=dict(old=owner.old_id, profile=owner.identity, revision=frozen.BASE), proof='proof')
        self.audit = dict(original=self.original.copy(), target=frozen.RUNNING, config=[], running=[])
        self.path = site / frozen.RECORD
        self.process = process = site / '123'
        api.java_upgrade.unique.return_value = process
        (process / 'root/tmp').mkdir(parents=True)
        (process / 'fd').mkdir()
        (process / 'stat').write_text('1 ' * 22)
        lease = process / 'root/tmp/books-kxo-admission-v1'
        lease.touch(mode=0o600)
        (process / 'fd/1').symlink_to(lease)
        stack.enter_context(patch.object(os, 'readlink', return_value='/tmp/books-kxo-admission-v1'))
        for name in ('.books-release.lock', 'books.env', 'compose.yaml', 'images.env'):
            (site / name).touch()
        install.atomic(site / frozen.FORWARD, json.dumps(self.audit).encode())
        def iso(stamp):
            return datetime.fromtimestamp(stamp, timezone.utc).strftime('%Y-%m-%dT%H:%M:%S.%f000Z')
        prior = ['b' * 64, iso(time.time()-45), 'sha256:' + 'a'*64]
        self.record = dict(self.original, phase='RELEASING', verified=frozen.digest(owner.accepted),
                           readonly_java=prior, gate='d'*64)
        frozen.save(api, self.record)
        time.sleep(0.01)
        now = iso(time.time())
        self.rows = [dict(Id=str(index)*64, Image=prior[2], RestartCount=0, Created=now,
                          State=dict(StartedAt=now, Running=True, Error='', OOMKilled=False, Health=dict(Status='healthy')),
                          Config=dict(Labels={api.java_upgrade.LABEL: version}, Env=[]))
                     for index, version in enumerate([*frozen.RUNNING, frozen.RUNNING[0], frozen.RUNNING[0]])]
        for index, row in enumerate(self.rows[1:], 1):
            row['Image'] = 'sha256:' + str(index)*64
        self.rows[0]['Config']['Env'] = ['BOOKS_READ_ONLY=true','BOOKS_MANGA_CRON=-','BOOKS_KXO_MANUAL_INGEST=true',
                                         'BOOKS_KXO_THAW=' + self.record['gate']]
        api.live.side_effect = lambda name: self.rows[int(name == api.WEB)]
        api.docker.side_effect = lambda *args: (next(row for row in self.rows if row['Image'] == args[-1])
                                                if args[0] == 'image' else self.rows[2 + int(args[-1] == api.BROKER)])
        self.marker = process / 'root/tmp' / ('books-thaw-' + self.record['gate'])
        self.waiting = self.marker.with_suffix('.waiting')
        time.sleep(0.01)
        self.waiting.touch(mode=0o600)
        stack.enter_context(patch.object(frozen, 'check_forward_tree'))
        stack.enter_context(patch.object(frozen, 'check_config'))
        stack.enter_context(patch.object(frozen, 'evidence', return_value=('KXO:20246:1001','stamp')))
        self.proof = stack.enter_context(patch.object(frozen, 'snapshot', return_value='proof'))
        stack.enter_context(patch.object(frozen.maintenance_db, 'target', return_value=('id','start','db')))
        original_lstat = Path.lstat
        def owned(path):
            info = original_lstat(path)
            if path == self.waiting:
                return Mock(st_mode=info.st_mode, st_uid=info.st_uid, st_nlink=info.st_nlink, st_size=info.st_size,
                            st_dev=info.st_dev, st_ino=info.st_ino, st_ctime=info.st_ctime,
                            st_ctime_ns=info.st_ctime_ns, st_mtime_ns=info.st_ctime_ns)
            if path not in (self.path, site / frozen.FORWARD):
                return info
            return Mock(st_mode=info.st_mode, st_uid=0, st_nlink=1, st_size=info.st_size,
                        st_ctime=info.st_ctime, st_ctime_ns=info.st_ctime_ns)
        stack.enter_context(patch.object(Path, 'lstat', owned))
        self.pin = frozen.generation_pin(api, self.rows, process, self.waiting.lstat())

    def test_preview_complete_archive_once(self):
        original = self.path.read_bytes()
        frozen.complete(self.api, 'preview', self.pin)
        self.assertEqual(self.path.read_bytes(), original)
        self.assertTrue(self.waiting.exists())
        phases = []
        def save(path, data):
            phases.append(json.loads(data)['phase'])
            install.atomic(path, data)
        self.api.atomic = save
        frozen.complete(self.api, 'complete', self.pin)
        self.assertEqual(phases, ['CHECKED','THAWED'])
        self.assertTrue(self.marker.exists())
        self.assertFalse(self.waiting.exists() or self.path.exists())
        self.assertEqual(json.loads(frozen.archive(self.api).read_bytes()),
                         dict(self.record, phase='THAWED', enabled_java=maintenance.generation(self.rows[0])))
        with self.assertRaises(FileNotFoundError):
            frozen.complete(self.api, 'complete', self.pin)
        self.api.switch.assert_not_called()

    def test_unknown_field_or_wrong_phase(self):
        for change in (dict(extra=True), dict(phase='CHECKED'), dict(phase='ACTIVE'), dict(gate='bad'),
                       dict(verified='bad'), dict(proof='other'), dict(readonly_java=['bad']), dict(enabled_java=[])):
            with self.assertRaises(RuntimeError):
                frozen.compare_original(self.original, dict(self.record, **change))

    def test_process_and_waiting_drift(self):
        (self.process / 'stat').write_text('2 ' * 22)
        with self.assertRaises(RuntimeError):
            frozen.complete(self.api, 'complete', self.pin)
        (self.process / 'stat').write_text('1 ' * 22)
        self.waiting.rename(self.waiting.with_suffix('.old'))
        self.waiting.touch(mode=0o600)
        with self.assertRaises(RuntimeError):
            frozen.complete(self.api, 'complete', self.pin)
        self.assertFalse(self.marker.exists())

    def test_changed_database_or_verified_owner(self):
        self.proof.return_value = 'changed'
        with self.assertRaises(RuntimeError):
            frozen.complete(self.api, 'complete', self.pin)
        self.proof.assert_called_once_with(self.api, self.rows[0])
        self.proof.return_value = 'proof'
        self.owner.accepted['containers'] = ['other']
        with self.assertRaises(RuntimeError):
            frozen.complete(self.api, 'complete', self.pin)
        self.assertEqual(json.loads(self.path.read_bytes()), self.record)
        self.assertFalse(self.marker.exists())

    def test_changed_forward_receipt(self):
        install.atomic(self.api.SITE / frozen.FORWARD, json.dumps(dict(self.audit, config=['other'])).encode())
        with self.assertRaises(RuntimeError):
            frozen.complete(self.api, 'complete', self.pin)
        self.assertTrue(self.waiting.exists())


class QueryTests(unittest.TestCase):
    def test_fixed_predicate_and_late_changes(self):
        source = Path(__file__).resolve().parents[2] / 'src/main/java/com/medianexus/orchestrator/maintenance/BooksMaintenanceCheck.java'
        query = source.read_text().split('String FROZEN = """')[1].split('"""')[0]
        query = 'SELECT i.task_id FROM books_task_items i JOIN' + query.split('FROM books_task_items i JOIN')[1]
        db = sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.executescript('''CREATE TABLE books_task_items(task_id,item_id,selection_key,ordinal,source,stage,state,due,
            started,version,replace_existing,artifact_id,size_bytes,download_ms,inspect_ms,publish_ms,refresh_ms,
            refresh_attempts,owner_id); CREATE TABLE books_manual_kxo(task_id,owner_id);
            CREATE TABLE users(id,user_role); INSERT INTO users VALUES(7,'ADMIN');
            CREATE TABLE books_manga_subscription(follow_enabled,auto_download);''')
        params = (TASK, ITEM, frozen.digest(ITEM))
        db.execute("INSERT INTO books_task_items VALUES(?,?,?,1,'KXO','DOWNLOAD','VERIFY',9223372036854775807,0,4,0,NULL,NULL,2857,0,0,0,0,7)", params)
        db.execute('INSERT INTO books_manual_kxo VALUES(?,7)', (TASK,))
        db.commit()
        self.assertEqual(db.execute(query, params).fetchall(), [(TASK,)])
        for change in ["state='RUNNING'", 'due=0', 'started=1', 'version=6', 'size_bytes=0', "artifact_id='file'",
                       'owner_id=8', 'replace_existing=1', "stage='INSPECT'", "selection_key='other'"]:
            db.execute('UPDATE books_task_items SET ' + change)
            self.assertFalse(db.execute(query, params).fetchall(), change)
            db.rollback()
        for change in ['INSERT INTO books_task_items SELECT * FROM books_task_items',
                       'INSERT INTO books_manual_kxo SELECT * FROM books_manual_kxo',
                       'DELETE FROM books_manual_kxo', 'DELETE FROM users', 'INSERT INTO books_manga_subscription VALUES(1,0)']:
            db.execute(change)
            self.assertFalse(db.execute(query, params).fetchall(), change)
            db.rollback()
