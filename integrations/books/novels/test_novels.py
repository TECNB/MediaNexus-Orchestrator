import os
import tempfile
import unittest
import zipfile
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import Mock, patch

from . import LIGHT, ZLIB, browser, claims, handle


class NovelTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        settings = patch.dict(os.environ, BOOKS_STAGING_ROOT=str(self.root),
                              BOOKS_NOVELS_PROFILE_ROOT=str(self.root))
        settings.start()
        self.addCleanup(settings.stop)
        session = patch.object(browser, 'session', return_value=nullcontext(Mock()))
        session.start()
        self.addCleanup(session.stop)

    def search(self):
        rows = [dict(ref=str(index), label=name, language='中文', size=size, cover=None)
                for index, (name, size) in enumerate([('精校 插画', '90 MB'), ('完本 精校', '50 MB'),
                                                      ('完本 精校 插画 含设定', '1 MB')])]
        with patch.object(browser, 'z_books', return_value=[('星河', '作者', rows)]):
            return handle('search', dict(source=ZLIB, query='星河'))['books'][0]['editions']

    def test_ranking_and_alternative(self):
        editions = self.search()
        self.assertEqual(['1 MB', '50 MB', '90 MB'], [row['size'] for row in editions])
        self.assertEqual([True, False, False], [row['recommended'] for row in editions])
        self.assertFalse(claims('未完结 无插画 重号'))
        item = editions[1]['itemId']
        self.assertNotIn('ref', editions[1])
        with patch.object(browser, 'verify_edition'):
            result = handle('validate', dict(itemIds=[item], source=ZLIB, replaceExisting=False))
            self.assertTrue(result['available'])
            self.assertEqual(64, len(result['selectionKeys'][0]))
            again = handle('validate', dict(itemIds=[self.search()[1]['itemId']], source=ZLIB))
            self.assertEqual(result, again)
        self.assertFalse(handle('validate', dict(itemIds=[item], source=LIGHT))['available'])
        self.assertFalse(handle('validate', dict(itemIds=[item, editions[0]['itemId']], source=ZLIB))['available'])
        self.assertIsNone(handle('cover', dict(itemId=item))['image'])

    def test_http_failure_and_unknown_actions(self):
        page = Mock()
        page.url = browser.ORIGINS[ZLIB] + '/s/test'
        page.goto.return_value.ok = False
        page.goto.return_value.status = 517
        page.goto.return_value.request.url = page.url
        page.goto.return_value.request.redirected_from = None
        with patch.object(browser, 'session', return_value=nullcontext(page)):
            self.assertFalse(handle('status', dict(source=ZLIB))['available'])
            result = handle('search', dict(source=ZLIB, query='星 河'))
            self.assertFalse(result['available'])
            self.assertIn('/s/%E6%98%9F%20%E6%B2%B3', page.goto.call_args.args[0])
        with self.assertRaises(ValueError):
            handle('other', {})

    def test_synthetic_cards_and_original_cover(self):
        page = Mock()
        page.url = browser.ORIGINS[ZLIB] + '/s/test'
        normal = Mock()
        empty_loc = Mock()
        empty_loc.count.return_value = 0
        page.locator.side_effect = lambda selector: empty_loc if any(k in selector for k in ('captcha', 'challenge', 'password')) else normal
        page.title.return_value = 'Z-Library'
        page.goto.return_value = Mock(ok=True, status=200, request=Mock(url=page.url, redirected_from=None))
        page.get_by_text.return_value = empty_loc
        cards = []
        for number, title in enumerate(['星河【完本】', '星河【完本 插画】'], 1):
            card = Mock()
            card.evaluate.return_value = [title, '作者', 'epub', f'/book/{number}/abc/slug', '中文', '2 MB']
            card.locator.return_value.first.evaluate.return_value = 'data:image/jpeg;base64,/9j/2Q=='
            cards.append(card)
        normal.all.return_value = cards
        with patch.object(browser, 'session', return_value=nullcontext(page)):
            result = handle('search', dict(source=ZLIB, query='星河'))
        self.assertEqual(1, len(result['books']))
        editions = result['books'][0]['editions']
        self.assertEqual(2, len(editions))
        self.assertEqual('星河【完本 插画】', editions[0]['label'])
        self.assertEqual('data:image/jpeg;base64,/9j/2Q==', handle('cover', dict(itemId=editions[0]['itemId']))['image'])

    def test_light_novel_uses_public_catalog(self):
        with patch.object(browser, 'session', side_effect=AssertionError('should not open browser')), \
             patch('integrations.books.novels.public_catalog.handle', return_value=dict(available=True, message='ok', books=[])) as pub:
            result = handle('search', dict(source=LIGHT, query='123'))
        self.assertTrue(result['available'])
        pub.assert_called_once()

    def test_receipt_and_no_overwrite(self):
        def save(page, source, selection, target, register):
            register()
            with zipfile.ZipFile(target, 'w') as archive:
                archive.writestr('mimetype', 'application/epub+zip')

        payload = dict(taskId='task1', itemId=self.search()[1]['itemId'], source=ZLIB)
        with patch.object(browser, 'acquire', side_effect=save) as acquire:
            result = handle('download', payload)
            self.assertTrue((self.root / 'task1' / result['artifactId']).is_file())
            self.assertEqual(result, handle('download', payload))
            self.assertEqual(result, handle('receipt', payload))
            acquire.assert_called_once()
        for task in ('..', '../other', 'link'):
            if task == 'link':
                (self.root / task).symlink_to(self.root)
            with self.assertRaises(ValueError):
                handle('download', dict(payload, taskId=task))

    def test_unknown_outcome_is_not_replayed(self):
        payload = dict(taskId='task2', itemId=self.search()[0]['itemId'], source=ZLIB)
        def timeout(page, source, selection, target, register):
            register()
            raise TimeoutError('private')

        with patch.object(browser, 'acquire', side_effect=timeout) as acquire:
            for attempt in range(2):
                with self.assertRaises(ValueError) as raised:
                    handle('download', payload)
                self.assertNotIn('private', str(raised.exception))
            acquire.assert_called_once()

    def test_worker_contract(self):
        from .. import worker
        item = self.search()[0]['itemId']
        payload = dict(source=ZLIB, replaceExisting=False, itemIds=[item])
        with patch.object(browser, 'verify_edition'):
            result = worker.execute('novels', 'validate', payload)
        self.assertTrue(result['available'])
        self.assertEqual(64, len(result['selectionKeys'][0]))

        def save(page, source, selection, target, register):
            register()
            with zipfile.ZipFile(target, 'w') as archive:
                archive.writestr('mimetype', 'application/epub+zip')

        request = dict(taskId='task', source=ZLIB, itemId=item, replaceExisting=False)
        with patch.object(browser, 'acquire', side_effect=save) as transfer:
            receipt = worker.execute('novels', 'download', request)
            self.assertEqual(receipt, worker.execute('novels', 'receipt', request))
            transfer.assert_called_once()
