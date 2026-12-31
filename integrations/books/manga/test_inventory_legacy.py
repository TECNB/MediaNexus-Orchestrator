import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import Mock, patch

from . import download, selection
from .inventory import census, inventory
from ..inspection import epub, shelf


def code(book, volume):
    digits = f'200{book:05d}{volume:04d}'
    check = -(sum(map(int, digits[::2])) + 3 * sum(map(int, digits[1::2]))) % 10
    return digits + str(check)


def fixture(path, value, key='KSBN', extra='', primary=None, scheme=None, publisher='Kox.moe'):
    with zipfile.ZipFile(path, 'w') as archive:
        archive.writestr('mimetype', epub.MIME)
        archive.writestr('META-INF/container.xml',
                         '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>')
        archive.writestr('book.opf', f'''<package xmlns="http://www.idpf.org/2007/opf"
            xmlns:opf="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/"
            unique-identifier="{primary or key}"><metadata>
            <dc:identifier id="{key}" opf:scheme="{scheme or key}">{value}</dc:identifier>
            <dc:publisher>{publisher}</dc:publisher><dc:rights>© Kox.moe</dc:rights>
            {extra}</metadata></package>''')


class LegacyInventoryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        base = Path(temp.name).resolve()
        self.root = base / 'library'
        self.stage = base / 'stage'
        self.root.mkdir()
        self.stage.mkdir()
        (self.root / '.books-manga-root').write_bytes(b'medianexus-manga-v1\n')
        for context in (patch.dict(os.environ, dict(BOOKS_MANGA_ROOT=str(self.root), BOOKS_STAGING_ROOT=str(self.stage),
                                                   BOOKS_KXO_MANUAL_INGEST='true'), clear=True),
                        patch(__package__ + '.inventory.mount_identity', return_value=('1', 2, 3))):
            context.start()
            self.addCleanup(context.stop)
        self.legacy = self.root / 'unrelated-name.epub'
        self.value = code(43, 1001) + '-1234567890'
        self.anchor = self.root / 'anchor.epub'
        fixture(self.anchor, code(43, 1002))

    def test_other_work_same_volume_is_not_a_duplicate_but_same_pair_blocks(self):
        for key in ('KSBN', 'KBookID'):
            with self.subTest(key=key):
                fixture(self.legacy, self.value, key)
                self.assertEqual(inventory('42').get('1001', 'MISSING'), 'MISSING')
                self.assertEqual(inventory('43').get('1001'), 'AMBIGUOUS')
                self.assertEqual(inventory('43').get('1002'), 'OWNED')
                state = dict(library='manga', comicIdentity=['43', '1001'])
                self.assertIsNone(shelf.locate(self.root, {}, state))
                state['comicIdentity'] = ['42', '1001']
                self.assertEqual(shelf.locate(self.root, {}, state), self.root / epub.digest('KXO:42')[:12])
        fixture(self.root / 'second.epub', code(43, 1001))
        self.assertEqual(inventory('43').get('1001'), 'AMBIGUOUS')

    def test_no_anchor_unbound_record_damage_or_change_never_opens_shelf(self):
        fixture(self.legacy, self.value, 'KBookID')
        fixture(self.anchor, code(44, 1002))
        self.assertEqual(inventory('42').get('1001', 'MISSING'), 'UNKNOWN')
        fixture(self.anchor, code(43, 1002))
        with patch(__package__ + '.inventory.census', side_effect=[census(self.root), {}]):
            self.assertIsNone(inventory('42'))
        fixture(self.root / '42-1001.epub', '123', 'unknown')
        self.assertEqual(inventory('42').get('1001', 'MISSING'), 'UNKNOWN')
        self.legacy.write_bytes(b'broken')
        self.assertIsNone(inventory('42'))

    def test_legacy_requires_unique_bound_checked_identifier_and_provenance(self):
        wrong_check = self.value[:12] + str((int(self.value[12]) + 1) % 10) + self.value[13:]
        for changes in (dict(value=wrong_check), dict(value=self.value[:-1]), dict(value=self.value + '0'),
                        dict(value=code(43, 0) + '-1234567890'), dict(primary='other'), dict(scheme='ISBN'),
                        dict(publisher='kox.moe.invalid'), dict(extra='<dc:identifier id="KSBN">1</dc:identifier>'),
                        dict(extra='<dc:source>https://kxo.moe/c/42.htm</dc:source>')):
            with self.subTest(changes=changes):
                fixture(self.legacy, **dict({'value': self.value, 'key': 'KBookID'}, **changes))
                self.assertIsNone(inventory('42'))

    def test_legacy_never_authorizes_replacement_or_passes_new_artifact_checks(self):
        fixture(self.legacy, self.value, 'KBookID')
        request = dict(source='KXO', itemId='KXO:43:1001', taskId='synthetic')
        item = dict(itemId=request['itemId'], stock=inventory('43').get('1001'), sizeBytes=1)
        with patch(__package__ + '.detail', return_value=dict(volumes=[item], remainingBytes=10)):
            for replace in (True, False):
                with self.assertRaises(ValueError):
                    selection(None, dict(request, replaceExisting=replace), for_charge=True)
        candidate = self.stage / 'candidate.epub'
        fixture(candidate, self.value)
        state = dict(request, library='manga', libraryVerified=True, comicIdentity=['43', '1001'])
        with zipfile.ZipFile(candidate) as archive:
            self.assertEqual(epub.classify(archive, 'book.opf', {'page': (0, 0, 0, True)}, set(), state,
                                           {'checks': []}), (None, None))
        with self.assertRaises(ValueError):
            shelf.publish(candidate, state, self.fail)
        authorize = Mock(return_value='synthetic')
        with patch(__package__ + '.transfer', side_effect=lambda url, stream, limit: stream.write(candidate.read_bytes())):
            with self.assertRaises(ValueError):
                download(request, authorize)
            with self.assertRaises(RuntimeError):
                download(request, authorize)
        authorize.assert_called_once_with(request['itemId'])
