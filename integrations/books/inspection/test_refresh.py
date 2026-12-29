import json
import os
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from . import handle, refresh, shelf, suwayomi


class MockResponse:
    def __init__(self, status, body=b'', content_type='application/json'):
        self.status = status
        self._body = body if isinstance(body, bytes) else json.dumps(body).encode()
        self._content_type = content_type

    def getheader(self, name, default=''):
        return self._content_type if name.lower() == 'content-type' else default

    def read(self, n=-1):
        return self._body


class RefreshDirectTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name).resolve()
        self.auth = root / 'auth'
        self.refresh_dir = root / 'refresh'
        self.auth.mkdir()
        self.refresh_dir.mkdir()
        (self.auth / 'komga.json').write_text(json.dumps({'key': 'komga-secret-key'}))
        now = int(time.time())
        (self.auth / 'grimmory.json').write_text(json.dumps({
            'accessToken': 'tok_access_1',
            'refreshToken': 'tok_refresh_1',
            'accessUntil': now + 3600,
            'refreshAfter': now - 60,
            'refreshUntil': now + 86400 * 20,
        }))
        self.env = patch.dict(os.environ, {
            'BOOKS_AUTH_ROOT': str(self.auth),
            'BOOKS_REFRESH_ROOT': str(self.refresh_dir),
            'BOOKS_KOMGA_HOST': '127.0.0.1',
            'BOOKS_KOMGA_LIBRARY_ID': 'lib-manga-1',
            'BOOKS_KOMGA_LIBRARY_ROOT': '/data/manga',
            'BOOKS_KOMGA_ALLOW_SCAN': 'true',
            'BOOKS_GRIMMORY_HOST': '127.0.0.1',
            'BOOKS_GRIMMORY_LIBRARY_ID': '7',
            'BOOKS_GRIMMORY_LIBRARY_ROOT': '/data/novels',
            'BOOKS_GRIMMORY_ALLOW_SCAN': 'true',
        })
        self.env.start()

    def tearDown(self):
        self.env.stop()
        self.temp.cleanup()

    def test_komga_scan_readable_first_page_and_suwayomi_sync(self):
        (self.auth / 'suwayomi.json').write_text(json.dumps({'username': 'admin', 'password': 'secret'}))
        scanned = []
        synced = []

        def fake_exchange(address, port, method, endpoint, headers, expected, body=None):
            if endpoint == '/api/v1/libraries/lib-manga-1':
                return {'id': 'lib-manga-1', 'root': '/data/manga', 'unavailable': False, 'scanEpub': True}
            if endpoint == '/api/v1/libraries/lib-manga-1/scan':
                scanned.append(True)
                return None
            if endpoint.startswith('/api/v1/books?'):
                if not scanned:
                    return {'content': []}
                return {'content': [{
                    'id': 'b-1', 'seriesId': 's-1', 'seriesTitle': '测试漫画',
                    'libraryId': 'lib-manga-1', 'url': '/data/manga/dir/KXO-1-000000000001.epub',
                    'deleted': False, 'sizeBytes': 1234, 'media': {'status': 'READY'},
                }]}
            if endpoint == '/api/v1/books/b-1/pages/1':
                return True
            raise AssertionError(f'unexpected {method} {endpoint}')

        with patch.object(refresh, 'exchange', side_effect=fake_exchange), \
             patch.object(refresh.time, 'sleep'), \
             patch.object(suwayomi, 'Client', return_value=object()), \
             patch.object(suwayomi, 'synchronize', side_effect=lambda book, client: synced.append(book['id'])):
            ok = refresh.confirm('manga', Path('dir/KXO-1-000000000001.epub'), 1234,
                                 verify_first_page=True, sync_suwayomi=True)
        self.assertTrue(ok)
        self.assertEqual(len(scanned), 1)
        self.assertEqual(synced, ['b-1'])

    def test_grimmory_single_root_guard_blocks_multi_path_scan(self):
        def fake_exchange(address, port, method, endpoint, headers, expected, body=None):
            return {'id': 7, 'paths': [{'id': 1, 'path': '/data/novels'}, {'id': 2, 'path': '/data/other'}]}

        with patch.object(refresh, 'exchange', side_effect=fake_exchange):
            with self.assertRaises(ValueError):
                refresh.confirm('novels', Path('a/book.epub'), 100)

    def test_grimmory_rotates_token_into_writable_refresh_root_not_ro_auth(self):
        now = int(time.time())
        (self.auth / 'grimmory.json').write_text(json.dumps({
            'accessToken': 'tok_old',
            'refreshToken': 'ref_old',
            'accessUntil': now + 100,
            'refreshAfter': now - 60,
            'refreshUntil': now + 86400 * 10,
        }))

        def fake_exchange(address, port, method, endpoint, headers, expected, body=None):
            self.assertEqual(endpoint, '/api/v1/auth/refresh')
            return {'accessToken': 'tok_new', 'refreshToken': 'ref_new', 'expires': 3600}

        with patch.object(refresh, 'exchange', side_effect=fake_exchange):
            token = refresh.grimmory_access('127.0.0.1', 6060)
        self.assertEqual(token, 'tok_new')
        self.assertEqual(json.loads((self.auth / 'grimmory.json').read_text())['accessToken'], 'tok_old')
        self.assertEqual(json.loads((self.refresh_dir / 'grimmory-token.json').read_text())['accessToken'], 'tok_new')


if __name__ == '__main__':
    unittest.main()
