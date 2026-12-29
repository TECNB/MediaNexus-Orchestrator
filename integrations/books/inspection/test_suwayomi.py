import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from . import suwayomi


BOOK = {'id': 'book-1', 'seriesId': 'series-1', 'seriesTitle': '示例漫画'}
SERIES_URL = suwayomi.BASE + '/api/v1/series/series-1'
VOLUME_URL = suwayomi.BASE + '/api/v1/books/book-1'


class FakeSuwayomi:
    def __init__(self, *, in_library=False, categories=None, has_chapter=True, found_initially=True, extra_nodes=None):
        self.in_library = in_library
        self.categories = list(categories or [])
        self.has_chapter = has_chapter
        self.found = found_initially
        self.extra_nodes = list(extra_nodes or [])
        self.calls = []

    def __call__(self, path, query=None):
        self.calls.append((path, query))
        if path == '/api/v1/source/list':
            return [{'id': suwayomi.SOURCE, 'name': 'Komga', 'baseUrl': suwayomi.BASE}]
        if path.startswith('/api/v1/source/'):
            self.found = True
            return {'hasNextPage': False, 'mangaList': [{'id': 77, 'url': SERIES_URL}]}
        if path == '/api/v1/manga/77/chapters?onlineFetch=true':
            self.has_chapter = True
            return []
        if 'updateManga(' in (query or ''):
            self.in_library = True
            return {'updateManga': {'manga': {'id': 77}}}
        if 'updateMangaCategories(' in (query or ''):
            self.categories = [suwayomi.CATEGORY]
            return {'updateMangaCategories': {'manga': {'id': 77}}}
        if 'chapters(' in (query or ''):
            return {'chapters': {'nodes': [{'url': VOLUME_URL}] if self.has_chapter else []}}
        nodes = list(self.extra_nodes)
        if self.found:
            nodes.append({
                'id': 77, 'title': '示例漫画', 'url': SERIES_URL,
                'inLibrary': self.in_library, 'sourceId': suwayomi.SOURCE,
                'categories': {'nodes': list(self.categories)},
            })
        return {
            'categories': {'nodes': [{'id': 0, 'name': 'Default'}, suwayomi.CATEGORY]},
            'mangas': {'totalCount': len(nodes), 'nodes': nodes},
        }


class SuwayomiTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.refresh_root = Path(self.temp.name).resolve() / 'refresh'
        self.refresh_root.mkdir()
        self.env = patch.dict(os.environ, BOOKS_REFRESH_ROOT=str(self.refresh_root))
        self.env.start()

    def tearDown(self):
        self.env.stop()
        self.temp.cleanup()

    def test_auto_favorites_and_adds_to_komga_category_after_chapter_fetch(self):
        fake = FakeSuwayomi(in_library=False, has_chapter=False, found_initially=False)
        suwayomi.synchronize(BOOK, fake)
        self.assertTrue(fake.in_library)
        self.assertEqual(fake.categories, [suwayomi.CATEGORY])
        self.assertFalse((self.refresh_root / 'suwayomi-series-1.pending.json').exists())

    def test_already_favorited_and_categorized_is_idempotent(self):
        fake = FakeSuwayomi(in_library=True, categories=[suwayomi.CATEGORY], has_chapter=True)
        suwayomi.synchronize(BOOK, fake)
        mutations = [q for _, q in fake.calls if q and 'mutation' in q]
        self.assertEqual(mutations, [])

    def test_conflicting_in_library_series_without_category_raises_conflict(self):
        fake = FakeSuwayomi(in_library=True, categories=[{'id': 2, 'name': 'Other'}], has_chapter=True)
        with self.assertRaises(suwayomi.Conflict):
            suwayomi.synchronize(BOOK, fake)


if __name__ == '__main__':
    unittest.main()
