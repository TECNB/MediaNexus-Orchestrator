import json
import os
import subprocess
import tempfile
import unittest
from contextlib import ExitStack, nullcontext
from pathlib import Path
from unittest.mock import Mock, patch

from . import install, java_upgrade as upgrade


class UpgradeTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        self.site = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        self.api = Mock(SITE=self.site, ROOT=self.site, JAVA='java', WEB='web', WORKER='worker', BROKER='broker',
                        atomic=install.atomic, COMPOSE=['docker', 'compose'])
        self.api.run.return_value = ''
        self.owner = Mock(source='KXO', revision=upgrade.maintenance.LEGACY, accepted={'source': 'KXO'})
        self.api.check_owners.return_value = [self.owner]
        self.api.bindings.return_value = ({}, {})
        self.api.build.return_value = 'new-image'
        self.old = self.container('old')
        self.old['NetworkSettings'] = {'Networks': {'oracle-database': {'IPAddress': '10.0.0.2'}}}
        self.new = self.container('new')
        self.restored = self.container('restored')
        self.restored['Image'] = self.old['Image']
        self.current = self.old
        self.api.live.side_effect = lambda name: self.current if name == 'java' else self.container('web')
        self.exited = dict(self.old, State=dict(StartedAt='start', Status='exited', Running=False, Pid=0,
                                               OOMKilled=False, Error='', ExitCode=143))
        self.api.docker.side_effect = lambda verb, name: self.exited if name == 'old' else self.container(name)
        self.api.run.side_effect = self.run_command
        self.path = self.site / 'images.env'
        self.path.write_text('WEBSITE_JAVA_IMAGE=old-image\n')
        stack.enter_context(patch.object(upgrade, 'dependencies', return_value=['preserved']))
        self.unique = stack.enter_context(patch.object(upgrade, 'unique', return_value=self.site / 'gone'))
        self.connections = stack.enter_context(patch.object(upgrade, 'no_connections'))
        stack.enter_context(patch.object(upgrade.maintenance_db, 'target', return_value=('old','start','oracle-mysql','start')))

    def container(self, name):
        return dict(Id=name, Image=name + '-image', State=dict(Running=True, StartedAt='start'),
                    Config=dict(Labels={upgrade.LABEL: upgrade.BASE}))

    def run_command(self, *args, **options):
        if args[1] == 'stop':
            self.assertEqual(args[2:4], ('--timeout', '-1'))
            self.assertIn(args[-1], ('old', 'new'))
            if args[-1] == 'new':
                self.api.docker.side_effect = lambda *args: dict(self.exited, Id='new', Image='new-image')
        if args[1] == 'compose':
            self.assertEqual(args[-1], 'java')
            self.current = self.new if 'new-image' in self.path.read_text() else self.restored
        return ''

    def upgrade(self):
        upgrade.upgrade(self.api, 'new', upgrade.BASE)

    def test_only_java_replaced(self):
        self.upgrade()
        self.assertEqual(json.loads((self.site / upgrade.BASELINE).read_bytes())['phase'], 'ACTIVE')
        self.connections.assert_called_once()
        self.assertEqual([call.args[1] for call in self.api.run.call_args_list if call.args[0] == 'docker'], ['stop','compose'])
        with self.assertRaisesRegex(RuntimeError, 'prior'):
            self.upgrade()

    def test_abnormal_exit_or_unknown_never_replays(self):
        self.exited['State']['ExitCode'] = 137
        with self.assertRaisesRegex(RuntimeError, 'exit'):
            self.upgrade()
        self.assertEqual(json.loads((self.site / upgrade.PENDING).read_bytes())['phase'], 'STOPPING')
        self.assertEqual(self.current, self.old)
        with self.assertRaisesRegex(RuntimeError, 'prior'):
            self.upgrade()

    def test_lingering_connection_restores_original(self):
        self.connections.side_effect = RuntimeError('old session')
        with self.assertRaisesRegex(RuntimeError, 'old session'):
            self.upgrade()
        self.assertEqual(self.api.run.call_args.args, ('docker','start','old'))
        self.assertEqual(json.loads((self.site / upgrade.PENDING).read_bytes())['phase'], 'RESTORED')

    def test_known_health_failure_restores_only_java(self):
        self.api.healthy.side_effect = [None, RuntimeError('health'), None]
        with self.assertRaisesRegex(RuntimeError, 'health'):
            self.upgrade()
        self.assertEqual(self.current, self.restored)
        self.assertEqual(self.path.read_text(), 'WEBSITE_JAVA_IMAGE=old-image\n')

    def test_unknown_switch_no_second_compose(self):
        self.api.run.side_effect = ['', '', subprocess.TimeoutExpired('compose', 100)]
        with self.assertRaises(subprocess.TimeoutExpired):
            self.upgrade()
        self.assertEqual(json.loads((self.site / upgrade.PENDING).read_bytes())['phase'], 'SWITCHING')
        self.assertEqual(self.api.run.call_count, 3)

    def frozen_setup(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        stack.enter_context(patch.dict(os.environ, BOOKS_PRESERVE_TASK='11111111-1111-4111-8111-111111111111'))
        stack.enter_context(patch.object(upgrade.frozen, 'BASE', upgrade.BASE))
        stack.enter_context(patch.object(upgrade.frozen, 'WEB_BASE', upgrade.BASE))
        self.owner.revision = upgrade.BASE
        self.books = self.site / 'books.env'
        self.books.write_text('BOOKS_READ_ONLY=true\nBOOKS_MANGA_CRON=-\nBOOKS_KXO_MANUAL_INGEST=true\n')
        for item in (self.new, self.restored):
            item['Config']['Env'] = ['BOOKS_READ_ONLY=true', 'BOOKS_MANGA_CRON=-']
        stack.enter_context(patch.object(upgrade.maintenance, 'versions', return_value=['new', upgrade.BASE]))
        stack.enter_context(patch.object(upgrade, 'dependencies', side_effect=lambda *args: [
            upgrade.hashlib.sha256(self.books.read_bytes()).hexdigest(), 'compose']))
        self.admit = stack.enter_context(patch.object(upgrade.maintenance, 'admission', return_value=nullcontext('proof')))
        stack.enter_context(patch.object(upgrade.maintenance, 'idle_worker'))
        stack.enter_context(patch.object(upgrade.frozen, 'check_config'))
        self.snapshot = stack.enter_context(patch.object(upgrade.frozen, 'snapshot', return_value='proof'))
        return stack

    def test_frozen_switch_and_late_submission(self):
        guards = self.frozen_setup()
        self.admit.side_effect = RuntimeError('late submit')
        with self.assertRaisesRegex(RuntimeError, 'late submit'):
            upgrade.upgrade(self.api, 'new', upgrade.BASE, guards=guards)
        self.assertFalse(any(call.args[0] == 'docker' for call in self.api.run.call_args_list))
        self.assertIn('MANUAL_INGEST', self.books.read_text())
        self.admit.side_effect = None
        upgrade.upgrade(self.api, 'new', upgrade.BASE, guards=guards)
        self.assertNotIn('MANUAL_INGEST', self.books.read_text())
        record = json.loads((self.site / upgrade.frozen.RECORD).read_bytes())
        self.assertEqual((record['phase'], record['proof']), ('ACTIVE', 'proof'))
        self.assertTrue(record['old_exited'])
        self.assertIn('MANUAL_INGEST', (self.site / record['backup'] / 'books.env').read_text())

    def test_frozen_health_failure_restores_only_readonly(self):
        guards = self.frozen_setup()
        self.api.healthy.side_effect = [None, RuntimeError('health'), None]
        with self.assertRaisesRegex(RuntimeError, 'health'):
            upgrade.upgrade(self.api, 'new', upgrade.BASE, guards=guards)
        self.assertIs(self.current, self.restored)
        self.assertNotIn('MANUAL_INGEST', self.books.read_text())
        self.assertEqual(json.loads((self.site / upgrade.PENDING).read_bytes())['phase'], 'RESTORED')

    def test_changed_proof_stays_readonly_reconcile(self):
        guards = self.frozen_setup()
        self.snapshot.return_value = 'drift'
        with self.assertRaisesRegex(RuntimeError, 'evidence drift'):
            upgrade.upgrade(self.api, 'new', upgrade.BASE, guards=guards)
        self.assertNotIn('MANUAL_INGEST', self.books.read_text())
        self.assertFalse((self.site / upgrade.frozen.RECORD).exists())
        self.assertEqual(json.loads((self.site / upgrade.PENDING).read_bytes())['phase'], 'VERIFYING')
