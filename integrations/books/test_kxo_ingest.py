import base64
import io
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from . import manga, worker
from .browser_runtime import bridge, checks, runtime
from .inspection import epub, test_inspection, test_refresh
from .manga.inventory import Snapshot
from .manga.test_detail import DOUBLE_ROW
from .manga.test_search import SearchPage, card


class CandidateIngestTest(unittest.TestCase):
    def test_login_conflict_stops_before_selection_and_request(self):
        page = SearchPage()
        page.controls['/my.php'] = '登入'
        page.request = Mock()
        grant = Mock()
        with patch('sys.stderr', new_callable=io.StringIO) as log, self.assertRaises(checks.Failure) as caught:
            manga.authorize(page, dict(source='KXO', itemId='KXO:42:7054'), grant)
        self.assertEqual(caught.exception.code, 'LOGIN_REQUIRED')
        self.assertEqual([path for path, _ in page.visits], ['/my.php'])
        self.assertIn('KXO_AUTHORIZE_FAILED LOGIN\n', log.getvalue())
        grant.assert_not_called()
        page.request.get.assert_not_called()

    def test_candidate_double_row_to_one_resident_authorization(self):
        gate = runtime.KxoGate(lambda ticket: (True, True))
        ticket = gate.begin()
        self.assertTrue(gate.complete(ticket))
        visits, actions = [], []
        request = Mock()
        request.get.return_value.status = 200
        request.get.return_value.body.return_value = b'{"url":"https://assets.invalid/synthetic"}'

        def extract(script):
            return json.loads(subprocess.check_output(['node', '-e', DOUBLE_ROW], input=script, text=True, timeout=5))[0]

        def new_page():
            page = SearchPage(card('A1', '合成一'), card('B2', '合成二'))
            page.visits = visits
            page.identity = dict(ids=['42', '42'], references=['42'])
            page.bodies['/my.php'] = '退出登錄 VIP開通日期 未知 VIP期限至 未知 VIP額度：每月 本月已用VIP額度：1.0M VIP每月額度：31.0M 剩餘：30.0M'
            page.request = request
            page.set_default_timeout = Mock()
            page.close = Mock()
            original_locator = page.locator

            def locator(selector):
                if selector == 'body' and page.url.startswith(manga.ORIGIN + '/c/'):
                    return Mock(inner_text=lambda: 'EPUB 卷列表 剩餘：30.0M')
                if selector == 'input[name="checkbox_vol"]:visible':
                    return Mock(evaluate_all=extract)
                return original_locator(selector)

            page.locator = locator
            return page

        context = Mock()
        context.new_page.side_effect = new_page

        def dispatch(source, action, value):
            self.assertEqual(source, 'KXO')
            actions.append((action, value))
            packet = json.dumps([action, value]).encode() + b'\n'
            stream = io.BytesIO(packet)
            runtime.kxo_dispatch(stream, context, gate=gate)
            self.assertIs(gate.ticket, ticket)
            return json.loads(stream.getvalue()[len(packet):])['result']

        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, PATH=os.environ['PATH'], clear=True):
            root = str(Path(temp).resolve())
            os.environ.update(BOOKS_READ_ONLY='true', BOOKS_KXO_MANUAL_INGEST='true', BOOKS_BROWSER_SOURCE='KXO',
                              BOOKS_KXO_SOCKET_DIR=root, BOOKS_MANGA_ROOT=root, BOOKS_STAGING_ROOT=root)
            with patch.object(bridge, 'request', side_effect=dispatch), patch.object(bridge, 'ingest_approved', return_value=True), \
                    patch.object(manga, 'session', side_effect=AssertionError('unexpected browser launch')), \
                    patch.object(manga, 'read_inventory', return_value=Snapshot(False)), \
                    patch.object(manga, 'transfer', side_effect=TimeoutError('synthetic stop')):
                self.assertTrue(worker.execute('manga', 'status', {})['available'])
                books = worker.execute('manga', 'search', {'query': '合成'})['books']
                result = worker.execute('manga', 'volumes', {'candidateId': books[1]['candidateId']})
                self.assertEqual([path for path, _ in visits if path.startswith('/c/')], ['/c/B2.htm'])
                self.assertEqual(result['bookId'], '42')
                volumes = result['catalog']['volumes']
                self.assertEqual([(entry['itemId'], entry['label'], entry['sizeBytes']) for entry in volumes], [
                    ('KXO:42:7054', '卷 01', 13 * 1024**2), ('KXO:42:3186', '卷 02', 8704 * 1024)])
                item = volumes[1]['itemId']
                choice = dict(source='KXO', itemIds=[item], replaceExisting=False)
                self.assertTrue(worker.execute('manga', 'validate', choice)['available'])
                request.get.assert_not_called()
                task = dict(source='KXO', taskId='synthetic', itemId=item, replaceExisting=False)
                start = len(visits)
                with patch('sys.stderr', new_callable=io.StringIO) as log, self.assertRaisesRegex(TimeoutError, 'synthetic stop'):
                    worker.execute('manga', 'download', task)
                self.assertEqual([path for path, _ in visits[start:]], ['/my.php', '/c/42.htm'])
                self.assertEqual(log.getvalue(), 'KXO_AUTHORIZE PRECHECK\nKXO_AUTHORIZE RESPONSE_VALID\n')
                with self.assertRaises(ValueError):
                    worker.execute('manga', 'download', task)
                self.assertEqual(actions[-3:], [('volumes', {'candidateId': 'B2'}), ('volumes', '42'), ('authorize', item)])
                self.assertEqual([path for path, _ in visits if path.startswith('/c/')], ['/c/B2.htm', '/c/42.htm', '/c/42.htm'])
                request.get.assert_called_once_with(manga.ORIGIN + '/getdownurl.php?b=42&v=3186&mobi=2&vip=0&json=1',
                                                    max_redirects=0, max_retries=0, timeout=35000)


class ManualKxoTest(unittest.TestCase):
    def setUp(self):
        test_refresh.RefreshTest.setUp(self)
        os.environ.update(BOOKS_READ_ONLY='true', BOOKS_KXO_MANUAL_INGEST='true',
                          BOOKS_KXO_SOCKET_DIR=str(self.root), BOOKS_BROWSER_SOURCE='KXO')
        marker = self.root / 'MANGA' / '.books-manga-root'
        marker.write_bytes(b'medianexus-manga-v1\n')
        marker.chmod(0o600)
        self.item = 'KXO:1:1001'
        self.request = dict(source='KXO', taskId='task', itemId=self.item, replaceExisting=False)
        self.choice = dict(source='KXO', itemIds=[self.item], replaceExisting=False)
        self.record = self.folder / '.inspection' / (epub.digest(self.item) + '.json')
        self.catalog = dict(remainingBytes=5000, volumes=[dict(itemId=self.item, stock='MISSING', sizeBytes=4000)])
        self.context = Mock()
        self.page = self.context.new_page.return_value
        self.page.locator.return_value.inner_text.return_value = 'EPUB 卷列表 剩餘：30.0M'
        response = self.page.request.get.return_value
        response.status = 200
        response.body.return_value = b'{"url":"https://assets.invalid/private"}'
        self.gate = runtime.KxoGate(lambda ticket: (True, True))
        self.gate.complete(self.gate.begin())
        self.gate.run('status', {}, lambda: {'available': True})
        for mock in (patch.object(bridge, 'ingest_approved', return_value=True),
                     patch(__package__ + '.manga.inventory.mount_identity', return_value=('1', 2, 3)),
                     patch.object(bridge, 'request', side_effect=self.dispatch),
                     patch.object(manga, 'check_login'), patch.object(manga, 'guard_results'),
                     patch.object(manga, 'detail', return_value=self.catalog),
                     patch.object(manga, 'session', side_effect=AssertionError('second browser'))):
            mock.start()
            self.addCleanup(mock.stop)

    capture = test_refresh.RefreshTest.capture
    response = test_refresh.RefreshTest.response

    def dispatch(self, source, action, value):
        self.assertEqual(source, 'KXO')
        packet = json.dumps([action, value]).encode() + b'\n'
        stream = io.BytesIO(packet)
        runtime.kxo_dispatch(stream, self.context, gate=self.gate)
        return json.loads(stream.getvalue()[len(packet):])['result']

    def test_manual_to_readable_and_restart(self):
        self.assertTrue(worker.execute('manga', 'validate', self.choice)['available'])
        sample = self.root / 'fixture.epub'
        test_inspection.book(sample, image=True)
        asset = io.BytesIO(sample.read_bytes())
        asset.status, asset.length = 200, sample.stat().st_size
        with patch.object(manga, 'AssetConnection') as connection:
            connection.return_value.getresponse.return_value = asset
            receipt = worker.execute('manga', 'download', self.request)
            self.assertEqual(set(receipt), {'artifactId', 'sizeBytes'})
            self.assertEqual(worker.execute('manga', 'receipt', self.request), receipt)
            self.assertEqual(worker.execute('manga', 'download', self.request), receipt)
            connection.return_value.request.assert_called_once_with('GET', '/private')
        self.page.request.get.assert_called_once_with('https://kxo.moe/getdownurl.php?b=1&v=1001&mobi=2&vip=0&json=1',
                                                      max_redirects=0, max_retries=0, timeout=35000)
        self.assertEqual(self.context.new_page.call_count, 2)
        self.assertEqual(self.page.close.call_count, 2)
        request = dict(self.request, artifactId=receipt['artifactId'])
        checked = worker.execute('inspection', 'inspect', request)
        self.assertEqual(checked['status'], 'READY')
        request.update(artifactId=checked['artifactId'])
        self.assertEqual(worker.execute('inspection', 'publish', request)['status'], 'PUBLISHED')
        destination = Path(json.loads(self.record.read_text())['destination'])
        before = destination.stat().st_ino
        self.assertEqual(worker.execute('inspection', 'receipt', request)['status'], 'PUBLISHED')
        library = dict(id='comics', root='/comics', unavailable=False, scanEpub=True)
        entry = dict(id='book-1', libraryId='comics', url='/comics/' + str(destination.relative_to(self.root / 'MANGA')),
                     sizeBytes=destination.stat().st_size, deleted=False, media=dict(status='READY'))
        indexed = dict(content=[entry])
        image = base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=')
        self.responses = [(200, library), (200, dict(content=[])), (202, None), (200, indexed), (200, {'login': True}),
                          (200, library), (200, indexed), (200, image)]
        self.assertEqual(worker.execute('inspection', 'refresh', request)['status'], 'PUBLISHED')
        self.assertEqual(worker.execute('inspection', 'refresh', request)['status'], 'DONE')
        self.assertEqual(self.calls[-1][2], '/api/v1/books/book-1/pages/1')
        self.assertEqual(sum(call[1] == 'POST' for call in self.calls), 1)
        self.assertEqual(destination.stat().st_ino, before)
        self.assertEqual(self.page.request.get.call_count, 1)

    def test_denied_unknown_and_wrong_source(self):
        self.assertEqual(worker.execute('manga', 'receipt', self.request), {'status': 'UNKNOWN'})
        for key in ('BOOKS_READ_ONLY', 'BOOKS_KXO_MANUAL_INGEST', 'BOOKS_KXO_SOCKET_DIR'):
            with patch.dict(os.environ, {key: ''}), self.assertRaises(ValueError):
                worker.execute('manga', 'download', self.request)
        for invalid in (dict(self.request, replaceExisting=True), dict(self.request, itemId='KXO:A9:1'),
                        dict(self.request, url='https://invalid.invalid'), dict(self.request, source='QUARK')):
            with self.assertRaises(ValueError):
                worker.execute('manga', 'download', invalid)
        for module, action in [('quark', 'download'), ('novels', 'download'), ('inspection', 'publish')]:
            with self.assertRaises(ValueError):
                worker.execute(module, action, dict(self.request, source='QUARK'))
        with patch.object(bridge, 'ingest_approved', return_value=False), self.assertRaises(ValueError):
            self.dispatch('KXO', 'authorize', self.item)
        self.context.new_page.assert_not_called()
        self.page.request.get.side_effect = TimeoutError('synthetic private error')
        with patch('sys.stderr', new_callable=io.StringIO) as log, self.assertRaises(TimeoutError):
            worker.execute('manga', 'download', self.request)
        self.assertEqual(log.getvalue(), 'KXO_AUTHORIZE PRECHECK\nKXO_AUTHORIZE_FAILED RESPONSE_UNKNOWN\n')
        self.assertEqual(self.gate.phase, 'paused')
        for action in ('receipt', 'download'):
            with self.assertRaises(ValueError):
                worker.execute('manga', action, self.request)
        self.assertEqual(self.page.request.get.call_count, 1)

    def test_revoked_grant_stops_before_request(self):
        with patch.object(bridge, 'ingest_approved', side_effect=[True, False]), \
                patch('sys.stderr', new_callable=io.StringIO) as log, self.assertRaises(ValueError):
            self.dispatch('KXO', 'authorize', self.item)
        self.assertEqual(log.getvalue(), 'KXO_AUTHORIZE PRECHECK\nKXO_AUTHORIZE_FAILED GRANT\n')
        self.assertEqual(self.gate.phase, 'paused')
        self.page.request.get.assert_not_called()

    def test_invalid_response_cannot_recharge_or_leak(self):
        response = self.page.request.get.return_value
        response.body.return_value = b'not-json synthetic private body'
        response.dispose.side_effect = RuntimeError('synthetic cleanup error')
        with patch('sys.stderr', new_callable=io.StringIO) as log, self.assertRaises(json.JSONDecodeError):
            worker.execute('manga', 'download', self.request)
        self.assertEqual(log.getvalue(), 'KXO_AUTHORIZE PRECHECK\nKXO_AUTHORIZE_FAILED RESPONSE_INVALID\n')
        self.assertEqual(self.gate.phase, 'paused')
        response.dispose.assert_called_once_with()
        for action in ('receipt', 'download'):
            with self.assertRaises(ValueError):
                worker.execute('manga', action, self.request)
        self.page.request.get.assert_called_once()

    def test_wrong_ksbn_stops_before_inspection_and_cannot_recharge(self):
        sample = self.root / 'other.epub'
        test_inspection.book(sample, image=True)
        asset = io.BytesIO(sample.read_bytes())
        asset.status, asset.length = 200, sample.stat().st_size
        self.item = 'KXO:1:7054'
        self.catalog['volumes'][0]['itemId'] = self.item
        self.request.update(itemId=self.item)
        with patch.object(manga, 'AssetConnection') as connection:
            connection.return_value.getresponse.return_value = asset
            for action in ('download', 'receipt', 'download'):
                with self.assertRaises(ValueError):
                    worker.execute('manga', action, self.request)
        self.assertFalse(list(self.folder.glob('*.epub')))
        self.assertEqual(self.page.request.get.call_count, 1)

    def test_quota_and_stock_rechecked_before_charge(self):
        self.catalog['volumes'].append(dict(itemId='KXO:1:7071', stock='MISSING', sizeBytes=2000))
        self.assertFalse(worker.execute('manga', 'validate', dict(self.choice, itemIds=[self.item, 'KXO:1:7071']))['available'])
        self.catalog['remainingBytes'] = None
        self.assertFalse(worker.execute('manga', 'validate', self.choice)['available'])
        self.catalog['volumes'][0]['stock'] = 'OWNED'
        with self.assertRaises(ValueError):
            self.dispatch('KXO', 'authorize', self.item)
        self.page.request.get.assert_not_called()
