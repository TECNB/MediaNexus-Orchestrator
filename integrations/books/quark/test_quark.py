import io
import json
import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from . import QuarkTV, handle


class QuarkTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.novels = self.root / 'novels'
        self.novels.mkdir()
        self.stage = self.root / 'stage'
        self.stage.mkdir()
        environment = patch.dict(os.environ, {'BOOKS_STAGING_ROOT': str(self.stage),
                                 'BOOKS_QUARK_STATE_ROOT': str(self.root / 'state'),
                                 'BOOKS_NOVEL_ROOT': str(self.novels)}, clear=True)
        environment.start()
        self.addCleanup(environment.stop)
        provider = patch(__package__ + '.QuarkTV')
        self.drive = provider.start().return_value
        self.addCleanup(provider.stop)
        self.catalog = {'/': [{'name': '系列', 'is_dir': True}, {'name': '单本.epub', 'is_dir': False}],
                        '/系列': [{'name': '星河〈上〉.epub', 'is_dir': False, 'size': 6},
                                {'name': '星河〈下〉.epub', 'is_dir': False, 'size': 6}]}
        self.drive.browse.side_effect = self.catalog.__getitem__

    def folder(self):
        return handle('browse', {})['folders'][0]['id']

    def test_smartstrm_live_directory_shape(self):
        self.catalog['/'] = [dict(name='书目', isdir=True, size=''), dict(name='阅读.epub', isdir=False, size=10)]
        result = handle('browse', {})
        self.assertEqual('书目', result['folders'][0]['name'])
        self.assertEqual(10, result['files'][0]['sizeBytes'])
        self.catalog['/'][0]['is_dir'] = False
        with self.assertRaises(ValueError):
            handle('browse', {})

    def local_book(self, part, identifier, author='作者'):
        folder = self.novels / identifier
        folder.mkdir()
        with zipfile.ZipFile(folder / 'book.epub', 'w') as archive:
            archive.writestr('mimetype', 'application/epub+zip')
            archive.writestr('META-INF/container.xml', '<container><rootfile full-path="book.opf"/></container>')
            archive.writestr('book.opf', f'''<package><metadata><title>星河第{part}卷</title>
                <identifier>urn:isbn:{identifier}</identifier><creator>{author}</creator>
                <publisher>出版社</publisher><language>zh</language>
                <meta name="calibre:series" content="星河"/><meta name="calibre:series_index" content="{part}"/>
                </metadata></package>''')

    def versions(self, checked=True, artwork=None):
        from ..inspection import handle as inspect
        from ..inspection.test_inspection import book
        self.local_book(1, '9780306406157')
        self.catalog['/系列'] = []
        folder = self.folder()
        for part, identifier in enumerate(('9780306406157', '9783161484100'), 1):
            source = io.BytesIO()
            book(source, image=artwork == 'manga')
            content = io.BytesIO()
            with zipfile.ZipFile(source) as fixture, zipfile.ZipFile(content, 'w') as output:
                image_page = {'cover': 'OPS/0.xhtml', 'illustration': 'OPS/1.xhtml'}.get(artwork)
                for member in fixture.namelist():
                    data = fixture.read(member)
                    if member == image_page:
                        data = data.replace(b'</body>', b'<img src="art.jpg"/></body>')
                    if member.endswith('.opf'):
                        fields = f'''<identifier>urn:isbn:{identifier}</identifier><title>星河第{part}卷</title>
                            <language>zh</language><creator>作者</creator><publisher>出版社</publisher>
                            <meta name="calibre:series" content="星河"/><meta name="calibre:series_index" content="{part}"/>'''
                        if artwork == 'manga':
                            fields += '<identifier id="KSBN">2000000110010</identifier>'
                        if image_page:
                            properties = ' properties="cover-image"' if artwork == 'cover' else ''
                            image = f'<item id="art" href="art.jpg" media-type="image/jpeg"{properties}/>'
                            data = data.replace(b'</manifest>', image.encode() + b'</manifest>')
                        data = data.split(b'<metadata>')[0] + b'<metadata>' + fields.encode() + data[data.index(b'</metadata>'):]
                    output.writestr(member, data)
                if image_page:
                    output.writestr('OPS/art.jpg', b'fixture')
            self.catalog['/系列'].append(dict(name=f'星河 第0{part}卷 [ISBN {identifier}].epub', is_dir=False,
                                            fid=str(part), mtime=123, size=content.tell()))
            if checked:
                content.seek(0)
                content.status = 200
                self.drive.stream.return_value = content
                key = handle('browse', {'folderId': folder})['files'][-1]['id']
                payload = dict(source='QUARK', taskId=f'part{part}', itemId=key)
                staged = handle('download', payload)
                request = dict(payload, artifactId=staged['artifactId'], replaceExisting=False)
                checked_file = inspect('inspect', request)
                self.assertEqual(checked_file['status'], 'READY')
                self.assertEqual(checked_file['details']['images'] > 0, artwork is not None)
                record, = (self.stage / payload['taskId'] / '.inspection').glob('*.json')
                state = json.loads(record.read_text())
                self.assertIs(state['libraryVerified'], True)
                self.assertEqual(state['library'], 'manga' if artwork == 'manga' else 'novels')
        self.drive.stream.reset_mock()
        return folder

    def test_no_type_evidence_never_assumes_novel_even_with_isbn(self):
        folder = self.versions(checked=False)
        files = handle('browse', {'folderId': folder})['files']
        self.assertEqual([file['shelf'] for file in files], ['UNKNOWN', 'UNKNOWN'])
        self.assertIn('类型', files[1]['shelfReason'])
        self.assertTrue(handle('validate', dict(source='QUARK', itemId=files[1]['id']))['available'])
        self.drive.stream.assert_not_called()

    def test_verified_cover_novel(self):
        folder = self.versions(artwork='cover')
        files = handle('browse', {'folderId': folder})['files']
        self.assertEqual([file['shelf'] for file in files], ['PRESENT', 'MISSING'])

    def test_verified_illustrated_novel(self):
        folder = self.versions(artwork='illustration')
        files = handle('browse', {'folderId': folder, 'query': '星河'})['files']
        self.assertEqual([file['shelf'] for file in files], ['PRESENT', 'MISSING'])
        self.assertTrue(handle('validate', dict(source='QUARK', itemId=files[1]['id']))['available'])

    def test_manga_cannot_use_novel_inventory(self):
        folder = self.versions(artwork='manga')
        files = handle('browse', {'folderId': folder})['files']
        self.assertEqual([file['shelf'] for file in files], ['UNKNOWN', 'UNKNOWN'])

    def test_legacy_or_conflicting_record_revokes_missing_selection(self):
        folder = self.versions()
        key = handle('browse', {'folderId': folder})['files'][1]['id']
        record, = (self.stage / 'part2' / '.inspection').glob('*.json')
        state = json.loads(record.read_text())
        legacy = state.copy()
        del legacy['libraryVerified']
        for altered in (legacy, dict(state, libraryVerified=False), dict(state, libraryVerified=1),
                        dict(state, library=None), dict(state, comicIdentity=['1', '2']),
                        dict(state, originalHash='0' * 64), dict(state, status='REVIEW')):
            record.write_text(json.dumps(altered))
            self.assertEqual(handle('browse', {'folderId': folder})['files'][1]['shelf'], 'UNKNOWN')
            self.assertFalse(handle('validate', dict(source='QUARK', itemId=key))['available'])

    def test_directory_search_inventory(self):
        root = handle('browse', {})
        self.assertEqual(root['files'][0]['part'], '单本')
        result = handle('browse', {'folderId': root['folders'][0]['id']})
        upper, lower = result['files']
        self.assertEqual(upper['groupId'], lower['groupId'])
        self.assertEqual(lower['part'], '下卷')
        self.assertEqual(lower['shelf'], 'UNKNOWN')
        self.assertNotIn('path', upper)
        self.assertEqual(handle('browse', {'query': '星 河'})['files'], [])

    def test_live_metadata_without_inventory_and_submit_recheck(self):
        folder = self.versions()
        upper, lower = handle('browse', {'folderId': folder, 'query': '星 河'})['files']
        self.assertEqual([upper['shelf'], lower['shelf']], ['PRESENT', 'MISSING'])
        self.assertEqual(upper['groupId'], lower['groupId'])
        self.assertFalse(handle('validate', {'source': 'QUARK', 'itemId': upper['id']})['available'])
        choice = {'source': 'QUARK', 'itemId': lower['id']}
        self.assertTrue(handle('validate', choice)['available'])
        self.local_book(2, '9783161484100')
        self.assertFalse(handle('validate', choice)['available'])
        self.assertEqual(handle('browse', {'folderId': folder, 'query': '02'})['files'][0]['shelf'], 'PRESENT')

    def test_same_name_conflict_incomplete_and_unavailable(self):
        folder = self.versions()
        choice = handle('browse', {'folderId': folder})['files'][1]['id']
        self.catalog['/系列'].append({'name': '星河 第03卷.epub', 'is_dir': False})
        self.assertEqual(handle('browse', {'folderId': folder})['files'][2]['shelf'], 'UNKNOWN')
        self.local_book(2, '9780140328721', '另一作者')
        result = handle('browse', {'folderId': folder})['files'][1]
        self.assertEqual(result['shelf'], 'UNKNOWN')
        self.assertIn('冲突', result['shelfReason'])
        (self.novels / 'broken.epub').write_bytes(b'incomplete')
        self.assertEqual({file['shelf'] for file in handle('browse', {'folderId': folder})['files']}, {'UNKNOWN'})
        self.novels.rename(self.root / 'offline')
        self.assertFalse(handle('validate', {'source': 'QUARK', 'itemId': choice})['available'])
        self.assertIn('不可用', handle('browse', {'folderId': folder})['files'][0]['shelfReason'])
        self.drive.browse.side_effect = PermissionError()
        self.assertFalse(handle('validate', {'source': 'QUARK', 'itemId': choice})['available'])
        self.drive.stream.assert_not_called()

    def test_verified_import_without_isbn_and_stale_mapping(self):
        from ..inspection import handle as inspect
        from ..inspection.test_inspection import book
        source = self.root / 'local.epub'
        book(source)
        entry = self.catalog['/'][1]
        entry.update(fid='first', mtime=123, size=source.stat().st_size)
        stream = io.BytesIO(source.read_bytes())
        stream.status = 200
        self.drive.stream.return_value = stream
        key = handle('browse', {})['files'][0]['id']
        payload = dict(source='QUARK', taskId='mapped', itemId=key)
        staged = handle('download', payload)
        request = dict(payload, artifactId=staged['artifactId'], replaceExisting=False)
        self.assertEqual(inspect('inspect', request)['status'], 'READY')
        self.assertEqual(inspect('publish', request)['status'], 'PUBLISHED')
        self.assertEqual(handle('browse', {})['files'][0]['shelf'], 'PRESENT')
        record, = (self.stage / 'mapped' / '.inspection').glob('*.json')
        os.utime(record, (1, 1))
        self.assertEqual(handle('browse', {})['files'][0]['shelf'], 'UNKNOWN')
        entry['mtime'] += 1
        self.assertEqual(handle('browse', {})['files'][0]['shelf'], 'UNKNOWN')

    def test_revalidate_and_stage_once(self):
        key = handle('browse', {'folderId': self.folder(), 'query': '下卷'})['files'][0]['id']
        choice = dict(source='QUARK', itemId=key)
        self.assertTrue(handle('validate', choice)['available'])
        stream = io.BytesIO(b'PK\x03\x04ok')
        stream.status = 200
        self.drive.stream.return_value = stream
        request = dict(choice, taskId='task1')
        result = handle('download', request)
        self.assertEqual((self.stage / 'task1' / result['artifactId']).stat().st_size, 6)
        with self.assertRaises(ValueError):
            handle('download', request)
        self.catalog['/系列'][1]['size'] = 7
        self.assertFalse(handle('validate', choice)['available'])
        with self.assertRaises(ValueError):
            handle('download', dict(choice, taskId='../task'))
        self.drive.stream.assert_called_once_with('/系列/星河〈下〉.epub')

    def test_refuses_client_locations(self):
        for payload in ({'folderId': '../'}, {'query': 'pan.quark.cn'}, {'url': 'other'}, {'folderId': '0' * 64}):
            with self.assertRaises(ValueError):
                handle('browse', payload)
        self.drive.browse.assert_not_called()

    def test_worker_recovers_receipt_without_repeating_acquisition(self):
        from ..worker import execute
        result = execute('quark', 'browse', {'folderId': self.folder(), 'query': '上卷'})
        key = result['files'][0]['id']
        selection = dict(source='QUARK', replaceExisting=False)
        verified = execute('quark', 'validate', dict(selection, itemIds=[key]))
        self.assertTrue(verified['available'])
        stream = io.BytesIO(b'PK\x03\x04ok')
        stream.status = 200
        self.drive.stream.return_value = stream
        payload = dict(selection, itemId=key, taskId='task2')
        staged = execute('quark', 'download', payload)
        self.assertEqual(execute('quark', 'receipt', payload), staged)
        self.drive.stream.assert_called_once()

    def test_denied_and_malformed_are_not_empty(self):
        self.drive.browse.side_effect = PermissionError('sensitive')
        self.assertFalse(handle('status', {})['available'])
        with self.assertRaises(ValueError) as error:
            handle('browse', {})
        self.assertNotIn('sensitive', str(error.exception))
        client = object.__new__(QuarkTV)
        for response in ({'success': False, 'files': []}, {}, {'success': True, 'files': None}):
            with patch.object(client, 'read', return_value=response), self.assertRaises(ValueError):
                client.browse('/')
        with patch.object(client, 'read', return_value={'success': True, 'url': 'http://localhost'}), self.assertRaises(ValueError):
            client.stream('/book.epub')
