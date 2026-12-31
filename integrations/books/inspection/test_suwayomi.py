import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from . import suwayomi


class FakeLocalSuwayomi:
    def __init__(self, *, in_library=False, categories=None, chapter_name='卷01', page_count=180,
                 category_nodes=None, image_ok=True, page2=False, pages=None):
        self.in_library = in_library
        self.categories = list(categories or [])
        self.chapter_name = chapter_name
        self.page_count = page_count
        self.category_nodes = list(category_nodes if category_nodes is not None else [
            {'id': 0, 'name': 'Default'},
            {'id': 1, 'name': '高清本地'},
        ])
        self.image_ok = image_ok
        self.page2 = page2
        self.pages = ['/api/v1/manga/77/chapter/901/page/0'] if pages is None else list(pages)
        self.queries = []
        self.image_paths = []

    def graphql(self, query):
        self.queries.append(query)
        if 'fetchSourceManga' in query:
            if self.page2 and 'page:1' in query:
                return {'fetchSourceManga': {'hasNextPage': True, 'mangas': [
                    {'id': 10, 'title': '其他漫画', 'sourceId': '0', 'inLibrary': True, 'categories': {'nodes': []}},
                ]}}
            return {'fetchSourceManga': {'hasNextPage': False, 'mangas': [
                {
                    'id': 77,
                    'title': '葬送的芙莉莲',
                    'sourceId': '0',
                    'inLibrary': self.in_library,
                    'categories': {'nodes': list(self.categories)},
                },
            ]}}
        if 'fetchChapters' in query:
            chapters = [{'id': 901, 'name': self.chapter_name, 'pageCount': self.page_count}] if self.chapter_name else []
            return {'fetchChapters': {'chapters': chapters}}
        if '{ categories' in query:
            return {'categories': {'nodes': list(self.category_nodes)}}
        if 'updateManga(' in query:
            self.in_library = True
            return {'updateManga': {'manga': {'id': 77, 'inLibrary': True}}}
        if 'updateMangaCategories(' in query:
            self.categories = [self.category_nodes[-1]]
            return {'updateMangaCategories': {'manga': {'id': 77, 'categories': {'nodes': list(self.categories)}}}}
        if 'fetchChapterPages' in query:
            return {'fetchChapterPages': {'pages': list(self.pages)}}
        raise AssertionError(f'unexpected query: {query}')

    def get_image(self, path):
        self.image_paths.append(path)
        return self.image_ok


class SuwayomiLocalTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.refresh_root = Path(self.temp.name).resolve() / 'refresh'
        self.refresh_root.mkdir()
        self.env = patch.dict(os.environ, BOOKS_REFRESH_ROOT=str(self.refresh_root), clear=True)
        self.env.start()

    def tearDown(self):
        self.env.stop()
        self.temp.cleanup()

    def test_confirms_local_manga_across_pages_categorizes_and_checks_page_1(self):
        fake = FakeLocalSuwayomi(in_library=False, page2=True)
        ok = suwayomi.confirm_local({'seriesFolder': '葬送的芙莉莲', 'chapterName': '卷01'}, client=fake)
        self.assertTrue(ok)
        self.assertTrue(fake.in_library)
        self.assertEqual(fake.categories, [{'id': 1, 'name': '高清本地'}])
        self.assertEqual(fake.image_paths, ['/api/v1/manga/77/chapter/901/page/0'])

    def test_supports_pre_migration_komga_prefixed_category_name(self):
        legacy_cat = {'id': 3, 'name': '高清本地 (Komga)'}
        fake = FakeLocalSuwayomi(in_library=True, categories=[legacy_cat],
                                 category_nodes=[{'id': 0, 'name': 'Default'}, legacy_cat])
        ok = suwayomi.confirm_local({'seriesFolder': '葬送的芙莉莲', 'chapterName': '卷01'}, client=fake)
        self.assertTrue(ok)
        self.assertFalse(any('updateManga' in q for q in fake.queries))

    def test_confirms_when_fetch_chapters_reports_negative_page_count(self):
        fake = FakeLocalSuwayomi(in_library=True, categories=[{'id': 1, 'name': '高清本地'}], page_count=-1)
        ok = suwayomi.confirm_local({'seriesFolder': '葬送的芙莉莲', 'chapterName': '卷01'}, client=fake)
        self.assertTrue(ok)
        self.assertEqual(fake.image_paths, ['/api/v1/manga/77/chapter/901/page/0'])

    def test_returns_false_when_chapter_pages_empty_or_image_unreadable(self):
        empty = FakeLocalSuwayomi(pages=[])
        self.assertFalse(suwayomi.confirm_local({'seriesFolder': '葬送的芙莉莲', 'chapterName': '卷01'}, client=empty))

        bad_img = FakeLocalSuwayomi(image_ok=False)
        self.assertFalse(suwayomi.confirm_local({'seriesFolder': '葬送的芙莉莲', 'chapterName': '卷01'}, client=bad_img))

    def test_missing_local_category_raises_conflict(self):
        fake = FakeLocalSuwayomi(category_nodes=[{'id': 0, 'name': 'Default'}, {'id': 2, 'name': '在线追更'}])
        with self.assertRaises(suwayomi.Conflict):
            suwayomi.confirm_local({'seriesFolder': '葬送的芙莉莲', 'chapterName': '卷01'}, client=fake)


if __name__ == '__main__':
    unittest.main()
