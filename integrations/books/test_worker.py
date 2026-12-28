import json
import os
import secrets
import socket
import socketserver
import tempfile
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from . import worker, quark, novels
from .browser_runtime import bridge
from .inspection import authorization, broker, refresh
from .inspection.test_authorization import provision
from .inspection.test_inspection import book


class WorkerTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        keys = ('STAGING', 'MANGA', 'NOVEL', 'REFRESH', 'EVIDENCE')
        for key in keys:
            (self.root / key).mkdir()
        environment = patch.dict(os.environ, {f'BOOKS_{key}_ROOT': str(self.root / key) for key in keys}, clear=True)
        environment.start()
        os.environ['BOOKS_READ_ONLY'] = 'false'
        self.addCleanup(environment.stop)
        self.request = dict(taskId='task', source='QUARK', itemId='a' * 64, replaceExisting=False)
        self.folder = self.root / 'STAGING' / 'task'

    def test_private_only_and_closed_dispatch(self):
        self.assertTrue(worker.private('127.0.0.1'))
        self.assertFalse(worker.private('0.0.0.0'))
        self.assertFalse(worker.private('203.0.113.1'))
        with self.assertRaises(ValueError):
            worker.main()
        for module, action in [('admin', 'status'), ('quark', 'publish'), ('inspection', 'download')]:
            with self.assertRaises(ValueError):
                worker.execute(module, action, {})
        with patch.dict(os.environ, {}, clear=True), self.assertRaises(KeyError):
            worker.execute('quark', 'status', {})

    def test_internal_authentication_precedes_dispatch(self):
        server = SimpleNamespace(auth=b'Bearer ' + secrets.token_hex(24).encode(), query_timeout=1)
        body = json.dumps(dict(module='inspection', action='status', payload={})).encode()
        for auth, code in [(b'', b'403'), (server.auth, b'200')]:
            client, peer = socket.socketpair()
            with client, peer, patch.object(worker.signal, 'alarm'):
                client.sendall(b'POST /execute HTTP/1.0\r\nAuthorization: ' + auth + b'\r\nContent-Length: '
                               + str(len(body)).encode() + b'\r\n\r\n' + body)
                worker.Request(peer, ('127.0.0.1', 1), server)
                self.assertEqual(code, client.recv(2048).split()[1])

    def test_validate_uses_only_trusted_selections(self):
        payload = dict(source='KXO', itemIds=['KXO:1:2'], replaceExisting=False)
        with patch.dict(os.environ, BOOKS_READ_ONLY='true', BOOKS_KXO_MANUAL_INGEST='true', BOOKS_KXO_SOCKET_DIR=str(self.root)), \
                patch.object(bridge, 'request', return_value={'volumes': [{'itemId': 'KXO:1:2', 'stock': 'OTHER'}]}):
            self.assertFalse(worker.execute('manga', 'validate', payload)['available'])
            with self.assertRaises(ValueError):
                worker.execute('manga', 'validate', dict(payload, replaceExisting=True))
        choice = dict(source='ZLIBRARY', itemIds=['nov_' + 'b' * 32], replaceExisting=False)
        with patch.object(novels, 'handle', return_value={'available': False}) as validate:
            self.assertFalse(worker.execute('novels', 'validate', choice)['available'])
            validate.assert_called_once_with('validate', choice)
        with self.assertRaises(ValueError):
            worker.execute('quark', 'download', dict(self.request, taskId='../other'))
        self.folder.symlink_to(self.root / 'NOVEL')
        with self.assertRaises(ValueError):
            worker.execute('quark', 'download', self.request)

    def test_unknown_download_never_reissued(self):
        with patch.object(quark, 'handle', side_effect=TimeoutError) as download:
            with self.assertRaises(TimeoutError):
                worker.execute('quark', 'download', self.request)
            for action in ('receipt', 'download'):
                with self.assertRaises(ValueError):
                    worker.execute('quark', action, self.request)
            self.assertEqual(download.call_count, 1)

    def test_source_and_shelf_environment_boundaries(self):
        keys = set().union(*worker.MODULE_ENV.values(), {'BOOKS_WORKER_TOKEN', 'BOOKS_ZLIBRARY_OWNER_PROFILE',
                                                        'BOOKS_KOMGA_BASIC', 'BOOKS_GRIMMORY_ACCESS_TOKEN'})
        for module in worker.ACTIONS:
            with self.subTest(module=module), patch.dict(os.environ, {key: secrets.token_hex() for key in keys}):
                worker.isolate_environment(module)
                self.assertIn('BOOKS_STAGING_ROOT', os.environ)
                self.assertNotIn('BOOKS_WORKER_TOKEN', os.environ)
                self.assertNotIn('BOOKS_ZLIBRARY_OWNER_PROFILE', os.environ)
                self.assertEqual(module in ('inspection', 'quark'), 'BOOKS_NOVEL_ROOT' in os.environ)
                self.assertEqual(module == 'novels', 'BOOKS_ZLIBRARY_SOCKET_DIR' in os.environ)
                self.assertEqual(module == 'quark', 'MEDIANEXUS_SMARTSTRM_PASSWORD' in os.environ)
                for key in ('BOOKS_KOMGA_BASIC', 'BOOKS_GRIMMORY_ACCESS_TOKEN'):
                    self.assertNotIn(key, os.environ)

    def test_read_only_rejects_writes_before_dispatch(self):
        os.environ['BOOKS_READ_ONLY'] = 'true'
        worker.isolate_environment('quark')
        for module, action in [('quark', 'download'), ('manga', 'search'), ('novels', 'download'),
                               ('inspection', 'publish'), ('inspection', 'refresh')]:
            with self.assertRaises(ValueError):
                worker.execute(module, action, self.request)
        self.assertFalse(self.folder.exists())
        self.assertFalse(worker.execute('manga', 'status', {})['available'])

    def recover_and_publish(self, library):
        self.folder.mkdir()
        os.environ['BOOKS_QUARK_STATE_ROOT'] = str(self.root / 'quark-index')
        item = self.request['itemId']
        intent = self.folder / ('.intent-' + worker.digest(item))
        intent.write_text(worker.digest(self.request), encoding='ascii')
        original = self.folder / (item + '.epub')
        book(original, image=library == 'MANGA', cover=library == 'NOVEL', packaged=False)
        before = original.read_bytes()
        receipt = worker.execute('quark', 'receipt', self.request)
        self.assertEqual(dict(artifactId=original.name, sizeBytes=len(before)), receipt)
        self.assertEqual(worker.execute('quark', 'download', self.request), receipt)
        self.assertFalse((self.root / 'quark-index').exists())
        request = dict(self.request, artifactId=receipt['artifactId'])
        checked = worker.execute('inspection', 'inspect', request)
        self.assertEqual('READY', checked['status'])
        self.assertNotEqual(request['artifactId'], checked['artifactId'])
        request.update(artifactId=checked['artifactId'])
        self.assertEqual('PUBLISHED', worker.execute('inspection', 'publish', request)['status'])
        destination, = (self.root / library).rglob('*.epub')
        identity = destination.stat().st_ino
        self.assertEqual('PUBLISHED', worker.execute('inspection', 'receipt', request)['status'])
        self.assertEqual('PUBLISHED', worker.execute('inspection', 'publish', request)['status'])
        self.assertEqual(identity, destination.stat().st_ino)
        self.assertEqual(before, original.read_bytes())
        self.assertEqual([destination], list((self.root / library).rglob('*.epub')))
        return request, destination

    def verify_index(self, request, destination, port, sequence):
        provision(self.root)
        os.environ.update(BOOKS_KOMGA_USER_ID='test', BOOKS_GRIMMORY_USER_ID='7',
                          BOOKS_KOMGA_ALLOW_SCAN='true', BOOKS_GRIMMORY_ALLOW_SCAN='true')
        address = patch.object(refresh, 'SOCKET', str(self.root / 's.sock'))
        address.start()
        self.addCleanup(address.stop)
        server = socketserver.UnixStreamServer(refresh.SOCKET, broker.Confirmation)
        self.addCleanup(server.server_close)
        thread = threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        calls = []
        original_stat = destination.stat()

        def connection(host, actual_port, timeout):
            identity = False

            def send(method, path, headers, body=None):
                nonlocal identity
                identity = path.endswith('/users/me')
                if not identity:
                    scheme = 'Key' if 'X-API-Key' in headers else headers['Authorization'].split()[0]
                    calls.append((host, actual_port, method, path, scheme))

            def response():
                if identity:
                    return SimpleNamespace(status=200, read=lambda limit: json.dumps(dict(id='test' if port == 25600 else 7)).encode())
                _, _, status, data = sequence[len(calls) - 1]
                return SimpleNamespace(status=status, read=lambda limit: json.dumps(data).encode()[:limit])

            return SimpleNamespace(request=send, getresponse=response, close=lambda: None)

        with patch.object(authorization.http.client, 'HTTPConnection', connection), patch.object(broker.time, 'sleep'):
            for status, count in [('PUBLISHED', 1), ('PUBLISHED', 7), ('DONE', 9), ('DONE', 9)]:
                self.assertEqual(status, worker.execute('inspection', 'refresh', request)['status'])
                self.assertEqual(count, len(calls))
                self.assertEqual(status == 'DONE', any((self.root / 'REFRESH').glob('*.confirmed.json')))
        scheme = 'Key' if port == 25600 else 'Bearer'
        self.assertEqual([('127.0.0.1', port, method, path, scheme) for method, path, _, _ in sequence], calls)
        self.assertEqual(original_stat.st_ino, destination.stat().st_ino)
        self.assertEqual(original_stat.st_mtime_ns, destination.stat().st_mtime_ns)
        self.assertEqual('DONE', worker.execute('inspection', 'receipt', request)['status'])

    def test_komga_recovery_waits_for_exact_ready_index(self):
        request, destination = self.recover_and_publish('MANGA')
        os.environ.update(BOOKS_KOMGA_HOST='127.0.0.1', BOOKS_KOMGA_LIBRARY_ID='art',
                          BOOKS_KOMGA_LIBRARY_ROOT='/art')
        worker.isolate_environment('inspection')
        path = '/art/' + str(destination.relative_to(self.root / 'MANGA'))
        library = dict(id='art', root='/art', unavailable=False, scanEpub=True)
        entry = dict(libraryId='art', url=path, sizeBytes=destination.stat().st_size, deleted=False, media=dict(status='READY'))
        endpoint = '/api/v1/libraries/art'
        index = '/api/v1/books?library_id=art&unpaged=true'
        self.verify_index(request, destination, 25600, [
            ('GET', endpoint, 200, dict(library, id='other')),
            ('GET', endpoint, 200, library), ('GET', index, 200, dict(content=[])), ('POST', endpoint + '/scan', 202, None),
            ('GET', index, 200, dict(content=[dict(entry, libraryId='other')])),
            ('GET', index, 200, dict(content=[dict(entry, url='/else/' + destination.name)])),
            ('GET', index, 200, dict(content=[dict(entry, media=dict(status='PENDING'))])),
            ('GET', endpoint, 200, library), ('GET', index, 200, dict(content=[entry])),
        ])

    def test_grimmory_recovery_waits_for_exact_primary_file(self):
        request, destination = self.recover_and_publish('NOVEL')
        os.environ.update(BOOKS_GRIMMORY_HOST='127.0.0.1', BOOKS_GRIMMORY_LIBRARY_ID='9',
                          BOOKS_GRIMMORY_LIBRARY_ROOT='/text')
        worker.isolate_environment('inspection')
        path = '/text/' + str(destination.relative_to(self.root / 'NOVEL'))
        library = dict(id=9, paths=[dict(id=12, libraryId=9, path='/text')])
        primary = dict(filePath=path, fileName=destination.name, bookType='EPUB')
        entry = dict(libraryId=9, libraryPath=dict(id=12), primaryFile=primary)
        endpoint = '/api/v1/libraries/9'
        index = endpoint + '/book'
        self.verify_index(request, destination, 6060, [
            ('GET', endpoint, 200, dict(library, paths=[dict(id=12, path='/else')])),
            ('GET', endpoint, 200, library), ('GET', index, 200, []), ('PUT', endpoint + '/refresh', 204, None),
            ('GET', index, 200, [dict(entry, libraryId=8)]),
            ('GET', index, 200, [dict(entry, libraryPath=dict(id=13))]),
            ('GET', index, 200, [dict(entry, primaryFile=dict(primary, filePath='/else/' + destination.name))]),
            ('GET', endpoint, 200, library), ('GET', index, 200, [entry]),
        ])
