import json
import os
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from . import refresh


class RefreshDirectTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name).resolve()
        self.auth = root / 'auth'
        self.refresh_dir = root / 'refresh'
        self.auth.mkdir()
        self.refresh_dir.mkdir()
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
            'BOOKS_GRIMMORY_HOST': '127.0.0.1',
            'BOOKS_GRIMMORY_LIBRARY_ID': '7',
            'BOOKS_GRIMMORY_LIBRARY_ROOT': '/data/novels',
            'BOOKS_GRIMMORY_ALLOW_SCAN': 'true',
        }, clear=True)
        self.env.start()

    def tearDown(self):
        self.env.stop()
        self.temp.cleanup()

    def test_grimmory_waits_for_auto_index_before_triggering_scan(self):
        book_calls = 0
        scanned = []
        sleeps = []

        def fake_exchange(address, port, method, endpoint, headers, expected, body=None):
            nonlocal book_calls
            if endpoint == '/api/v1/libraries/7':
                return {'id': 7, 'paths': [{'id': 1, 'path': '/data/novels'}]}
            if endpoint == '/api/v1/libraries/7/book':
                book_calls += 1
                if book_calls == 1:
                    return []
                return [{
                    'libraryId': 7,
                    'libraryPath': {'id': 1},
                    'primaryFile': {
                        'filePath': '/data/novels/全职高手/全职高手.epub',
                        'fileName': '全职高手.epub',
                        'bookType': 'EPUB',
                    },
                }]
            if endpoint == '/api/v1/libraries/7/refresh':
                scanned.append(True)
                return None
            raise AssertionError(f'unexpected {method} {endpoint}')

        with patch.object(refresh, 'exchange', side_effect=fake_exchange), \
             patch.object(refresh.time, 'sleep', side_effect=sleeps.append):
            ok = refresh.confirm('novels', Path('全职高手/全职高手.epub'), 1234)
        self.assertTrue(ok)
        self.assertEqual(scanned, [])
        self.assertEqual(sleeps, [1.5])

    def test_grimmory_triggers_scan_only_if_still_unindexed_after_wait(self):
        scanned = []

        def fake_exchange(address, port, method, endpoint, headers, expected, body=None):
            if endpoint == '/api/v1/libraries/7':
                return {'id': 7, 'paths': [{'id': 1, 'path': '/data/novels'}]}
            if endpoint == '/api/v1/libraries/7/book':
                if not scanned:
                    return []
                return [{
                    'libraryId': 7,
                    'libraryPath': {'id': 1},
                    'primaryFile': {
                        'filePath': '/data/novels/凡人修仙传/凡人修仙传.epub',
                        'fileName': '凡人修仙传.epub',
                        'bookType': 'EPUB',
                    },
                }]
            if endpoint == '/api/v1/libraries/7/refresh':
                scanned.append(True)
                return None
            raise AssertionError(f'unexpected {method} {endpoint}')

        with patch.object(refresh, 'exchange', side_effect=fake_exchange), \
             patch.object(refresh.time, 'sleep'):
            ok = refresh.confirm('novels', Path('凡人修仙传/凡人修仙传.epub'), 1234)
        self.assertTrue(ok)
        self.assertEqual(len(scanned), 1)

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
