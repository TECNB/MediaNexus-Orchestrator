import json
import subprocess
import tempfile
import unittest
from contextlib import ExitStack, nullcontext
from pathlib import Path
from unittest.mock import Mock, patch

from . import install, maintenance
from .browser_runtime import resident


class PreflightTests(unittest.TestCase):
    def test_all_tasks_grants_and_intents_fail_closed(self):
        with tempfile.TemporaryDirectory() as folder:
            stage = Path(folder)
            api = Mock(KXO_STAGE=stage)
            api.verify_consumers.return_value = False
            api.live.return_value = dict(State=dict(Running=True), Config=dict(Env=['BOOKS_MANGA_CRON=-']))
            api.docker.return_value = dict(Config=dict(Env=['BOOKS_KOMGA_ALLOW_SCAN=false', 'BOOKS_GRIMMORY_ALLOW_SCAN=false']))
            with patch.object(maintenance, 'check_database', side_effect=RuntimeError('unresolved tasks')) as check:
                with self.assertRaisesRegex(RuntimeError, 'unresolved tasks'):
                    maintenance.check_work(api, [])
                check.assert_called_once_with(api, api.live.return_value)
            intent = stage / '.intent-unknown'
            intent.touch()
            with self.assertRaisesRegex(RuntimeError, 'intents'):
                maintenance.check_work(api, [])
            self.assertTrue(intent.exists())

    def test_plan_never_transitions_or_sends_drain(self):
        with tempfile.TemporaryDirectory() as folder:
            api = Mock(SITE=Path(folder), ROOT=Path(folder))
            api.run.return_value = 'a' * 40
            api.bindings.return_value = ({}, {})
            api.inventory.return_value = ['KXO']
            api.read_ready.return_value = {'revision': maintenance.LEGACY}
            owner = api.retained_owner.return_value
            owner.accepted = api.read_ready.return_value
            with patch.object(maintenance.Operation, 'load_state'), patch.object(maintenance, 'idle_owner'), \
                    patch.object(maintenance, 'protocol', return_value=True), \
                    patch.object(maintenance, 'check_work', return_value='worker'):
                self.assertRegex(maintenance.plan(api, 'MAINT_DETACH'), r'^KXO:[a-f0-9]{64}$')
                api.existing_shelf.return_value = None
                with self.assertRaisesRegex(RuntimeError, 'shelf'):
                    maintenance.plan(api, 'MAINT_DETACH')
            api.atomic.assert_not_called()
            owner.controller.assert_not_called()
            self.assertEqual(list(api.SITE.iterdir()), [])


class MaintenanceTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        self.site = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        self.api = Mock(SITE=self.site, atomic=install.atomic)
        self.owner = Mock(created=['gateway', 'runtime'], image='image', started=['one', 'two'], old_id='desktop', restart='no',
                          directory=self.site, control=self.site, accepted={'revision': 'registered'})
        self.owner.profile_identity.return_value = self.owner.identity
        self.api.retained_owner.return_value = self.owner
        self.api.read_ready.return_value = self.owner.accepted
        self.ready = self.site / 'ready'
        self.ready.write_text('original')
        self.api.ready_file.return_value = self.ready
        self.api.run.return_value = ''
        self.api.grant_present.return_value = False
        self.api.verify_ipc.return_value = ['backup']
        self.state = dict(StartedAt='two', Status='exited', Pid=0, Running=False, OOMKilled=False, Error='', ExitCode=0)
        self.api.docker.side_effect = lambda verb, identity: dict(Id=identity, Image='image', RestartCount=0,
            State=self.state if identity == 'runtime' else dict(StartedAt='one', Running=True))
        self.operation = object.__new__(maintenance.Operation)
        self.operation.api, self.operation.owner = self.api, self.owner
        self.operation.path = self.site / maintenance.JOURNAL
        self.operation.worker = 'worker'
        self.operation.record = {'ready': self.owner.accepted, 'phase': 'DETACHED'}
        self.operation.legacy = False
        self.channel = Mock()
        self.owner.controller.return_value = nullcontext(self.channel)
        self.exchange = stack.enter_context(patch.object(maintenance.manual_control, 'command', return_value=b'QUIET'))
        self.work = stack.enter_context(patch.object(maintenance, 'check_work', return_value='worker'))
        stack.enter_context(patch.object(maintenance, 'idle_owner'))

    def test_legacy_serial_barrier_only(self):
        self.operation.legacy = True
        self.owner.revision = maintenance.LEGACY
        self.operation.retire()
        self.exchange.assert_not_called()
        self.assertEqual(self.api.run.call_args_list[0].args[-1], 'health')
        self.assertEqual(self.api.run.call_args_list[1].args, ('docker', 'stop', '--timeout', '-1', 'runtime'))
        self.assertEqual(self.operation.record['proof'], 'SERIAL_HEALTH')
        self.owner.retire.assert_called_once_with(exited='runtime')
        self.assertEqual(next(self.site.glob('.retired-ready-*')).read_text(), 'original')
        maintenance.unlocked(self.site)

    def test_lost_drain_never_stops(self):
        self.exchange.side_effect = ConnectionError()
        with self.assertRaises(ConnectionError):
            self.operation.retire()
        self.assertEqual(json.loads(self.operation.path.read_text())['phase'], 'DRAINING')
        self.api.run.assert_not_called()
        self.assertTrue(self.ready.exists())
        with self.assertRaises(RuntimeError):
            maintenance.unlocked(self.site)

    def test_unknown_stop_requires_clean_exit_without_replay(self):
        self.api.run.side_effect = subprocess.TimeoutExpired('stop', 55)
        with self.assertRaises(subprocess.TimeoutExpired):
            self.operation.retire()
        self.channel.sendall.assert_called_once_with(b'DRAIN\n')
        self.operation.record = json.loads(self.operation.path.read_text())
        self.assertEqual(self.operation.record['phase'], 'STOPPING')
        self.state['ExitCode'] = 137
        with self.assertRaisesRegex(RuntimeError, 'normal owner exit'):
            self.operation.retire()
        self.owner.retire.assert_not_called()
        self.assertTrue(self.ready.exists())
        self.state['ExitCode'] = 0
        self.operation.retire()
        self.api.run.assert_called_once()
        self.exchange.assert_called_once()
        self.owner.retire.assert_called_once_with(exited='runtime')

    def test_recheck_fails_before_stop(self):
        self.work.return_value = 'different'
        with self.assertRaisesRegex(RuntimeError, 'drift'):
            self.operation.retire()
        self.api.run.assert_not_called()
        self.assertTrue(self.ready.exists())

    def test_busy_requires_same_ready_generation(self):
        self.exchange.return_value = b'BUSY'
        with self.assertRaisesRegex(RuntimeError, 'still detached'):
            self.operation.retire()
        self.api.retained_owner.assert_called_once_with('KXO', phase=b'READY')
        self.assertEqual(json.loads(self.operation.path.read_text())['phase'], 'DETACHED')
        self.api.retained_owner.return_value = Mock(accepted={'revision': 'other'})
        with self.assertRaisesRegex(RuntimeError, 'busy generation'):
            self.operation.retire()
        self.assertEqual(json.loads(self.operation.path.read_text())['phase'], 'DRAINING')
        self.api.run.assert_not_called()

    def test_unknown_drain_is_not_busy(self):
        self.exchange.return_value = b'UNCONFIRMED'
        with self.assertRaisesRegex(RuntimeError, 'unknown drain'):
            self.operation.retire()
        self.assertEqual(json.loads(self.operation.path.read_text())['phase'], 'DRAINING')
        self.api.run.assert_not_called()

    def test_recovery_only_matches_persisted_site_and_requires_admin(self):
        token = 'BOOKS_WORKER_TOKEN=' + 'a' * 64
        for name in ('books.env', 'compose.yaml', 'images.env'):
            (self.site / name).write_text(token)
        def service(identity):
            return dict(Id=identity, Image=identity, Config=dict(Env=[token]), State=dict(Running=True, StartedAt='now'))
        self.api.JAVA, self.api.WEB = 'java', 'web'
        self.api.live.side_effect = service
        self.api.docker.side_effect = None
        self.api.docker.return_value = service('worker')
        self.operation.worker = 'previous'
        self.operation.record.update(phase='RECOVERING', versions=['a' * 40, 'b' * 40])
        self.operation.stage_target('java', 'web', 'worker')
        self.assertNotIn(token, self.operation.path.read_text())
        self.api.docker.return_value['State']['StartedAt'] = 'other'
        with self.assertRaisesRegex(RuntimeError, 'target drift'):
            self.operation.finish_recovery()
        self.api.docker.return_value = service('worker')
        (self.site / 'compose.yaml').write_text('drift')
        with self.assertRaisesRegex(RuntimeError, 'target drift'):
            self.operation.finish_recovery()
        (self.site / 'compose.yaml').write_text(token)
        self.api.confirm_admin.assert_not_called()
        self.api.confirm_admin.side_effect = TimeoutError()
        with self.assertRaises(TimeoutError):
            self.operation.finish_recovery()
        self.assertEqual(json.loads(self.operation.path.read_text())['phase'], 'AWAIT_ADMIN')
        self.api.confirm_admin.side_effect = None
        with patch.object(maintenance, 'versions', return_value=self.operation.record['versions']):
            with patch.object(Path, 'rename', side_effect=OSError()):
                with self.assertRaises(OSError):
                    self.operation.finish_recovery()
            self.assertEqual(json.loads(self.operation.path.read_text())['phase'], 'READONLY_RESTORED')
            self.operation.finish_recovery()
        self.assertFalse(self.operation.path.exists())
        self.assertEqual(self.api.confirm_admin.call_count, 2)
        self.api.switch.assert_not_called()

    def test_restoration_failure_preserves_receipt(self):
        self.owner.retire.side_effect = ValueError('busy volume')
        with self.assertRaises(ValueError):
            self.operation.retire()
        self.assertEqual(json.loads(self.operation.path.read_text())['phase'], 'RESTORING')
        self.assertEqual(self.ready.read_text(), 'original')

    def test_only_absent_old_ipc_of_exited_backup(self):
        owner = resident.Resident(self.site, 'r')
        entry = dict(Source=str(owner.directory), Type='bind', RW=False, Destination='/run/books-kxo')
        previous = dict(Id='old', Name='/oracle-books-worker-before-books-abc',
                        Config=dict(Labels={'media.books': 'readonly'}), State=dict(Status='exited', Pid=0, Running=False))
        with patch.object(resident, 'inspect', return_value=previous):
            self.assertFalse(owner.archived_bind('old', entry))
            owner.select_ipc({'ipc_name': 'kxo-' + 'a' * 24})
            self.assertFalse(owner.archived_bind('old', entry))
            owner.retired_access = Mock(return_value=True)
            self.assertTrue(owner.archived_bind('old', entry))
            previous['State']['Pid'] = 42
            self.assertFalse(owner.archived_bind('old', entry))
            previous['State']['Pid'] = 0
            Path(entry['Source']).mkdir(parents=True)
            self.assertFalse(owner.archived_bind('old', entry))
