import json
import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from . import epub, handle, shelf


def book(file, numbers=(1, 2, 3), menu=None, packaged=True, missing=False, broken=False, image=False, stale=False,
         cover=False, identified=True, decorated=False, image_only_indices=(), title='合成测试书', identifier='edition'):
    with zipfile.ZipFile(file, 'w') as archive:
        if packaged:
            archive.writestr('mimetype', epub.MIME)
        archive.writestr('META-INF/container.xml', '<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>')
        fields = '' if missing else f'<title>{title}</title><language>zh</language>'
        manifest = '<item id="nav" href="nav.xhtml" properties="nav"/>'
        if image or cover or decorated or image_only_indices:
            archive.writestr('OPS/page.jpg', b'fixture')
        if image and identified:
            fields += '<identifier id="KSBN">2000000110010</identifier>'
        spine, links = [], []
        for index, value in enumerate(numbers):
            manifest += f'<item id="doc{index}" href="{index}.xhtml"/>'
            spine.append(f'<itemref idref="doc{index}"/>')
            anchor = 'lost' if broken else 'here'
            target = 'old' if stale and index == 1 else index
            links.append(f'<a href="{target}.xhtml#{anchor}">第{(menu or numbers)[index]}章 标题{index}</a>')
            content = '<img src="page.jpg"/>' if (image or index in image_only_indices) else f'<p>独立正文{index}</p>'
            if (cover and index == 0) or (decorated and not image and index not in image_only_indices):
                content = '<img src="page.jpg"/>' + content
            archive.writestr(f'OPS/{index}.xhtml', f'<html><body><h2 id="here">第{value}章 标题{index}</h2>{content}</body></html>')
        archive.writestr('OPS/nav.xhtml', '<html><body><nav role="doc-toc">' + ''.join(links) + '</nav></body></html>')
        archive.writestr('OPS/book.opf', f'<package><metadata><identifier>{identifier}</identifier>' + fields +
                         '</metadata><manifest>' + manifest + '</manifest><spine>' + ''.join(spine) + '</spine></package>')


class InspectionTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        keys = ('STAGING', 'MANGA', 'NOVEL', 'REFRESH', 'EVIDENCE')
        for key in keys:
            (self.root / key).mkdir()
        (self.root / 'MANGA' / '.books-manga-root').write_bytes(b'medianexus-manga-v1\n')
        (self.root / 'MANGA' / '.books-manga-root').chmod(0o600)
        environment = patch.dict(os.environ, {f'BOOKS_{key}_ROOT': str(self.root / key) for key in keys}, clear=True)
        environment.start()
        self.addCleanup(environment.stop)
        self.folder = self.root / 'STAGING' / 'task'
        self.folder.mkdir()
        self.reference = self.root / 'EVIDENCE' / (epub.digest('edition') + '.epub')
        self.item = 'nov_' + 'a' * 32
        self.file = self.folder / (self.item + '.epub')
        self.request = dict(taskId='task', source='ZLIBRARY', itemId=self.item, artifactId=self.file.name, replaceExisting=False)

    def test_repack_menu_and_reverify(self):
        book(self.file, menu=(1, 1, 3), packaged=False)
        before = self.file.read_bytes()
        checked = handle('inspect', self.request)
        self.assertEqual('READY', checked['status'])
        self.assertTrue(checked['details']['rechecked'])
        self.assertEqual(2, len(checked['details']['changes']))
        self.assertEqual(before, self.file.read_bytes())
        self.assertEqual('FAILED', handle('publish', self.request)['status'])
        with zipfile.ZipFile(self.folder / checked['artifactId']) as fixed:
            self.assertEqual('mimetype', fixed.namelist()[0])
            self.assertIn('第2章 标题1', fixed.read('OPS/nav.xhtml').decode())
        self.assertEqual('PUBLISHED', handle('publish', dict(self.request, artifactId=checked['artifactId']))['status'])

    def test_shared_numbering_errors_are_not_missing_text(self):
        numbers = list(range(1, 501)) + list(range(1, 895))
        numbers[230], numbers[506] = 230, 6
        for path in (self.file, self.reference):
            book(path, numbers)
        result = handle('inspect', self.request)
        self.assertEqual('READY', result['status'])
        self.assertEqual(1394, result['details']['documents'])
        self.assertEqual([], result['details']['changes'])
        self.assertEqual([], result['details']['issues'])
        self.assertIn('230 → 230', str(result['details']['checks']))
        self.assertIn('6 → 6', str(result['details']['checks']))
        self.assertIn('同版副本', str(result['details']['checks']))
        self.assertEqual('PUBLISHED', handle('publish', self.request)['status'])

    def test_link_repair_requires_adjacent_evidence(self):
        book(self.file, stale=True)
        result = handle('inspect', self.request)
        self.assertEqual('READY', result['status'])
        with zipfile.ZipFile(self.folder / result['artifactId']) as fixed:
            self.assertIn('1.xhtml#here', fixed.read('OPS/nav.xhtml').decode())
        book(self.file, stale=True, broken=True)
        self.assertEqual('REVIEW', handle('inspect', self.request)['status'])

    def test_verified_reference_repairs_only_heading_and_toc(self):
        book(self.file, (7, 7, 9))
        book(self.reference, (7, 8, 9))
        result = handle('inspect', self.request)
        self.assertEqual('READY', result['status'])
        self.assertEqual(2, len(result['details']['changes']))
        with zipfile.ZipFile(self.folder / result['artifactId']) as fixed:
            self.assertIn('第8章 标题1</h2><p>独立正文1', fixed.read('OPS/1.xhtml').decode())

    def test_catalog_requires_matching_body(self):
        book(self.file, missing=True)
        record = self.reference.with_suffix('.json')
        data = dict(identifier='edition', title='合成测试书', language='zh', creator='合成作者', provenance='fixture', bodyHashes=[])
        record.write_text(json.dumps(data))
        self.assertEqual('REVIEW', handle('inspect', self.request)['status'])
        data['bodyHashes'] = [epub.digest(f'独立正文{index}') for index in range(3)]
        record.write_text(json.dumps(data))
        result = handle('inspect', self.request)
        self.assertEqual('READY', result['status'])
        self.assertEqual(3, len(result['details']['changes']))
        self.assertNotIn('合成作者', json.dumps(handle('detail', {'taskId': 'task'}), ensure_ascii=False))

    def test_refresh_receipt_and_recovery(self):
        book(self.file)
        self.assertEqual('READY', handle('inspect', self.request)['status'])
        self.assertEqual('PUBLISHED', handle('publish', self.request)['status'])
        record, = (self.folder / '.inspection').glob('*.json')
        state = json.loads(record.read_text())
        record.write_text(json.dumps(dict(state, status='READY')))
        detail = handle('detail', {'taskId': 'task'})
        self.assertEqual('PUBLISHED', detail['items'][0]['status'])
        self.assertNotIn(str(self.root), str(detail))
        with patch.object(shelf, 'publish', side_effect=AssertionError()):
            self.assertEqual('PUBLISHED', handle('refresh', self.request)['status'])
            with patch.dict(os.environ, BOOKS_GRIMMORY_LIBRARY_ID='7', BOOKS_GRIMMORY_LIBRARY_ROOT='/novels'), \
                 patch.object(shelf.refresh, 'confirm', return_value=True):
                self.assertEqual('DONE', handle('refresh', self.request)['status'])
        self.assertEqual(1, len(list((self.root / 'NOVEL').rglob('*.epub'))))

    def test_no_overwrite_or_unsafe_upgrade(self):
        book(self.file)
        existing = self.root / 'NOVEL' / 'existing.epub'
        book(existing, (2, 3, 4))
        original = existing.read_bytes()
        # 小说 replaceExisting=False 严守不覆盖底线
        self.assertEqual('READY', handle('inspect', self.request)['status'])
        rejected = handle('publish', self.request)
        self.assertEqual('REVIEW', rejected['status'])
        self.assertIn('未覆盖', rejected['message'])
        self.assertEqual(original, existing.read_bytes())

        # 小说 replaceExisting=True 原子替换书库已有同书 EPUB
        replace_item = 'nov_' + 'b' * 32
        replace_file = self.folder / (replace_item + '.epub')
        book(replace_file, (1, 2, 3))
        new_bytes = replace_file.read_bytes()
        replace_request = dict(self.request, replaceExisting=True, itemId=replace_item, artifactId=replace_file.name)
        self.assertEqual('READY', handle('inspect', replace_request)['status'])
        replaced = handle('publish', replace_request)
        self.assertEqual('PUBLISHED', replaced['status'])
        self.assertEqual(new_bytes, existing.read_bytes())
        self.assertEqual([], list((self.root / 'NOVEL').rglob('*.part')))

        # 漫画 replaceExisting=True 仍拒绝覆盖升级
        manga_request = dict(self.request, source='KXO', replaceExisting=True,
                             itemId='KXO:1:1001', artifactId='KXO-1-1001.epub')
        book(self.folder / manga_request['artifactId'], image=True)
        self.assertEqual('READY', handle('inspect', manga_request)['status'])
        manga_result = handle('publish', manga_request)
        self.assertEqual('REVIEW', manga_result['status'])
        self.assertIn('进度', manga_result['message'])

    def test_reject_tampering_broken_links_and_traversal(self):
        book(self.file, broken=True)
        self.assertEqual('REVIEW', handle('inspect', self.request)['status'])
        book(self.file)
        self.assertEqual('READY', handle('inspect', self.request)['status'])
        self.file.write_bytes(b'changed')
        self.assertEqual('FAILED', handle('publish', self.request)['status'])
        self.assertEqual('FAILED', handle('inspect', dict(self.request, taskId='..'))['status'])
        self.assertEqual('FAILED', handle('inspect', dict(self.request, artifactId='../file.epub'))['status'])
        with zipfile.ZipFile(self.file, 'w') as archive:
            archive.writestr('../payload', b'blocked')
        self.assertEqual('FAILED', handle('inspect', self.request)['status'])
        self.assertRaises(ValueError, handle, 'execute', {})
        with patch.dict(os.environ, {}, clear=True):
            self.assertFalse(handle('status', {})['available'])

    def test_manga_and_novel_are_isolated(self):
        self.assertTrue(handle('status', {})['available'])
        request = dict(self.request, source='KXO', itemId='KXO:1:1001', artifactId='KXO-1-1001.epub')
        book(self.folder / request['artifactId'], image=True)
        self.assertEqual('READY', handle('inspect', request)['status'])
        self.assertEqual('PUBLISHED', handle('publish', request)['status'])
        self.assertEqual([], list((self.root / 'NOVEL').rglob('*.epub')))
        other = dict(request, itemId='KXO:1:1002', artifactId='KXO-1-1002.epub')
        book(self.folder / other['artifactId'], image=True)
        self.assertEqual('REVIEW', handle('inspect', other)['status'])
        self.assertEqual('REVIEW', handle('publish', other)['status'])

    def test_decorated_novel_passes_and_image_only_majority_rejected(self):
        # 每章含正文和装饰图 <img> 的精排小说应识别为 novels 并通过验书
        book(self.file, numbers=(1, 2, 3), decorated=True)
        passed = handle('inspect', self.request)
        self.assertEqual('READY', passed['status'])
        self.assertIn('小说库', str(passed['details']['checks']))
        self.assertEqual('PUBLISHED', handle('publish', self.request)['status'])
        self.assertEqual(1, len(list((self.root / 'NOVEL').rglob('*.epub'))))

        # 纯图无正文页面占比过半（即使仍有 >=2 章节含正文）应被拒绝进入 novels
        mixed_item = 'nov_' + 'c' * 32
        mixed_file = self.folder / (mixed_item + '.epub')
        book(mixed_file, numbers=(1, 2, 3, 4, 5), identified=False, image_only_indices=(0, 1, 2))
        mixed_request = dict(self.request, itemId=mixed_item, artifactId=mixed_file.name)
        rejected = handle('inspect', mixed_request)
        self.assertEqual('REVIEW', rejected['status'])
        self.assertIn('无法确认书库类型', str(rejected['details']['issues']))

    def test_shared_template_identifier_does_not_collide_or_overwrite(self):
        shared_uuid = 'a3c85622-8363-4481-8734-620bc2811080'
        existing = self.root / 'NOVEL' / 'existing.epub'
        book(existing, (2, 3, 4), title='灵境行者', identifier=shared_uuid)
        original = existing.read_bytes()

        # replaceExisting=False：不同书名复用同一模板 UUID 不误报冲突
        book(self.file, (1, 2, 3), title='全职高手', identifier=shared_uuid)
        self.assertEqual('READY', handle('inspect', self.request)['status'])
        self.assertEqual('PUBLISHED', handle('publish', self.request)['status'])
        self.assertEqual(original, existing.read_bytes())
        self.assertEqual(2, len(list((self.root / 'NOVEL').rglob('*.epub'))))

        # replaceExisting=True：不同书名复用同一模板 UUID 不误覆盖已有小说
        other_item = 'nov_' + 'd' * 32
        other_file = self.folder / (other_item + '.epub')
        book(other_file, (4, 5, 6), title='诡秘之主', identifier=shared_uuid)
        replace_request = dict(self.request, replaceExisting=True, itemId=other_item, artifactId=other_file.name)
        self.assertEqual('READY', handle('inspect', replace_request)['status'])
        self.assertEqual('PUBLISHED', handle('publish', replace_request)['status'])
        self.assertEqual(original, existing.read_bytes())
        self.assertEqual(3, len(list((self.root / 'NOVEL').rglob('*.epub'))))
        self.assertEqual([], list((self.root / 'NOVEL').rglob('*.part')))

    def test_chapter_jumps_pass_as_soft_warnings_while_hard_blocks_remain(self):
        # 连载长篇网文常见章节/目录跳号应放行入库，并在 checks 中保留清晰跳号提示
        book(self.file, numbers=(1759, 1760, 1762, 1833, 1835, 1875, 1877), title='凡人修仙传', identifier='')
        passed = handle('inspect', self.request)
        self.assertEqual('READY', passed['status'])
        self.assertEqual([], passed['details']['issues'])
        checks_text = str(passed['details']['checks'])
        self.assertIn('1760 → 1762', checks_text)
        self.assertIn('1833 → 1835', checks_text)
        self.assertIn('1875 → 1877', checks_text)
        self.assertIn('版本标识', checks_text)
        self.assertEqual('PUBLISHED', handle('publish', self.request)['status'])

        # 缺少书名仍严格拦截为 REVIEW
        no_title_item = 'nov_' + 'e' * 32
        no_title_file = self.folder / (no_title_item + '.epub')
        book(no_title_file, missing=True)
        no_title = handle('inspect', dict(self.request, itemId=no_title_item, artifactId=no_title_file.name))
        self.assertEqual('REVIEW', no_title['status'])
        self.assertIn('缺少书名，无法入库', str(no_title['details']['issues']))

        # 目录完全失效仍严格拦截为 REVIEW
        no_toc_item = 'nov_' + 'f' * 32
        no_toc_file = self.folder / (no_toc_item + '.epub')
        book(no_toc_file, broken=True)
        no_toc = handle('inspect', dict(self.request, itemId=no_toc_item, artifactId=no_toc_file.name))
        self.assertEqual('REVIEW', no_toc['status'])
        self.assertIn('目录没有有效跳转', str(no_toc['details']['issues']))

        # 真正损坏的 EPUB 仍严格拦截为 FAILED
        corrupt_item = 'nov_' + '0' * 32
        corrupt_file = self.folder / (corrupt_item + '.epub')
        corrupt_file.write_bytes(b'not-a-zip')
        corrupt = handle('inspect', dict(self.request, itemId=corrupt_item, artifactId=corrupt_file.name))
        self.assertEqual('FAILED', corrupt['status'])

    def test_manga_publishes_lossless_cbz_in_chinese_dir_and_refreshes_via_suwayomi(self):
        auth_dir = self.root / 'AUTH'
        auth_dir.mkdir()
        (auth_dir / 'suwayomi.json').write_text(json.dumps({'username': 'admin', 'password': 'secret'}))
        req1 = dict(self.request, source='KXO', itemId='KXO:1:1001', artifactId='KXO-1-1001.epub')
        book(self.folder / req1['artifactId'], image=True, title='葬送的芙莉莲 第 1 卷')
        self.assertEqual('READY', handle('inspect', req1)['status'])
        self.assertEqual('PUBLISHED', handle('publish', req1)['status'])

        cbz_path = self.root / 'MANGA' / '葬送的芙莉莲' / '卷01.cbz'
        self.assertTrue(cbz_path.is_file())
        self.assertTrue((self.root / 'MANGA' / '葬送的芙莉莲' / 'cover.jpg').is_file())
        with zipfile.ZipFile(cbz_path) as archive:
            meta = json.loads(archive.read('kxo-meta.json').decode('utf-8'))
            self.assertEqual(meta['seriesId'], '1')
            self.assertEqual(meta['volumeId'], '1001')
            self.assertEqual(meta['pageCount'], 3)

        # Refresh invokes Suwayomi Local source directly without Komga env vars
        seen_states = []
        with patch.dict(os.environ, BOOKS_AUTH_ROOT=str(auth_dir)), \
             patch('integrations.books.inspection.suwayomi.confirm_local',
                   side_effect=lambda st: (seen_states.append((st['seriesFolder'], st['chapterName'])), True)[1]):
            refreshed = handle('refresh', req1)
        self.assertEqual('DONE', refreshed['status'])
        self.assertEqual(seen_states, [('葬送的芙莉莲', '卷01')])

    def test_novel_readable_chinese_dir_sanitizes_traversal_and_replaces_legacy_hash(self):
        # Traversal characters in title are stripped safely
        book(self.file, (1, 2, 3), title='../../全职/高手\\第1部')
        self.assertEqual('READY', handle('inspect', self.request)['status'])
        self.assertEqual('PUBLISHED', handle('publish', self.request)['status'])
        novel_files = list((self.root / 'NOVEL').rglob('*.epub'))
        self.assertEqual(len(novel_files), 1)
        self.assertEqual(novel_files[0].parent.name, '全职 高手 第1部')
        self.assertEqual(novel_files[0].name, '全职 高手 第1部.epub')
        self.assertTrue(novel_files[0].resolve().is_relative_to(self.root / 'NOVEL'))

        # Existing novel in legacy 64-char hash folder is still matched and replaced in-place
        legacy_dir = self.root / 'NOVEL' / epub.digest('凡人修仙传')
        legacy_dir.mkdir()
        legacy_epub = legacy_dir / (epub.digest('凡人修仙传') + '.epub')
        book(legacy_epub, (1, 2, 3), title='凡人修仙传')

        rep_item = 'nov_' + '1' * 32
        rep_file = self.folder / (rep_item + '.epub')
        book(rep_file, (1, 2, 3, 4), title='凡人修仙传')
        new_bytes = rep_file.read_bytes()
        rep_req = dict(self.request, replaceExisting=True, itemId=rep_item, artifactId=rep_file.name)
        self.assertEqual('READY', handle('inspect', rep_req)['status'])
        self.assertEqual('PUBLISHED', handle('publish', rep_req)['status'])
        self.assertEqual(legacy_epub.read_bytes(), new_bytes)
