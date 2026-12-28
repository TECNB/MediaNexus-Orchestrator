import json
import os
import tempfile
import unittest
from contextlib import ExitStack, nullcontext, redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import Mock, patch

from . import install
from .browser_runtime.handoff import Handoff
from .install import confirm_admin, start_worker


class BrowserInstallTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        root = Path(stack.enter_context(tempfile.TemporaryDirectory())).resolve()
        self.log = stack.enter_context(redirect_stdout(StringIO()))
        self.site = root / 'site'
        self.site.mkdir()
        for target in ('manga', 'novels'):
            (root / target).mkdir()
        self.before = {'images.env': 'WEBSITE_JAVA_IMAGE=old-java\nWEBSITE_WEB_IMAGE=old-web\n',
                       'books.env': 'BOOKS_READ_ONLY=true\nBOOKS_BROWSER_SOURCES=\n', 'compose.yaml': 'original'}
        for name, content in self.before.items():
            (self.site / name).write_text(content)
        self.revision = 'a' * 40
        self.frontend = 'b' * 40
        self.containers = {install.WORKER, install.BROKER}
        self.calls = []
        self.owners = []
        self.images = {install.JAVA: 'old-java', install.WEB: 'old-web'}
        self.admin = Mock()
        self.build = Mock(return_value=('browser', 'policy'))
        self.failure = None
        self.selected = 'ZLIBRARY'
        stack.enter_context(patch.dict(os.environ, BOOKS_HANDOFF=self.selected))
        stack.enter_context(patch.multiple(install, SITE=self.site, LIBRARY=root, run=self.run_command,
            docker=self.inspect, live=lambda service: dict(Image=self.images[service], State=dict(Running=True),
                Config=dict(Env=['BOOKS_READ_ONLY=true', 'BOOKS_BROWSER_SOURCES='], Labels={
                'org.opencontainers.image.revision': self.frontend})), prepare_compose=lambda original: original,
            bindings=lambda: ({}, {}), existing_shelf=lambda *args: self.site, healthy=Mock(),
            build=lambda name, *args: name, start_worker=self.start_worker, confirm_admin=self.admin,
            switch=lambda service, image: self.images.update({service: image})))
        stack.enter_context(patch.object(install.handoff, 'build', self.build))
        stack.enter_context(patch.object(install.handoff, 'Handoff', self.new_owner))
        temporary = tempfile.TemporaryDirectory
        stack.enter_context(patch.object(tempfile, 'TemporaryDirectory', lambda **kwargs: temporary(dir=root)))

    def run_command(self, *args):
        self.calls.append(args)
        if args[0] == 'git':
            if 'status' in args:
                return ''
            return self.frontend if args[2].endswith('/MediaNexus') else self.revision
        if args[1] == 'ps':
            return '\n'.join(self.containers)
        if args[1] == 'network':
            return install.NETWORK
        if args[1] == 'rename':
            self.containers.remove(args[2])
            self.containers.add(args[3])
        if args[1] == 'rm':
            self.containers.remove(args[-1])
        return ''

    def inspect(self, *args):
        if args[0] == 'network':
            return dict(Internal=True, Labels={'media.books': 'readonly'}, Containers={})
        label = 'shelf' if args[-1] == install.BROKER else 'readonly'
        return dict(Config=dict(Labels={'media.books': label}, Env=['BOOKS_READ_ONLY=true']),
                    State=dict(Running=True), Image='medianexus-books')

    def new_owner(self, source, *args):
        owner = Mock(source=source, stage='STATUS')
        owner.launch.side_effect = self.failure
        self.owners.append(owner)
        return owner

    def start_worker(self, image, token, folder, settings, owners):
        self.assertEqual([owner.source for owner in owners], [self.selected])
        self.containers.add(install.WORKER)

    def release(self):
        install.install(self.revision, self.frontend, self.selected)

    def assert_restored(self):
        self.assertEqual(self.containers, {install.WORKER, install.BROKER})
        self.assertEqual(self.images[install.JAVA], 'old-java')
        self.assertNotIn('kxo', str(self.calls).lower())
        for name, content in self.before.items():
            self.assertEqual((self.site / name).read_text(), content)

    def test_choices_and_mismatch(self):
        self.assertEqual(install.browser_sources('false'), ())
        self.assertEqual(install.browser_sources('true'), ('KXO', 'ZLIBRARY'))
        self.assertEqual(install.browser_sources('ZLIBRARY'), ('ZLIBRARY',))
        for mode in ('', 'kxo', 'KXO,ZLIBRARY', 'ALL', ' KXO', None):
            with self.assertRaises(RuntimeError):
                install.browser_sources(mode)
        with self.assertRaisesRegex(RuntimeError, 'selection mismatch'):
            install.install(self.revision, self.frontend, 'true')
        self.assertFalse(self.calls)

    def test_existing_unselected_owner_blocks_before_build(self):
        self.containers.add('oracle-books-owner-kxo')
        with self.assertRaisesRegex(RuntimeError, 'existing browser owners'):
            self.release()
        self.build.assert_not_called()
        self.assertFalse(self.owners)
        self.assertEqual([args[1] for args in self.calls if args[0] == 'docker'], ['ps'])

    def test_single_success(self):
        self.release()
        owner, = self.owners
        owner.launch.assert_called_once_with()
        owner.restore.assert_not_called()
        self.assertEqual(self.admin.call_args.args[1:], ([owner], self.revision))
        settings = (self.site / 'books.env').read_text().splitlines()
        self.assertIn('BOOKS_BROWSER_SOURCES=ZLIBRARY', settings)
        self.assertIn('BOOKS_READ_ONLY=true', settings)
        self.assertNotIn('kxo', str(self.calls).lower())

    def test_build_failure_stops_before_desktop(self):
        self.build.side_effect = ValueError()
        with self.assertRaisesRegex(RuntimeError, 'build failed'):
            self.release()
        self.assertFalse(self.owners)
        self.admin.assert_not_called()
        self.assert_restored()

    def test_worker_mounts_and_admin_receipt_are_single_source(self):
        owner = Handoff('KXO', None, None, self.site)
        settings = ['MEDIANEXUS_SMARTSTRM_' + name + '=fixture' for name in ('USERNAME', 'PASSWORD')]
        with patch.object(install, 'live', return_value={'Config': {'Env': settings}}), \
                patch.object(install, 'run') as run, patch.object(install.subprocess, 'run', return_value=Mock(returncode=0)):
            start_worker('image', 'fixture', self.site, {}, [owner])
        create = run.call_args_list[0]
        self.assertIn('type=bind,src=' + str(owner.directory) + ',dst=/run/books-kxo,readonly', create.args)
        self.assertEqual(create.kwargs['env']['BOOKS_KXO_SOCKET_DIR'], '/run/books-kxo')
        self.assertNotIn('zlibrary', str(create.args).lower())
        receipt = self.site / 'admin.release'

        def wrong_source(*args):
            self.assertEqual(receipt.read_text(), self.revision + ' KXO\n')
            receipt.write_text(self.revision + ' KXO,ZLIBRARY\nVERIFIED\n')

        with patch.object(install.handoff, 'wait_for', side_effect=wrong_source), \
                self.assertRaisesRegex(RuntimeError, 'admin acceptance failed'):
            confirm_admin(self.site, [owner], self.revision)
        self.assertFalse(receipt.exists())

    def test_failed_login_only_restores_selected_once(self):
        self.failure = install.handoff.checks.Failure('LOGIN_REQUIRED')
        with self.assertRaisesRegex(RuntimeError, 'handoff failed'):
            self.release()
        owner, = self.owners
        self.assertEqual(owner.source, 'ZLIBRARY')
        owner.launch.assert_called_once_with()
        owner.restore.assert_called_once_with()
        self.assertIn('BROWSER_DISABLED ZLIBRARY STATUS LOGIN_REQUIRED', self.log.getvalue())
        self.admin.assert_not_called()
        self.assert_restored()

    def test_admin_failure_restores_only_selected_and_previous_site(self):
        self.admin.side_effect = RuntimeError('rejected')
        with self.assertRaisesRegex(RuntimeError, 'rejected'):
            self.release()
        owner, = self.owners
        self.assertEqual(owner.source, 'ZLIBRARY')
        owner.restore.assert_called_once_with()
        self.assert_restored()

    def test_smoke_cannot_hand_off_or_release(self):
        with patch.dict(os.environ, BOOKS_HANDOFF='KXO_SMOKE'), patch.object(install.resident, 'Resident') as owner, \
                patch.object(install.handoff, 'docker', return_value='BROWSER_SANDBOX_OK KXO 159.0.8154.6\nKXO_OFFLINE_RFB_CLOSED RAW') as docker:
            install.install(self.revision, self.frontend, 'KXO_SMOKE')
            owner.assert_not_called()
            self.assertEqual(self.build.call_args.kwargs, {'desktop': True})
            docker.assert_called_once()
            args = docker.call_args.args
            self.assertEqual(args[args.index('--network') + 1], 'none')
            self.assertEqual(args[args.index('--log-driver') + 1], 'none')
            self.assertNotIn('--log-opt', args)
            self.assertIn('--pull=never', args)
            self.assertFalse(set(args) & {'--mount', '-v', '-p', '--publish', '--privileged'})
            self.assertEqual(args[-2:], ('browser', 'smoke'))
            self.assertTrue(all(call[0] == 'git' for call in self.calls))
            self.assert_restored()
            docker.return_value = 'BROWSER_SANDBOX_OK KXO 159.0.8154.6'
            with self.assertRaisesRegex(ValueError, 'receipt'):
                install.handoff.offline_smoke('KXO', 'browser', 'policy')

    def test_browser_docker_logging_and_isolation(self):
        for source in ('KXO', 'ZLIBRARY'):
            transfer = Handoff(source, 'browser', 'policy', self.site)
            transfer.profile = self.site / 'profile'
            transfer.marker = transfer.profile / '.kxo-worker-owner'
            transfer.identity = '10:15'
            transfer.old_id = 'original'
            transfer.restart = 'no'
            receipt = 'BROWSER_SANDBOX_OK ' + source + ' 159.0.8154.6'
            if source == 'KXO':
                receipt += '\nKXO_OFFLINE_RFB_CLOSED ZRLE'
            with patch.multiple(transfer, check=Mock(), check_launcher=Mock(), no_other_mounts=Mock(),
                                profile_identity=Mock(return_value=transfer.identity), released=Mock(),
                                await_confirmation=Mock(), accept_owner=Mock()), \
                    patch.object(os, 'chown'), patch.object(install.handoff, 'wait_for'), \
                    patch.object(install.handoff, 'inspect', return_value={'HostConfig': {'RestartPolicy': {'Name': 'no'}}}), \
                    patch.object(install.handoff, 'docker', return_value=receipt) as docker:
                transfer.launch()
            smoke, gateway, owner = [call.args for call in docker.call_args_list if call.args[0] in ('run', 'create')]
            self.assertEqual(smoke[-1], 'smoke')
            self.assertEqual(smoke[smoke.index('--log-driver') + 1], 'none')
            self.assertNotIn('--log-opt', smoke)
            self.assertEqual(gateway[-1], 'integrations.books.browser_runtime.egress')
            self.assertEqual(owner[-1], 'serve')
            for args in (gateway, owner):
                self.assertNotIn('--log-driver', args)
                self.assertEqual([args[index + 1] for index, item in enumerate(args) if item == '--log-opt'],
                                 ['max-size=2m', 'max-file=2'])
            for args in (smoke, gateway, owner):
                self.assertIn('--init', args)
                self.assertIn('--read-only', args)
                for flag, value in (('--user', '1001:1001'), ('--cap-drop', 'ALL'), ('--security-opt', 'no-new-privileges'),
                                    ('--cpus', '1'), ('--pids-limit', '160'), ('--memory', '192m' if args is gateway else '1100m')):
                    self.assertEqual(args[args.index(flag) + 1], value)
            for args in (smoke, owner):
                self.assertIn('seccomp=policy', args)
                self.assertEqual(args[args.index('--shm-size') + 1], '192m')
                self.assertEqual(args[args.index('--tmpfs') + 1], '/tmp:rw,nosuid,nodev,noexec,size=384m,mode=1777')

    def test_prepare_is_not_a_site_release(self):
        for legacy in ('KXO', 'true'):
            with patch.dict(os.environ, BOOKS_HANDOFF=legacy), self.assertRaisesRegex(RuntimeError, 'resident'):
                install.install(self.revision, self.frontend, legacy)
        with patch.dict(os.environ, BOOKS_HANDOFF='KXO_PREPARE'), \
                patch.object(install.resident, 'Resident') as constructor:
            install.install(self.revision, self.frontend, 'KXO_PREPARE')
            constructor.return_value.prepare.assert_called_once_with()
            constructor.return_value.restore.assert_not_called()
            constructor.return_value.approval.assert_not_called()
        self.admin.assert_not_called()
        self.assert_restored()

    def test_finish_failure_restores_site_not_browser(self):
        self.selected = 'KXO'
        resident = Mock(source='KXO')
        resident.name = 'oracle-books-owner-kxo'
        resident.approval.return_value = nullcontext()
        self.containers.update((resident.name, resident.name + '-egress'))
        previous = self.containers.copy()
        self.admin.side_effect = RuntimeError('rejected')
        with patch.dict(os.environ, BOOKS_HANDOFF='KXO_FINISH'), \
                patch.object(install.resident, 'Resident', return_value=resident), self.assertRaisesRegex(RuntimeError, 'rejected'):
            install.install(self.revision, self.frontend, 'KXO_FINISH')
        resident.resume.assert_called_once_with()
        resident.approval.assert_called_once_with()
        resident.restore.assert_not_called()
        resident.retire.assert_not_called()
        resident.launch.assert_not_called()
        self.build.assert_not_called()
        self.assertEqual(self.containers, previous)
        self.assertEqual(self.images[install.JAVA], 'old-java')
        self.assertNotIn('zlibrary', str(self.calls).lower())
        for name, content in self.before.items():
            self.assertEqual((self.site / name).read_text(), content)

    def test_sibling_volume_not_opened(self):
        transfer = Handoff('KXO', None, None, self.site)
        transfer.old_id = 'original'
        mount = dict(Source='/srv/media/books/oracle-zlibrary-browser', Destination='/profile')
        rows = 'sibling 123 ' + json.dumps([mount])
        with patch.object(install.handoff, 'docker', side_effect=['sibling', rows, 'sibling', rows]), \
                patch.object(Path, 'resolve', side_effect=AssertionError('unexpected profile access')), \
                patch.object(Path, 'read_text', side_effect=['1 0 8:1 /books/oracle-zlibrary-browser /profile',
                                                           '1 0 8:1 /books/oracle-books-browser /profile']):
            transfer.no_other_mounts()
            with self.assertRaisesRegex(ValueError, 'sibling mount'):
                transfer.no_other_mounts()
