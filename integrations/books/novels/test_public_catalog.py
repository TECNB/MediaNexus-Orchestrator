import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from .. import worker
from . import public_catalog as catalog


def detail(nid):
    return dict(nid=nid, name='星河', authors=[dict(name='作者')],
                volumes=[dict(name='第一卷'), dict(name='第一卷')])


class PublicCatalogTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        settings = patch.dict(os.environ, BOOKS_READ_ONLY='true', BOOKS_STAGING_ROOT=str(self.root))
        settings.start()
        self.addCleanup(settings.stop)

    def search(self, query):
        return worker.execute('novels', 'search', dict(source='LIGHT_NOVEL', query=query))

    def test_number_uses_only_fixed_json_detail(self):
        with patch.object(catalog.http.client, 'HTTPSConnection') as connect:
            connection = connect.return_value
            response = connection.getresponse.return_value.__enter__.return_value
            response.status = 200
            response.headers.get_content_type.return_value = 'application/json'
            response.read.return_value = json.dumps(dict(ok=True, data=detail(3897))).encode()
            result = self.search('3897')
            self.assertTrue(result['available'])
            self.assertEqual(2, len(result['books'][0]['editions']))
            self.assertFalse(result['books'][0]['editions'][0]['itemId'].startswith('nov_'))
            connect.assert_called_once()
            self.assertEqual(('lnovel.animes.garden',), connect.call_args.args)
            self.assertLessEqual(connect.call_args.kwargs['timeout'], 10)
            self.assertEqual(('GET', '/api/bili/novel/3897'), connection.request.call_args.args)
            response.status = 302
            self.assertFalse(self.search('3897')['available'])
            self.assertEqual(2, connect.call_count)

    def test_parallel_rankings_and_detail_failures_are_partial(self):
        barrier = threading.Barrier(3, timeout=1)
        release = threading.Event()
        self.addCleanup(release.set)

        def fetch(key, deadline):
            if key in catalog.RANKINGS:
                barrier.wait()
                if key == 'weekvisit':
                    release.wait(2)
                    raise TimeoutError
                return dict(novels=[dict(nid=2, name='星河'), dict(nid=3, name='星河')])
            if key == '3':
                raise TimeoutError
            return detail(key)

        with patch.object(catalog, 'fetch', side_effect=fetch) as calls, patch.object(catalog, 'RANK_SECONDS', 0.25):
            result = self.search('星河')
        self.assertTrue(result['available'])
        self.assertEqual(1, len(result['books']))
        self.assertIn('周访问榜暂不可用', result['message'])
        self.assertIn('部分作品', result['message'])
        self.assertCountEqual(['weekvisit', 'monthvisit', 'weekvote', '2', '3'], [call.args[0] for call in calls.call_args_list])

    def test_total_deadline_caps_slow_details(self):
        release = threading.Event()
        self.addCleanup(release.set)

        def fetch(key, deadline):
            if key in catalog.RANKINGS:
                return [dict(nid=index, name='星河') for index in range(1, 9)]
            release.wait(2)
            raise TimeoutError

        start = time.monotonic()
        with patch.object(catalog, 'fetch', side_effect=fetch) as calls, patch.object(catalog, 'TOTAL_SECONDS', 0.25):
            result = self.search('星河')
        self.assertLess(time.monotonic() - start, 1.5)
        self.assertFalse(result['available'])
        self.assertIn('未能核实分卷', result['message'])
        self.assertEqual(8, calls.call_count)

    def test_unavailable_is_not_empty_and_status_is_scoped(self):
        with patch.object(catalog, 'fetch', side_effect=TimeoutError):
            self.assertFalse(self.search('星河')['available'])
            self.assertFalse(self.search('3897')['available'])
            self.assertFalse(worker.execute('novels', 'status', {'source': 'LIGHT_NOVEL'})['available'])
        with patch.object(catalog, 'fetch', return_value=[dict(nid=12, name='星河')]):
            self.assertTrue(self.search('其他')['available'])
            self.assertEqual([], self.search('其他')['books'])
            self.assertEqual({'available': True, 'partial': False}, worker.execute('novels', 'status', {'source': 'LIGHT_NOVEL'}))

    def test_denies_other_sources_actions_and_paths_before_network(self):
        with patch.object(catalog, 'fetch') as fetch:
            for source in ('ZLIBRARY', 'KXO', 'QUARK', 'unknown'):
                with self.assertRaises(ValueError):
                    worker.execute('novels', 'search', dict(source=source, query='星河'))
            for action in ('cover', 'validate', 'download', 'receipt', 'publish', 'unknown'):
                with self.assertRaises(ValueError):
                    worker.execute('novels', action, dict(source='LIGHT_NOVEL'))
            for module, action in [('manga', 'search'), ('quark', 'download'), ('inspection', 'publish')]:
                with self.assertRaises(ValueError):
                    worker.execute(module, action, dict(source='LIGHT_NOVEL'))
            for query in ('../other', 'https://example.invalid', '\\path', ' ', 'a' * 101):
                with self.assertRaises(ValueError):
                    self.search(query)
            with self.assertRaises(ValueError):
                worker.execute('novels', 'search', dict(source='LIGHT_NOVEL', query='星河', url='other'))
            fetch.assert_not_called()
        self.assertEqual([], list(self.root.iterdir()))

    def test_image_slice_without_browser_or_site_packages(self):
        base = Path(__file__).resolve().parents[1]
        image = self.root / 'integrations/books'
        (image / 'novels').mkdir(parents=True)
        recipe = (base / 'Dockerfile').read_text().splitlines()
        self.assertIn('!novels/public_catalog.py', (base / '.dockerignore').read_text().splitlines())
        self.assertIn('COPY novels/public_catalog.py integrations/books/novels/', recipe)
        for name in ('worker.py', 'novels/public_catalog.py'):
            shutil.copyfile(base / name, image / name)
        subprocess.run([sys.executable, '-I', '-S', '-B', '-c', '''
import sys, os, importlib.util
sys.path.insert(0, os.getcwd())
from integrations.books import worker
from integrations.books.novels import public_catalog
assert importlib.util.find_spec('playwright') is None
public_catalog.fetch = lambda key, deadline: dict(name='星河', volumes=[dict(name='第一卷')])
result = worker.execute('novels', 'search', dict(source='LIGHT_NOVEL', query='3897'))
assert result['available'] and result['books'][0]['title'] == '星河'
assert 'integrations.books.novels.browser' not in sys.modules
'''], cwd=self.root, check=True, timeout=5)
