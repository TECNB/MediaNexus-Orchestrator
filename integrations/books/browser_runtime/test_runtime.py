import io
import os
import socket
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from ..novels import owner
from .. import worker
from . import assets, bridge, handoff, runtime


class RuntimeTests(unittest.TestCase):
    def test_preserved_requires_known_stopped_identity(self):
        transfer = handoff.Handoff('KXO', None, None, self.directory)
        identity = handoff.PRESERVED['KXO']
        old = dict(Id=identity, Name='/' + transfer.original + '-preserved-' + identity[:12], Image=handoff.OLD_IMAGE,
                   State=dict(Status='exited', Pid=0), HostConfig=dict(RestartPolicy=dict(Name='no')),
                   Mounts=[dict(Source=str(transfer.profile), Destination='/profile')])
        transfer.check_preserved(old)
        for change in [dict(Id='b' * 64), dict(State=dict(Status='running', Pid=123)), dict(Name='/' + transfer.original),
                       dict(HostConfig=dict(RestartPolicy=dict(Name='unless-stopped'))), dict(Mounts=[])]:
            with self.assertRaises(ValueError):
                transfer.check_preserved({**old, **change})

    def test_restore_snapshot_after_health(self):
        for source, policy in [('KXO', 'no'), ('ZLIBRARY', 'unless-stopped')]:
            transfer = handoff.Handoff(source, None, None, self.directory)
            transfer.profile = self.profile
            transfer.changed = True
            transfer.replace_display = source == 'ZLIBRARY'
            transfer.old_id = 'a' * 64
            transfer.restart = policy
            events = []
            with patch.object(handoff, 'inspect', return_value={'State': {'Running': False}}), \
                    patch.object(transfer, 'released', side_effect=lambda returning: events.append('released')), \
                    patch.object(transfer, 'clean_display', side_effect=lambda: events.append('clean')), \
                    patch.object(handoff, 'wait_for', side_effect=lambda *args: events.append('health')), \
                    patch.object(handoff, 'docker', side_effect=lambda *args: events.append(' '.join(args[:-1]))), \
                    patch.object(transfer, 'check_launcher_after_restore'):
                transfer.restore()
            self.assertEqual(events, ['released', 'start', 'health', 'health'] if source == 'KXO' else
                             ['released', 'clean', 'start', 'health', 'health', 'update --restart=unless-stopped'])

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name).resolve()
        self.profile = root / 'profile'
        self.directory = root / 'ipc'
        for folder in (self.directory, self.profile, self.profile / 'Default', root / 'library', root / 'stage'):
            folder.mkdir(mode=0o700)
        (self.profile / 'Local State').touch()
        settings = patch.dict(os.environ, dict(BOOKS_READ_ONLY='true', BOOKS_ZLIBRARY_SOCKET_DIR=str(self.directory),
            BOOKS_ZLIBRARY_SINGLE_OWNER='1', BOOKS_ZLIBRARY_OWNER_PROFILE=str(self.profile), BOOKS_PROFILE_ID='10:15',
            BOOKS_STAGING_ROOT=str(root / 'stage'), BOOKS_MANGA_ROOT=str(root / 'library')), clear=True)
        settings.start()
        self.addCleanup(settings.stop)

    def test_operator_gate_rechecks_and_never_signs(self):
        transfer = handoff.Handoff('KXO', None, None, self.directory)
        transfer.marker = self.profile / '.kxo-worker-owner'
        transfer.identity = '10:15'
        transfer.old_id = 'a' * 64
        with patch.object(handoff, 'wait_for', side_effect=ValueError('timeout')), self.assertRaises(ValueError):
            transfer.await_confirmation()
        self.assertFalse(transfer.marker.exists() or transfer.confirmation.exists())

        def invalid_receipt(check, reason, seconds):
            with transfer.confirmation.open('a') as record:
                record.write('881\n')
            self.assertTrue(check())

        with patch.object(handoff, 'wait_for', invalid_receipt), patch.object(transfer, 'released') as released:
            with self.assertRaises(FileNotFoundError):
                transfer.await_confirmation()
            released.assert_called_once()
        self.assertFalse(transfer.marker.exists() or transfer.confirmation.exists())

    def test_no_profile_takeover(self):
        with patch.object(runtime, 'mount_identity', return_value=('1', 10, 15)):
            with runtime.handoff('ZLIBRARY'):
                with self.assertRaises(BlockingIOError), runtime.handoff('ZLIBRARY'):
                    self.fail()
            lock = self.profile / 'SingletonCookie'
            lock.symlink_to('absent')
            with self.assertRaises(ValueError), runtime.handoff('ZLIBRARY'):
                self.fail()
            self.assertTrue(lock.is_symlink())
            self.assertFalse((self.profile / '.kxo-worker-owner').exists())

    def test_kxo_requires_manual_marker(self):
        del os.environ['BOOKS_ZLIBRARY_OWNER_PROFILE']
        with patch.dict(os.environ, KXO_PROFILE=str(self.profile), BOOKS_KXO_SOCKET_DIR=str(self.directory)), \
                patch('books.manga.ownership.mount_identity', return_value=('1', 10, 15)):
            with self.assertRaises(FileNotFoundError), runtime.handoff('KXO'):
                self.fail()
            self.assertFalse((self.profile / '.kxo-worker-owner').exists())

    def test_socket_not_replaced_and_permissions_required(self):
        path = bridge.endpoint('ZLIBRARY')
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(str(path))
            path.chmod(0o660)
            with self.assertRaises(ValueError):
                bridge.request('ZLIBRARY', 'health')
            with self.assertRaises(ValueError), runtime.handoff('ZLIBRARY'):
                self.fail()
            self.assertTrue(path.is_socket())

    def test_read_only_rejects_untrusted_requests(self):
        context = Mock()
        for packet in (b'["download",["/book/1/a","title","","label"]]\n', b'["verify",null]\n', b'["search","../x"]\n'):
            with self.assertRaises(ValueError):
                owner.dispatch(context, io.BytesIO(packet))
            with self.assertRaises(ValueError):
                runtime.kxo_dispatch(io.BytesIO(packet))
        context.new_page.assert_not_called()
        with self.assertRaises(ValueError):
            assets.seccomp(b'{"defaultAction":"SCMP_ACT_ALLOW"}')

    def test_readonly_worker_only_returns_catalog(self):
        row = dict(ref='/book/1/a', label='星河', language='中文', size='1 MB', cover=None)
        with patch.object(owner.OwnerClient, 'call', return_value=[['星河', '作者', [row]]]) as client:
            result = worker.execute('novels', 'search', {'source': 'ZLIBRARY', 'query': '星河'})
            client.assert_called_once_with('search', '星河')
            self.assertTrue(result['books'][0]['editions'][0]['itemId'].startswith('catalog:'))
            for action in ('cover', 'download', 'validate', 'receipt'):
                with self.assertRaises(ValueError):
                    worker.execute('novels', action, {'source': 'ZLIBRARY'})
        with patch.dict(os.environ, BOOKS_KXO_SOCKET_DIR=str(self.directory)), \
                patch.object(bridge, 'request', return_value={'books': []}) as request:
            self.assertEqual(worker.execute('manga', 'search', {'query': '星河'}), {'books': []})
            request.assert_called_once_with('KXO', 'search', '星河')
            with self.assertRaises(ValueError):
                worker.execute('manga', 'download', {})
