import json
import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from . import manga, novels, worker


def make_manga_epub(target, book='42', volume='1001'):
    ksbn = f'200{int(book):05d}{int(volume):04d}9'
    with zipfile.ZipFile(target, 'w') as archive:
        archive.writestr('mimetype', b'application/epub+zip', compress_type=zipfile.ZIP_STORED)
        archive.writestr('META-INF/container.xml', '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>')
        archive.writestr('book.opf', f'<package><metadata><title>合成漫画</title><identifier id="KSBN">{ksbn}</identifier></metadata></package>')


class WorkerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name).resolve()
        self.stage = self.root / 'stage'
        self.manga_dir = self.root / 'manga'
        self.novels_dir = self.root / 'novels'
        self.refresh_dir = self.root / 'refresh'
        self.novel_state = self.root / 'novel-state'
        for path in (self.stage, self.manga_dir, self.novels_dir, self.refresh_dir, self.novel_state):
            path.mkdir(mode=0o700)
        (self.manga_dir / '.books-manga-root').write_bytes(b'medianexus-manga-v1\n')
        (self.manga_dir / '.books-manga-root').chmod(0o600)
        self.env = patch.dict(os.environ, {
            'BOOKS_STAGING_ROOT': str(self.stage),
            'BOOKS_MANGA_ROOT': str(self.manga_dir),
            'BOOKS_NOVEL_ROOT': str(self.novels_dir),
            'BOOKS_REFRESH_ROOT': str(self.refresh_dir),
            'BOOKS_NOVELS_STATE_ROOT': str(self.novel_state),
        }, clear=True)
        self.env.start()

    def tearDown(self):
        self.env.stop()
        self.temp.cleanup()

    def test_kxo_validate_checks_inventory_and_quota(self):
        item = 'KXO:42:1001'
        with patch.object(manga, 'handle', return_value={
            'remainingBytes': 100,
            'volumes': [{'itemId': item, 'stock': 'MISSING', 'sizeBytes': 80}],
        }):
            ok = worker.execute('manga', 'validate', {'source': 'KXO', 'itemIds': [item], 'replaceExisting': False})
            self.assertTrue(ok['available'])
            self.assertEqual(len(ok['selectionKeys']), 1)

        with patch.object(manga, 'handle', return_value={
            'remainingBytes': 50,
            'volumes': [{'itemId': item, 'stock': 'MISSING', 'sizeBytes': 80}],
        }):
            no_quota = worker.execute('manga', 'validate', {'source': 'KXO', 'itemIds': [item], 'replaceExisting': False})
            self.assertFalse(no_quota['available'])

    def test_kxo_intent_prevents_automatic_double_charge_and_allows_explicit_redownload_once(self):
        payload = {'source': 'KXO', 'taskId': 'task-1', 'itemId': 'KXO:42:1001', 'replaceExisting': False}
        folder = self.stage / 'task-1'
        folder.mkdir(mode=0o700)
        intent = folder / ('.intent-' + worker.digest(payload['itemId']))
        intent.write_text(worker.digest(payload), encoding='ascii')
        intent.chmod(0o600)
        sent = folder / 'KXO-42-1001.sent'
        sent.touch(mode=0o600)

        # Receipt fails closed when artifact is missing (never auto-redownloads)
        with self.assertRaises(ValueError):
            worker.execute('manga', 'download', payload)

        with patch.object(manga.inventory, 'mount_identity', return_value=('1', 2, 3)):
            status = worker.execute('manga', 'redownloadStatus', payload)
            self.assertEqual(status, {'status': 'AVAILABLE'})

            def fake_transfer(url, target, limit):
                make_manga_epub(target.name, '42', '1001')
                target.seek(0)

            with patch.object(manga, 'authorize_volume_for', return_value=lambda item_id: 'https://kxo.moe/dl/1'), \
                 patch.object(manga, 'transfer', side_effect=fake_transfer):
                result = worker.execute('manga', 'redownload', {
                    **payload, 'ownerId': 7, 'version': 2, 'acceptDuplicateCharge': True,
                })
            self.assertEqual(result['artifactId'], 'KXO-42-1001.epub')
            self.assertGreater(result['sizeBytes'], 0)
            self.assertTrue((folder / '.redownload-once').is_file())
            self.assertEqual(worker.execute('manga', 'redownloadStatus', payload), {'status': 'RECOVER'})

    def test_environment_isolation_strips_unrelated_module_vars(self):
        with patch.dict(os.environ, {
            'BOOKS_STAGING_ROOT': str(self.stage),
            'BOOKS_KXO_CDP_URL': 'http://oracle-kxo-browser:9223',
            'BOOKS_ZLIBRARY_CDP_URL': 'http://oracle-zlibrary-browser:9223',
            'MEDIANEXUS_SMARTSTRM_PASSWORD': 'secret',
        }, clear=True):
            worker.isolate_environment('manga')
            self.assertIn('BOOKS_KXO_CDP_URL', os.environ)
            self.assertNotIn('BOOKS_ZLIBRARY_CDP_URL', os.environ)
            self.assertNotIn('MEDIANEXUS_SMARTSTRM_PASSWORD', os.environ)

    def test_novels_receipt_not_started_without_intent(self):
        payload = {'source': 'ZLIBRARY', 'taskId': 'task-n1', 'itemId': 'nov_' + 'a' * 32, 'replaceExisting': False}
        (self.stage / 'task-n1').mkdir(mode=0o700)
        self.assertEqual(worker.execute('novels', 'receipt', payload), {'status': 'NOT_STARTED'})


if __name__ == '__main__':
    unittest.main()
