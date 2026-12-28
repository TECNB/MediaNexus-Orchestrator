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


class RetentionChecks(unittest.TestCase):
    def test_old_probe_cannot_prepare_or_finish_with_new_adapter(self):
        pending = Mock()
        with patch.object(install, 'handoff', Mock(spec=['verify_catalog'])), patch.object(install, 'docker') as docker:
            for mode in ('KXO_PREPARE', 'KXO_FINISH'):
                with self.assertRaisesRegex(RuntimeError, 'login-only'):
                    install.check_pending(pending, mode, 'main')
            for mode in ('KXO_MANUAL', 'KXO_ROLLBACK'):
                install.check_pending(pending, mode, 'main')
            docker.assert_not_called()
            pending.approval.assert_not_called()
            install.handoff.verify_catalog.assert_not_called()

    def test_new_contract_does_not_probe_old_image_or_require_search(self):
        pending = Mock(image='image', revision='main')
        labels = {'org.opencontainers.image.revision': 'old'}
        with patch.object(install, 'handoff', Mock(spec=['verify_handoff'])), \
                patch.object(install, 'docker', return_value=dict(Id='image', Config=dict(Labels=labels))):
            with self.assertRaisesRegex(RuntimeError, 'generation mismatch'):
                install.check_pending(pending, 'KXO_FINISH', 'main')
            labels['org.opencontainers.image.revision'] = 'main'
            install.check_pending(pending, 'KXO_FINISH', 'main')
            self.assertEqual(install.probe_contract('KXO'), 'login-only-v1')
            install.handoff.verify_handoff.assert_not_called()
            pending.approval.assert_not_called()

    def test_consumer_set_must_match_both_readonly_mounts(self):
        owners = [Mock(source=source, directory=Path('/fixture') / source) for source in install.SOURCES]
        java = dict(Config=dict(Env=['BOOKS_BROWSER_SOURCES=KXO,ZLIBRARY', 'BOOKS_READ_ONLY=true']))
        mounts = [dict(Destination='/run/books-' + owner.source.lower(), Type='bind', RW=False,
                       Source=str(owner.directory)) for owner in owners]
        env = ['BOOKS_READ_ONLY=true'] + ['BOOKS_' + owner.source + '_SOCKET_DIR=' + mount['Destination']
                                         for owner, mount in zip(owners, mounts)]
        worker = dict(State=dict(Running=True), Mounts=mounts, Config=dict(Env=env, Labels={'media.books': 'readonly'}))
        with patch.object(install, 'live', return_value=java), patch.object(install, 'docker', return_value=worker):
            install.verify_consumers(owners[::-1])
            mounts[0]['RW'] = True
            with self.assertRaisesRegex(RuntimeError, 'mounts'):
                install.verify_consumers(owners)
            mounts[0]['RW'] = False
            env.pop()
            with self.assertRaisesRegex(RuntimeError, 'worker browser selection'):
                install.verify_consumers(owners)
            with self.assertRaisesRegex(RuntimeError, 'website browser selection'):
                install.verify_consumers(owners[:1])

    def test_ipc_rejects_parent_mount_and_unrelated_consumer(self):
        owner = Mock(source='KXO', directory=Path('/fixture/resident/kxo'), created=['gateway', 'owner'])
        mount = dict(Type='bind', Source=str(owner.directory), Destination='/run/books-kxo', RW=False)
        worker = dict(Config=dict(Labels={'media.books': 'readonly'}))
        with patch.object(install, 'docker', return_value=worker), patch.object(install, 'run') as run:
            for path, name, accepted in [(owner.directory, install.WORKER, True), (owner.directory, 'other', False),
                                         (owner.directory.parent, install.WORKER, False)]:
                mount['Source'] = str(path)
                run.side_effect = ['owner consumer', 'owner /owner true []\nconsumer /' + name + ' true ' + json.dumps([mount])]
                with nullcontext() if accepted else self.assertRaisesRegex(RuntimeError, 'socket consumer'):
                    install.verify_ipc(owner)

    def test_retention_rejects_changed_contract_and_generation(self):
        record = dict(source='ZLIBRARY', revision='a' * 40, folder='books-runtime-fixture', old='old',
                      profile='profile', marker=None, containers=['gateway', 'owner'], image='image', network='network')
        with patch.object(install, 'read_ready', return_value=record), patch.object(install, 'run') as run, \
                patch.object(install, 'owner_identity', return_value=record) as identity:
            run.side_effect = ['', 'changed']
            with self.assertRaisesRegex(RuntimeError, 'contract'):
                install.retained_owner('ZLIBRARY')
            identity.assert_not_called()
            run.side_effect = ['', '', '', '']
            self.assertEqual(install.retained_owner('ZLIBRARY').accepted, record)
            identity.return_value = dict(record, image='different')
            with self.assertRaisesRegex(RuntimeError, 'generation changed'):
                install.retained_owner('ZLIBRARY')


class ManualRelease(unittest.TestCase):
    def test_grant_is_explicit_revocable_and_source_local(self):
        kxo, novels = [Mock(source=source) for source in install.SOURCES]
        with patch.object(install, 'grant_present', return_value=False) as grant, \
                patch.object(install, 'check_stage') as stage, patch.object(install, 'write_capability') as capability:
            with self.assertRaisesRegex(RuntimeError, 'active KXO'):
                install.ingest_plan('INGEST_ENABLE', [novels], False)
            self.assertEqual(install.ingest_plan('false', [kxo, novels], False), (kxo, False))
            capability.assert_not_called()
            self.assertEqual(install.ingest_plan('INGEST_ENABLE', [novels, kxo], False), (kxo, True))
            capability.assert_called_once_with(kxo)
            stage.assert_called_once_with(initialize=True, preview=True)
            grant.return_value = True
            self.assertEqual(install.ingest_plan('ZLIBRARY', [kxo], True), (kxo, True))
            self.assertEqual(install.ingest_plan('INGEST_DISABLE', [kxo, novels], True), (kxo, False))
            grant.return_value = False
            self.assertEqual(install.ingest_plan('false', [kxo], True), (kxo, False))
            capability.side_effect = RuntimeError('old image')
            with self.assertRaisesRegex(RuntimeError, 'old image'):
                install.ingest_plan('INGEST_ENABLE', [kxo], False)

    def test_stage_first_enable_only_and_intent_survives(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(install, 'stage_mounts'), ExitStack() as stack:
            site = Path(temp).resolve()
            stage = site / 'kxo-stage'
            legacy = site / 'legacy'
            stack.enter_context(patch.multiple(install, SITE=site, KXO_STAGE=stage, LEGACY_KXO_STAGE=legacy))
            stack.enter_context(patch.object(install, 'check_stage_parent'))
            original = Path.lstat
            def metadata(path):
                info = list(original(path))
                info[4:6] = [1001, 1001] if path == stage else [0, 0]
                return os.stat_result(info)
            stack.enter_context(patch.object(Path, 'lstat', metadata))
            stack.enter_context(patch.object(os, 'fstat', return_value=Mock(st_uid=0)))
            change = stack.enter_context(patch.object(os, 'fchown'))
            install.check_stage(initialize=True, preview=True)
            self.assertEqual(list(site.iterdir()), [])
            legacy.symlink_to(site / 'missing')
            with self.assertRaisesRegex(RuntimeError, 'legacy'):
                install.check_stage(initialize=True, preview=True)
            legacy.unlink()
            receipt = site / '.books-kxo-stage'
            receipt.write_bytes(b'1:2\n')
            with self.assertRaisesRegex(RuntimeError, 'missing persistent'):
                install.check_stage(initialize=True, preview=True)
            receipt.unlink()
            stage.mkdir(mode=0o700)
            with self.assertRaisesRegex(RuntimeError, 'unregistered'):
                install.check_stage(initialize=True, preview=True)
            stage.rmdir()
            install.check_stage(initialize=True)
            self.assertEqual(change.call_args.args[1:], (1001, 1001))
            intent = stage / 'unknown.sent'
            intent.touch()
            install.check_stage(initialize=True)
            stage.chmod(0o755)
            with self.assertRaisesRegex(RuntimeError, 'private persistent'):
                install.check_stage(initialize=True)
            stage.chmod(0o700)
            saved = site / 'saved'
            stage.rename(saved)
            with self.assertRaisesRegex(RuntimeError, 'missing persistent'):
                install.check_stage(initialize=True)
            stage.mkdir(mode=0o700)
            with self.assertRaisesRegex(RuntimeError, 'generation changed'):
                install.check_stage(initialize=True)
            (site / '.books-kxo-stage').unlink()
            (stage / 'unknown.sent').touch()
            with self.assertRaisesRegex(RuntimeError, 'intents'):
                install.check_stage(initialize=True)
            self.assertTrue((saved / intent.name).exists())
            change.assert_called_once()

    def test_stage_requires_private_root_parent_and_safe_ancestors(self):
        parent = install.KXO_STAGE.parent
        def metadata(path):
            return Mock(st_uid=0, st_mode=0o40700 if path == parent else 0o40755)
        with patch.object(Path, 'lstat', metadata):
            install.check_stage_parent()
        for target, uid, mode in ((parent.parent, 1001, 0o40755), (parent.parent, 0, 0o40775),
                                  (parent.parent, 0, 0o120777), (parent, 0, 0o40755)):
            with patch.object(Path, 'lstat', lambda path: Mock(st_uid=uid, st_mode=mode)
                              if path == target else metadata(path)), self.assertRaisesRegex(RuntimeError, 'stage parent'):
                install.check_stage_parent()

    def test_stage_parent_mount_rejected(self):
        mount = dict(Source=str(install.KXO_STAGE.parent), Destination='/data', Type='bind', RW=False)
        with patch.object(install, 'run', side_effect=['id', '/other ' + json.dumps([mount])]), \
                self.assertRaisesRegex(RuntimeError, 'shared KXO stage'):
            install.stage_mounts()

    def test_manual_consumer_accepts_only_known_label_and_disabled_schedule(self):
        owner = Mock(source='KXO', directory=Path('/fixture/kxo'))
        env = ['BOOKS_READ_ONLY=true', install.MANUAL + '=true']
        java = dict(Config=dict(Env=env + ['BOOKS_BROWSER_SOURCES=KXO', 'BOOKS_MANGA_CRON=-']))
        worker = dict(State=dict(Running=True), Config=dict(Labels={'media.books': 'kxo-manual'},
                      Env=env + ['BOOKS_KXO_SOCKET_DIR=/run/books-kxo']),
                      Mounts=[dict(Source=str(owner.directory), Type='bind', Destination='/run/books-kxo', RW=False)])
        with patch.object(install, 'docker', return_value=worker), patch.object(install, 'live', return_value=java), \
                patch.object(install, 'check_stage'), patch.object(install, 'verify_manual_mounts'):
            self.assertTrue(install.verify_consumers([owner]))
            java['Config']['Env'].pop()
            with self.assertRaisesRegex(RuntimeError, 'scheduled'):
                install.verify_consumers([owner])
            worker['Config']['Labels']['media.books'] = 'other'
            with self.assertRaisesRegex(RuntimeError, 'unknown worker'):
                install.verify_consumers([owner])

    def test_manual_worker_preserves_readonly_novels_and_queue(self):
        folder = Path('/fixture')
        owners = [Mock(source=source, directory=folder / source) for source in install.SOURCES]
        settings = ['MEDIANEXUS_SMARTSTRM_' + name + '=fixture' for name in ('USERNAME', 'PASSWORD')]
        with patch.object(install, 'live', return_value={'Config': {'Env': settings}}), \
                patch.object(install, 'run') as run, patch.object(install.subprocess, 'run', return_value=Mock(returncode=0)):
            start_worker('image', 'fixture', folder, {install.MANUAL: 'true'}, owners, queue=Path('/old/refresh'))
        args = run.call_args_list[0].args
        self.assertIn('media.books=kxo-manual', args)
        self.assertIn('type=bind,src=/fixture/ZLIBRARY,dst=/run/books-zlibrary,readonly', args)
        self.assertIn('type=bind,src=/srv/media/books/library/novels,dst=/library/novels,readonly', args)
        self.assertEqual({arg.split('dst=')[1] for arg in args if arg.startswith('type=bind') and not arg.endswith('readonly')},
                         {'/library/manga', '/stage', '/refresh'})
        self.assertIn('type=bind,src=/old/refresh,dst=/refresh', args)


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
        stack.enter_context(patch.object(install, 'refresh_queue', return_value=self.site / 'refresh'))
        self.consumers = stack.enter_context(patch.object(install, 'verify_consumers', return_value=False))
        self.register = stack.enter_context(patch.object(install, 'register_owner'))
        self.contract = stack.enter_context(patch.object(install, 'probe_contract', return_value='login-only-v1'))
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

    def run_command(self, *args, **kwargs):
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
        if args[0] == 'image':
            return dict(Id=args[-1], Config=dict(Labels={'org.opencontainers.image.revision': self.revision}))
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

    def start_worker(self, image, token, folder, settings, owners, queue=None):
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

    def keep(self, source):
        owner = Mock(source=source, accepted={'source': source}, directory=self.site / source.lower())
        install.ready_file(source).touch()
        name = 'oracle-books-owner-' + source.lower()
        self.containers.update((name, name + '-egress'))
        return owner

    def test_zlibrary_retains_kxo_and_rolls_back_only_new_owner(self):
        kept = self.keep('KXO')
        self.admin.side_effect = RuntimeError('rejected')
        with patch.object(install, 'retained_owner', return_value=kept), patch.object(install, 'start_worker') as start, \
                self.assertRaisesRegex(RuntimeError, 'rejected'):
            self.release()
        selected, = self.owners
        self.assertEqual(start.call_args.args[-1], [kept, selected])
        self.assertEqual(self.admin.call_args.args[1], [selected])
        selected.restore.assert_called_once_with()
        kept.restore.assert_not_called()
        self.assertEqual(self.consumers.call_args.args[0], [kept])
        self.register.assert_not_called()

    def test_website_keeps_verified_owner_without_handoff(self):
        kept = self.keep('ZLIBRARY')
        with patch.object(install, 'retained_owner', return_value=kept), patch.object(install, 'start_worker') as start, \
                patch.dict(os.environ, BOOKS_HANDOFF='false'):
            install.install(self.revision, self.frontend, 'false')
        self.assertEqual(start.call_args.args[-1], [kept])
        self.assertIn('BOOKS_BROWSER_SOURCES=ZLIBRARY\n', (self.site / 'books.env').read_text())
        self.build.assert_not_called()
        self.admin.assert_not_called()
        kept.restore.assert_not_called()
        self.register.assert_not_called()

    def test_manual_busy_never_revokes_or_stops_for_disable_or_sync(self):
        kept = self.keep('KXO')
        self.consumers.return_value = True
        kept.directory.mkdir()
        marker = kept.directory / 'manual-ingest'
        marker.write_text('retained')
        def inspect(*args):
            result = self.inspect(*args)
            if args[-1] == install.WORKER:
                result['Config']['Labels']['media.books'] = 'kxo-manual'
            return result
        with patch.object(install, 'retained_owner', return_value=kept), patch.object(install, 'docker', inspect), \
                patch.object(install, 'grant_present', return_value=True), \
                patch.object(install.maintenance, 'admission', side_effect=BlockingIOError()) as gate:
            for mode, error in [('false', RuntimeError), ('INGEST_DISABLE', BlockingIOError)]:
                with patch.dict(os.environ, BOOKS_HANDOFF=mode), self.assertRaises(error):
                    install.install(self.revision, self.frontend, mode)
                self.assertEqual(marker.read_text(), 'retained')
                self.assertFalse(any(call[1] in ('stop', 'rm', 'rename') for call in self.calls))
            gate.assert_called_once()

    def test_recovery_finalize_does_not_switch(self):
        operation = Mock(finalize_only=True)
        with patch.object(install.maintenance, 'Operation', return_value=operation), \
                patch.dict(os.environ, BOOKS_HANDOFF='MAINT_RECOVER'):
            install.install(self.revision, self.frontend, 'MAINT_RECOVER')
        operation.finish_recovery.assert_called_once()
        self.assertTrue(all(call[0] == 'git' for call in self.calls))

    def test_maintenance_site_switch_only(self):
        kept = self.keep('KXO')
        for mode, target in [('MAINT_DETACH', []), ('MAINT_RECOVER', [kept])]:
            operation = Mock(owner=kept, target=target, worker='old-worker', unchanged=False, committing=False, finalize_only=False)
            def start(*args, **kwargs):
                self.assertEqual(args[-1], target)
                self.containers.add(install.WORKER)
            with patch.object(install, 'retained_owner', return_value=kept), patch.object(install, 'start_worker', start), \
                    patch.object(install.maintenance, 'Operation', return_value=operation), \
                    patch.object(install, 'run', lambda *args, **kwargs: self.run_command(*args)), \
                    patch.dict(os.environ, BOOKS_HANDOFF=mode):
                install.install(self.revision, self.frontend, mode)
            operation.before_switch.assert_called_once()
            operation.switched.assert_called_once_with(target)
            self.assertIn('BOOKS_BROWSER_SOURCES=' + ('KXO' if target else '') + '\n', (self.site / 'books.env').read_text())
            kept.restore.assert_not_called()
            self.build.assert_not_called()
            self.register.assert_not_called()

    def test_finish_retains_zlibrary_and_registers_only_kxo(self):
        kept = self.keep('ZLIBRARY')
        pending = Mock(source='KXO', revision=self.revision)
        pending.approval.return_value = nullcontext()
        self.containers.update(('oracle-books-owner-kxo', 'oracle-books-owner-kxo-egress'))
        original = install.live

        def live(service):
            result = original(service)
            result['Config']['Env'][-1] = 'BOOKS_BROWSER_SOURCES=ZLIBRARY'
            return result

        with patch.object(install, 'retained_owner', return_value=kept), patch.object(install, 'start_worker') as start, \
                patch.object(install.resident, 'Resident', return_value=pending), patch.object(install, 'live', live), \
                patch.dict(os.environ, BOOKS_HANDOFF='KXO_FINISH'):
            install.install(self.revision, self.frontend, 'KXO_FINISH')
        self.assertEqual(start.call_args.args[-1], [kept, pending])
        self.assertIn('BOOKS_BROWSER_SOURCES=KXO,ZLIBRARY\n', (self.site / 'books.env').read_text())
        self.register.assert_called_once_with(pending, self.revision)
        self.assertEqual(self.admin.call_args.args[1], [pending])
        kept.restore.assert_not_called()

    def test_old_unregistered_pair_and_duplicate_selection_rejected(self):
        self.containers.update(('oracle-books-owner-kxo', 'oracle-books-owner-kxo-egress'))
        with self.assertRaisesRegex(RuntimeError, 'verified receipts'):
            self.release()
        self.keep('ZLIBRARY')
        with self.assertRaisesRegex(RuntimeError, 'already active'):
            self.release()
        self.build.assert_not_called()

    def test_drift_stops_before_new_browser(self):
        kept = self.keep('KXO')
        changed = Mock(source='KXO', accepted={'source': 'KXO', 'changed': True})
        with patch.object(install, 'retained_owner', side_effect=[kept, changed, changed]), \
                self.assertRaisesRegex(RuntimeError, 'changed during release'):
            self.release()
        self.build.assert_not_called()
        kept.restore.assert_not_called()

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
            self.assertEqual(args.count('--pids-limit'), 1)
            self.assertEqual(args[args.index('--pids-limit') + 1], '512')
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
            if source == 'KXO':
                transfer = install.resident.Resident(self.site, self.revision, 'browser', 'policy')
                transfer.folder.mkdir(mode=0o700)
            else:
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
                self.assertEqual(args.count('--pids-limit'), 1)
                expected_pids = '512' if source == 'KXO' and args is not gateway else '160'
                for flag, value in (('--user', '1001:1001'), ('--cap-drop', 'ALL'), ('--security-opt', 'no-new-privileges'),
                                    ('--cpus', '1'), ('--pids-limit', expected_pids), ('--memory', '192m' if args is gateway else '1100m')):
                    self.assertEqual(args[args.index(flag) + 1], value)
            for args in (smoke, owner):
                self.assertIn('seccomp=policy', args)
                self.assertEqual(args[args.index('--shm-size') + 1], '192m')
                self.assertEqual(args[args.index('--tmpfs') + 1], '/tmp:rw,nosuid,nodev,noexec,size=384m,mode=1777')

    def test_shelf_drift_blocks_prepare_before_browser(self):
        with patch.dict(os.environ, BOOKS_HANDOFF='KXO_PREPARE'), patch.object(install.resident, 'Resident') as owner, \
                patch.object(install, 'existing_shelf', return_value=None), self.assertRaisesRegex(RuntimeError, 'refresh'):
            install.install(self.revision, self.frontend, 'KXO_PREPARE')
        owner.return_value.prepare.assert_not_called()
        self.assert_restored()

    def test_shelf_refresh_failure_restores_original_before_worker_switch(self):
        with patch.dict(os.environ, BOOKS_HANDOFF='false'), patch.object(install, 'existing_shelf', return_value=None), \
                patch.object(install, 'start_broker', side_effect=RuntimeError('shelf verification')) as start, \
                patch.object(install.handoff, 'wait_for') as wait, self.assertRaisesRegex(RuntimeError, 'shelf verification'):
            install.install(self.revision, self.frontend, 'false')
        self.assertEqual(start.call_args.args[-1], self.site / 'refresh')
        self.assertNotIn(('docker', 'stop', install.WORKER), self.calls)
        wait.assert_called_once()
        self.assert_restored()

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
        resident = Mock(source='KXO', revision=self.revision)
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
