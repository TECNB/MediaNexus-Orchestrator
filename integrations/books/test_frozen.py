import json
import os
import sqlite3
import tempfile
import unittest
from contextlib import ExitStack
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
