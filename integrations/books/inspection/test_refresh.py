import json
import os
import secrets
import unittest
from pathlib import Path
from unittest.mock import patch

from . import epub, handle, refresh, shelf, test_inspection


class RefreshTest(unittest.TestCase):
    def setUp(self):
        test_inspection.InspectionTest.setUp(self)
        self.request.update(source='QUARK', itemId='a' * 64, artifactId='a' * 64 + '.epub')
        self.file = self.folder / self.request['artifactId']
        self.record = self.folder / '.inspection' / (epub.digest(self.request['itemId']) + '.json')
        os.environ.update(BOOKS_KOMGA_HOST='127.0.0.1', BOOKS_GRIMMORY_HOST='127.0.0.1',
                          BOOKS_KOMGA_LIBRARY_ID='comics', BOOKS_GRIMMORY_LIBRARY_ID='7',
                          BOOKS_KOMGA_LIBRARY_ROOT='/comics', BOOKS_GRIMMORY_LIBRARY_ROOT='/novels',
                          BOOKS_KOMGA_BASIC=secrets.token_hex(), BOOKS_GRIMMORY_ACCESS_TOKEN=secrets.token_hex())
        self.calls = []
        self.responses = []
        transport = patch.object(refresh.http.client, 'HTTPConnection')
        self.transport = transport.start()
        self.addCleanup(transport.stop)
        self.transport.return_value.request.side_effect = self.capture
        self.transport.return_value.getresponse.side_effect = self.response
        pause = patch.object(refresh.time, 'sleep')
        pause.start()
        self.addCleanup(pause.stop)

    def capture(self, method, endpoint, headers):
        self.calls.append((self.transport.call_args.args[1], method, endpoint, headers['Authorization'].split()[0]))

    def response(self):
        status, data = self.responses.pop(0)
        class Reply:
            def read(self, limit):
                return json.dumps(data).encode()[:limit]
        reply = Reply()
        reply.status = status
        return reply

    def state(self):
        return json.loads(self.record.read_text())

    def publish(self, library):
        manga = library == 'manga'
        test_inspection.book(self.file, image=manga, cover=not manga, packaged=False)
        original = self.file.read_bytes()
        checked = handle('inspect', self.request)
        self.assertEqual('READY', checked['status'])
        self.assertEqual(library, self.state()['library'])
        self.assertIs(self.state()['libraryVerified'], True)
        self.request.update(artifactId=checked['artifactId'])
        self.assertEqual('PUBLISHED', handle('publish', self.request)['status'])
        self.assertEqual(original, self.file.read_bytes())
        file = Path(self.state()['destination'])
        relative = file.relative_to(self.root / ('MANGA' if manga else 'NOVEL'))
        self.size = file.stat().st_size
        self.path = ('/comics/' if manga else '/novels/') + str(relative)

    def test_quark_manga_delayed_index_and_cross_source_duplicate(self):
        self.publish('manga')
        self.assertEqual(['1', '1001'], self.state()['comicIdentity'])
        library = dict(id='comics', root='/comics', unavailable=False, scanEpub=True)
        book = dict(libraryId='comics', url=self.path, sizeBytes=self.size, deleted=False, media=dict(status='READY'))
        self.responses = [(200, library), (200, dict(content=[])), (202, None),
                          (200, dict(content=[dict(book, libraryId='other')])),
                          (200, dict(content=[dict(book, url='/else/' + Path(self.path).name)])),
                          (200, dict(content=[book]))]
        self.assertEqual('DONE', handle('refresh', self.request)['status'])
        self.assertEqual([(25600, 'GET', '/api/v1/libraries/comics', 'Basic'),
                          (25600, 'GET', '/api/v1/books?library_id=comics&unpaged=true', 'Basic'),
                          (25600, 'POST', '/api/v1/libraries/comics/scan', 'Basic')], self.calls[:3])
        self.assertEqual(6, len(self.calls))
        other = dict(self.request, source='KXO', itemId='KXO:1:1001', artifactId='KXO-1-1001.epub')
        test_inspection.book(self.folder / other['artifactId'], image=True)
        self.assertEqual('READY', handle('inspect', other)['status'])
        self.assertEqual('REVIEW', handle('publish', other)['status'])
        self.assertEqual(1, len(list((self.root / 'MANGA').rglob('*.epub'))))

    def test_illustrated_quark_novel_wrong_library_path_and_retry(self):
        self.publish('novels')
        library = dict(id=7, paths=[dict(id=14, libraryId=7, path='/novels')])
        primary = dict(filePath=self.path, fileName=Path(self.path).name, bookType='EPUB')
        book = dict(libraryId=7, libraryPath=dict(id=14), primaryFile=primary)
        self.responses = [(200, dict(library, id=8)), (200, dict(library, paths=[dict(id=14, path='/other')])),
                          (200, library), (200, []), (204, None), (200, [dict(book, libraryId=9)]),
                          (200, [dict(book, libraryPath=dict(id=17))]),
                          (200, [dict(book, primaryFile=dict(primary, filePath='/other/' + Path(self.path).name))]),
                          (200, library), (200, [book])]
        with patch.object(shelf, 'publish', side_effect=AssertionError()):
            for _ in range(3):
                self.assertEqual('PUBLISHED', handle('refresh', self.request)['status'])
            self.assertEqual(8, len(self.calls))
            self.assertEqual('DONE', handle('refresh', self.request)['status'])
        self.assertEqual([(6060, 'PUT', '/api/v1/libraries/7/refresh', 'Bearer')],
                         [call for call in self.calls if call[1] != 'GET'])
        self.assertEqual((6060, 'GET', '/api/v1/libraries/7/book', 'Bearer'), self.calls[-1])
        self.assertEqual(1, len(list((self.root / 'NOVEL').rglob('*.epub'))))

    def test_scan_failure_backoff_then_retry(self):
        self.publish('manga')
        library = (200, dict(id='comics', root='/comics', unavailable=False, scanEpub=True))
        empty = (200, dict(content=[]))
        indexed = dict(libraryId='comics', url=self.path, sizeBytes=self.size, deleted=False, media=dict(status='READY'))
        self.responses = [library, empty, (503, None), library, empty, empty, empty, empty,
                          library, empty, (202, None), (200, dict(content=[indexed]))]
        with patch.object(refresh.time, 'time', side_effect=[100, 110, 161]):
            for expected in ('PUBLISHED', 'PUBLISHED', 'DONE'):
                self.assertEqual(expected, handle('refresh', self.request)['status'])
        self.assertEqual(2, sum(call[1] == 'POST' for call in self.calls))

    def test_untrusted_host_redirect_and_legacy_record(self):
        self.publish('novels')
        with patch.dict(os.environ, BOOKS_GRIMMORY_HOST='outside.invalid'):
            self.assertEqual('PUBLISHED', handle('refresh', self.request)['status'])
        self.transport.assert_not_called()
        self.responses = [(302, None)]
        self.assertEqual('PUBLISHED', handle('refresh', self.request)['status'])
        state = self.state()
        del state['libraryVerified']
        self.record.write_text(json.dumps(state))
        self.assertEqual('REVIEW', handle('refresh', self.request)['status'])
        self.assertEqual(1, len(self.calls))

    def test_unsupported_identity_and_injected_destination(self):
        test_inspection.book(self.file, image=True, identified=False)
        self.assertEqual('REVIEW', handle('inspect', self.request)['status'])
        self.assertNotIn('library', self.state())
        self.assertNotIn('libraryVerified', self.state())
        self.assertEqual('FAILED', handle('inspect', dict(self.request, library='novels'))['status'])
        self.assertEqual('REVIEW', handle('publish', self.request)['status'])
        self.transport.assert_not_called()
