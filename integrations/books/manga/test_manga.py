import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from . import ORIGIN, detail, handle, parse_open_detail, selection
from .catalog import parse_rows, remaining_bytes
from .inventory import census, inventory, mount_identity
from ..worker import check_selection


def epub(path, code=None, source='', metadata=''):
    identifier = f'<identifier id="KSBN">{code}</identifier>' if code else ''
    with zipfile.ZipFile(path, 'w') as archive:
        archive.writestr('META-INF/container.xml', '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>')
        archive.writestr('book.opf', f'<package><metadata><title>合成书卷一</title>{identifier}<source>{source}</source>{metadata}</metadata></package>')


def row(volume, label, vip=0):
    return dict(volume=str(volume), disabled=False, links=[f'https://kxo.moe/getdownurl.php?b=42&v={volume}&mobi=2&vip={vip}'],
                label=label, description='12.5 MB')


class MangaTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve() / 'shelf'
        self.root.mkdir()
        self.marker = self.root / '.books-manga-root'
        self.marker.write_bytes(b'medianexus-manga-v1\n')
        self.marker.chmod(0o600)
        mount = patch(__package__ + '.inventory.mount_identity', return_value=('1', 2, 3))
        self.mount = mount.start()
        self.addCleanup(mount.stop)
        environment = patch.dict(os.environ, {'BOOKS_MANGA_ROOT': str(self.root)}, clear=True)
        environment.start()
        self.addCleanup(environment.stop)

    def test_open_alias_and_numeric_recheck_only_trust_consistent_ids(self):
        page = Mock(url=ORIGIN + '/c/aB12.htm')
        page.get_by_role.return_value.count.return_value = 0
        data = dict(books=['42', '42'], references=['42', '42'], rows=[dict(row(7054, '卷03'), links=[])])
        page.locator.return_value.evaluate_all.return_value = data
        with patch(__package__ + '.guard_results'), patch(__package__ + '.visit') as visit, \
                patch(__package__ + '.check_login'), patch(__package__ + '.page_quota', return_value=9000):
            result = parse_open_detail(page, '42')
            visit.assert_not_called()
            self.assertEqual(result['volumes'][0]['itemId'], 'KXO:42:7054')
            self.assertEqual(detail(page, '42'), result)
            visit.assert_called_once_with(page, '/c/42.htm')
            with self.assertRaises(ValueError):
                parse_open_detail(page, 'aB12')
            data['references'] = ['43']
            with self.assertRaises(ValueError):
                parse_open_detail(page, '42')
            data.update(references=[], books=['42', '43'])
            with self.assertRaises(ValueError):
                parse_open_detail(page, '42')

    def test_ksbn_complete_snapshot_refresh_and_groups(self):
        epub(self.root / 'one.epub', '2000004210019')
        epub(self.root / 'same-title.epub', '2000004310020')
        rows = [row(1001, '第 01 卷'), row(1002, '卷02'), row(1003, '卷03', 1),
                row(2001, '第1-5話'), row(3001, '番外 1')]
        items = parse_rows('42', rows, inventory('42'))
        self.assertEqual([(item['group'], item['stock']) for item in items],
                         [('VOLUME', 'OWNED'), ('VOLUME', 'MISSING'), ('CHAPTER', 'MISSING'), ('EXTRA', 'MISSING')])
        epub(self.root / 'two.epub', '2000004210028')
        self.assertEqual(inventory('42')['1002'], 'OWNED')
        epub(self.root / 'duplicate.epub', '2000004210028')
        self.assertEqual(inventory('42')['1002'], 'AMBIGUOUS')

    def test_incomplete_or_changing_shelf_never_marks_missing(self):
        epub(self.root / 'one.epub', '2000004210019')
        with patch(__package__ + '.inventory.census', side_effect=[census(self.root), {}]):
            self.assertIsNone(inventory('42'))
        epub(self.root / 'unknown.epub')
        items = parse_rows('42', [row(1002, '卷02')], inventory('42'))
        self.assertEqual(items[0]['stock'], 'UNKNOWN')
        with patch(__package__ + '.detail', return_value={'volumes': items}), self.assertRaises(ValueError):
            selection(None, dict(source='KXO', itemId='KXO:42:1002'))
        (self.root / 'unknown.epub').unlink()
        (self.root / 'link.epub').symlink_to(self.root / 'one.epub')
        self.assertIsNone(inventory('42'))

    def test_verified_empty_shelf_is_manual_only(self):
        snapshot = inventory('42')
        self.assertTrue(snapshot.manual_only)
        items = parse_rows('42', [row(1001, '卷01')], snapshot)
        with patch(__package__ + '.detail', return_value={'volumes': items}):
            self.assertEqual(selection(None, dict(source='KXO', itemId='KXO:42:1001')), ('42', '1001'))
        self.mount.side_effect = [('1', 2, 3), ('2', 2, 3)]
        self.assertIsNone(inventory('42'))
        self.mount.side_effect = None
        self.marker.unlink()
        self.assertIsNone(inventory('42'))
        link = self.root.parent / 'symlink-shelf'
        link.symlink_to(self.root)
        with self.assertRaises(ValueError):
            mount_identity(link)

    def test_other_series_and_structured_index_limit_conflicts(self):
        epub(self.root / 'random.epub', source='https://kxo.moe/c/43.htm')
        epub(self.root / 'other.epub', source='https://kxo.moe/c/42.htm',
             metadata='<meta name="calibre:series" content="合成"/><meta name="calibre:series_index" content="2.0"/>')
        rows = [row(1001, '卷01'), row(1002, '卷02')]
        items = parse_rows('42', rows, inventory('42'))
        self.assertEqual([item['stock'] for item in items], ['MISSING', 'AMBIGUOUS'])
        self.assertTrue(inventory('43').unresolved)
        self.assertFalse(inventory('44').manual_only)
        epub(self.root / 'volume-999.epub', metadata='<meta name="calibre:series" content="无来源"/>'
             '<meta name="calibre:series_index" content="1"/>')
        stock = inventory('44')
        self.assertTrue(stock.manual_only)
        self.assertEqual(stock['position:1'], 'AMBIGUOUS')
        self.assertNotIn('1999', stock)

    def test_conflicting_ksbn_and_work_id_fail_closed(self):
        epub(self.root / 'one.epub', '2000004210019', 'https://kxo.moe/c/43.htm')
        self.assertIsNone(inventory('42'))

    def test_unconfigured_cdp_fails_closed_with_novnc_hint(self):
        result = handle('status', {})
        self.assertFalse(result['available'])
        self.assertIn('16086', result['message'])

    def test_explicit_other_version_only_accepts_upgrade(self):
        epub(self.root / 'other.epub', source='https://kxo.moe/getdownurl.php?b=42&amp;v=1001')
        items = parse_rows('42', [row(1001, '卷01')], inventory('42'))
        request = dict(source='KXO', itemId='KXO:42:1001')
        with patch(__package__ + '.detail', return_value={'volumes': items}):
            with self.assertRaises(ValueError):
                selection(None, request)
            self.assertEqual(selection(None, dict(request, replaceExisting=True)), ('42', '1001'))

    def test_quota_and_unconfigured_source(self):
        header = 'VIP開通日期 VIP期限至 VIP額度:每月 '
        self.assertEqual(remaining_bytes(header + 'VIP每月額度:30.0M 剩餘:2.0M'), 2097152)
        self.assertIsNone(remaining_bytes(header + 'VIP每月額度:1.0M 剩餘:2.0M'))
        self.assertFalse(handle('status', {})['available'])
        with self.assertRaises(ValueError):
            handle('unknown', {})

    def test_queue_rechecks_snapshot_on_submission(self):
        def catalog(action, payload):
            self.assertEqual(action, 'volumes')
            return {'remainingBytes': 100 * 1024**2, 'volumes': parse_rows('42', [row(1002, '卷02')], inventory(payload['bookId']))}
        adapter = SimpleNamespace(handle=catalog)
        request = dict(source='KXO', itemIds=['KXO:42:1002'], replaceExisting=False)
        epub(self.root / 'one.epub', '2000004210019')
        self.assertTrue(check_selection(adapter, 'manga', request)['available'])
        epub(self.root / 'unidentified.epub')
        self.assertFalse(check_selection(adapter, 'manga', request)['available'])
        self.assertEqual(parse_rows('42', [row(7054, '卷03')], {})[0]['itemId'], 'KXO:42:7054')
        with self.assertRaises(ValueError):
            parse_rows('42', [dict(row(1002, '卷03'), volume='7054')], {})
        with self.assertRaises(ValueError):
            parse_rows('42', [row(7054, '卷03'), row(7054, '卷04')], {})

    def test_completed_tags_nonstandard_extras_single_volume_and_slash_titles(self):
        from .catalog import text

        rows = [
            row(1010, '卷 10 [完結]'),
            row(1011, '全一卷'),
            row(2001, '可愛繪本'),
            row(2002, 'Fate/stay night 特典'),
            row(2003, '乱马1/2 公式書'),
        ]
        items = parse_rows('42', rows, {})
        self.assertEqual([(item['label'], item['group'], item['stock']) for item in items], [
            ('卷 10 [完結]', 'VOLUME', 'MISSING'),
            ('全一卷', 'VOLUME', 'MISSING'),
            ('可愛繪本', 'EXTRA', 'MISSING'),
            ('Fate/stay night 特典', 'EXTRA', 'MISSING'),
            ('乱马1/2 公式書', 'EXTRA', 'MISSING'),
        ])
        self.assertEqual(text('乱马1/2'), '乱马1/2')
        self.assertEqual(text('Fate/stay night'), 'Fate/stay night')
        for bad in ('https://kxo.moe/c/42.htm', '//kxo.moe/c/42.htm', r'bad\path', 'user@host', 'my_cookie', 'bad_token', 'a\x00b'):
            with self.assertRaises(ValueError):
                text(bad)

    def test_cbz_kxo_meta_inventory_deduplication(self):
        import json
        series_dir = self.root / '葬送的芙莉莲'
        series_dir.mkdir()
        (series_dir / 'cover.jpg').write_bytes(b'\xff\xd8\xff\xe0\xff\xd9')
        (series_dir / '.noxml').write_bytes(b'')
        (series_dir / 'details.json').write_text('{}', encoding='utf-8')
        with zipfile.ZipFile(series_dir / '卷01.cbz', 'w', compression=zipfile.ZIP_STORED) as archive:
            archive.writestr('0001.jpg', b'\xff\xd8\xff\xe0\xff\xd9')
            archive.writestr('kxo-meta.json', json.dumps({
                'source': 'KXO', 'seriesId': '42', 'volumeId': '1001',
                'title': '葬送的芙莉莲', 'label': '卷 01', 'sourceSha256': 'a' * 64, 'pageCount': 1,
            }))
        with zipfile.ZipFile(series_dir / '卷02.cbz', 'w', compression=zipfile.ZIP_STORED) as archive:
            archive.writestr('0001.jpg', b'\xff\xd8\xff\xe0\xff\xd9')
            archive.writestr('kxo-meta.json', json.dumps({
                'source': 'KXO', 'seriesId': '42', 'volumeId': '1002',
                'title': '葬送的芙莉莲', 'label': '卷 02', 'stock': 'OTHER',
                'sourceSha256': 'b' * 64, 'pageCount': 1,
            }))
        stock = inventory('42')
        self.assertEqual(stock.get('1001'), 'OWNED')
        self.assertEqual(stock.get('1002'), 'OTHER')
        self.assertEqual(stock.get('1003', 'MISSING'), 'MISSING')
