import base64
import struct
import time
import unittest
from unittest.mock import patch

from .. import worker
from . import online


def make_png(width, height):
    ihdr_data = struct.pack('>IIBBBBB', width, height, 8, 2, 0, 0, 0)
    ihdr = struct.pack('>I', len(ihdr_data)) + b'IHDR' + ihdr_data + b'\x00\x00\x00\x00'
    iend = struct.pack('>I', 0) + b'IEND\xaeB`\x82'
    return b'\x89PNG\r\n\x1a\n' + ihdr + iend


def make_jpeg(width, height):
    # Minimal valid JPEG with APP0 + SOF0 + EOI
    app0 = b'\xff\xe0\x00\x04\x00\x00'
    sof0_body = struct.pack('>BHHB', 8, height, width, 3) + b'\x01\x11\x00\x02\x11\x00\x03\x11\x00'
    sof0 = b'\xff\xc0' + struct.pack('>H', len(sof0_body) + 2) + sof0_body
    return b'\xff\xd8' + app0 + sof0 + b'\xff\xd9'


def make_webp_vp8(width, height):
    chunk_payload = b'\x00\x00\x00' + b'\x9d\x01\x2a' + struct.pack('<HH', width, height) + b'\x00\x00'
    riff_body = b'WEBP' + b'VP8 ' + struct.pack('<I', len(chunk_payload)) + chunk_payload
    return b'RIFF' + struct.pack('<I', len(riff_body)) + riff_body


def make_webp_vp8l(width, height):
    bits = ((width - 1) & 0x3FFF) | (((height - 1) & 0x3FFF) << 14)
    chunk_payload = b'\x2f' + struct.pack('<I', bits) + b'\x00\x00\x00'
    riff_body = b'WEBP' + b'VP8L' + struct.pack('<I', len(chunk_payload)) + chunk_payload
    return b'RIFF' + struct.pack('<I', len(riff_body)) + riff_body


def make_webp_vp8x(width, height):
    w_bytes = (width - 1).to_bytes(3, 'little')
    h_bytes = (height - 1).to_bytes(3, 'little')
    chunk_payload = b'\x00\x00\x00\x00' + w_bytes + h_bytes
    riff_body = b'WEBP' + b'VP8X' + struct.pack('<I', len(chunk_payload)) + chunk_payload
    return b'RIFF' + struct.pack('<I', len(riff_body)) + riff_body


class FakeSuwayomiClient:
    def __init__(self, graphql_handler=None, bytes_handler=None):
        self.graphql_handler = graphql_handler
        self.bytes_handler = bytes_handler
        self.queries = []
        self.byte_paths = []

    def graphql(self, query, timeout=6.0):
        self.queries.append((query, timeout))
        return self.graphql_handler(query, timeout)

    def get_bytes(self, path, max_bytes, timeout=6.0):
        self.byte_paths.append((path, max_bytes, timeout))
        return self.bytes_handler(path, max_bytes, timeout)


class OnlineMangaTest(unittest.TestCase):
    def test_list_sources_filters_local_and_komga(self):
        client = FakeSuwayomiClient(lambda q, t: {
            'sources': {
                'nodes': [
                    {'id': '0', 'name': 'Local source', 'lang': 'localsourcelang', 'displayName': 'Local source'},
                    {'id': '4508733312114627536', 'name': 'Komga', 'lang': 'all', 'displayName': 'Komga (ALL)'},
                    {'id': '99', 'name': 'Komga Backup', 'lang': 'zh', 'displayName': 'Komga Backup'},
                    {'id': '101', 'name': 'Komiic', 'lang': 'zh', 'displayName': 'Komiic (ZH)'},
                    {'id': '102', 'name': '拷貝漫畫', 'lang': 'zh', 'displayName': '拷貝漫畫 (ZH)'},
                ]
            }
        })
        result = online.list_sources(client)
        self.assertEqual([s['id'] for s in result['sources']], ['101', '102'])
        self.assertEqual(result['sources'][0]['displayName'], 'Komiic (ZH)')

    def test_search_concurrent_handles_errors_and_timeouts_without_blocking(self):
        def gql(query, timeout):
            if 'sources' in query:
                return {
                    'sources': {
                        'nodes': [
                            {'id': '101', 'name': 'Komiic', 'lang': 'zh', 'displayName': 'Komiic (ZH)'},
                            {'id': '102', 'name': '包子漫画', 'lang': 'zh', 'displayName': '包子漫画 (ZH)'},
                            {'id': '103', 'name': '慢源', 'lang': 'zh', 'displayName': '慢源 (ZH)'},
                        ]
                    }
                }
            if '"101"' in query:
                return {
                    'fetchSourceManga': {
                        'mangas': [
                            {
                                'id': 501,
                                'sourceId': '101',
                                'title': '异人之下',
                                'thumbnailUrl': '/api/v1/manga/501/thumbnail?fetchedAt=1',
                                'inLibrary': True,
                                'categories': {'nodes': [{'id': 2, 'name': '在线追更'}]},
                            }
                        ]
                    }
                }
            if '"102"' in query:
                raise RuntimeError('upstream 502')
            if '"103"' in query:
                time.sleep(0.4)
                return {'fetchSourceManga': {'mangas': []}}
            raise AssertionError(query)

        client = FakeSuwayomiClient(gql)
        result = online.search_online(client, '异人之下', per_source_timeout=0.5, total_timeout=0.15)
        self.assertEqual(len(result['items']), 1)
        self.assertEqual(result['items'][0], {
            'mangaId': 501,
            'sourceId': '101',
            'sourceName': 'Komiic (ZH)',
            'title': '异人之下',
            'hasCover': True,
            'inLibrary': True,
            'categories': ['在线追更'],
        })
        warning_ids = {w['sourceId'] for w in result['warnings']}
        self.assertEqual(warning_ids, {'102', '103'})

    def test_fetch_cover_blocks_ssrf_and_validates_image_magic(self):
        # Reject external URL
        bad_client = FakeSuwayomiClient(lambda q, t: {'manga': {'id': 1, 'thumbnailUrl': 'http://169.254.169.254/latest'}})
        with self.assertRaises(ValueError):
            online.fetch_cover(bad_client, 1)

        # Reject path traversal
        traversal_client = FakeSuwayomiClient(lambda q, t: {'manga': {'id': 1, 'thumbnailUrl': '/api/v1/manga/1/../secret'}})
        with self.assertRaises(ValueError):
            online.fetch_cover(traversal_client, 1)

        # Reject non-image bytes
        non_img_client = FakeSuwayomiClient(
            lambda q, t: {'manga': {'id': 1, 'thumbnailUrl': '/api/v1/manga/1/thumbnail'}},
            lambda p, m, t: b'<html>not an image</html>',
        )
        with self.assertRaises(ValueError):
            online.fetch_cover(non_img_client, 1)

        # Accept valid JPEG
        jpeg_bytes = make_jpeg(600, 800)
        ok_client = FakeSuwayomiClient(
            lambda q, t: {'manga': {'id': 1, 'thumbnailUrl': '/api/v1/manga/1/thumbnail?fetchedAt=123'}},
            lambda p, m, t: jpeg_bytes,
        )
        cover = online.fetch_cover(ok_client, 1)
        self.assertEqual(cover['contentType'], 'image/jpeg')
        self.assertEqual(base64.b64decode(cover['base64']), jpeg_bytes)

    def test_parse_image_dimensions_jpeg_png_webp(self):
        self.assertEqual(online.parse_image_dimensions(make_jpeg(1080, 1536)), (1080, 1536, 'JPEG'))
        self.assertEqual(online.parse_image_dimensions(make_png(1200, 1800)), (1200, 1800, 'PNG'))
        self.assertEqual(online.parse_image_dimensions(make_webp_vp8(900, 1400)), (900, 1400, 'WEBP'))
        self.assertEqual(online.parse_image_dimensions(make_webp_vp8l(1024, 1600)), (1024, 1600, 'WEBP'))
        self.assertEqual(online.parse_image_dimensions(make_webp_vp8x(1440, 2160)), (1440, 2160, 'WEBP'))
        self.assertIsNone(online.parse_image_dimensions(b'not-an-image-at-all'))

    def test_inspect_online_extracts_quality_and_degrades_gracefully(self):
        sample_jpeg = make_jpeg(1080, 1536)

        def gql_ok(query, timeout):
            if 'fetchManga' in query:
                return {'fetchManga': {'manga': {
                    'id': 88, 'title': '异人之下', 'author': '米二', 'status': 'ONGOING',
                    'inLibrary': False, 'categories': {'nodes': []},
                }}}
            if 'fetchChapters' in query:
                return {'fetchChapters': {'chapters': [
                    {'id': 10, 'name': '第1话', 'chapterNumber': 1, 'pageCount': 12},
                    {'id': 20, 'name': '第700话', 'chapterNumber': 700, 'pageCount': 18},
                ]}}
            if 'fetchChapterPages' in query:
                self.assertIn('chapterId:20', query)
                return {'fetchChapterPages': {'pages': [
                    '/api/v1/manga/88/chapter/20/page/0',
                    '/api/v1/manga/88/chapter/20/page/1',
                ]}}
            raise AssertionError(query)

        ok_client = FakeSuwayomiClient(gql_ok, lambda p, m, t: sample_jpeg)
        info = online.inspect_online(ok_client, 88)
        self.assertEqual(info['author'], '米二')
        self.assertEqual(info['chapterCount'], 2)
        self.assertEqual(info['latestChapter'], '第700话')
        self.assertTrue(info['qualityAvailable'])
        self.assertEqual(info['sampleWidth'], 1080)
        self.assertEqual(info['sampleHeight'], 1536)
        self.assertEqual(info['sampleBytes'], len(sample_jpeg))
        self.assertEqual(info['sampleFormat'], 'JPEG')
        self.assertEqual(ok_client.byte_paths[0][0], '/api/v1/manga/88/chapter/20/page/1')

        # Degrade gracefully when fetchChapterPages fails/times out
        def gql_fail_pages(query, timeout):
            if 'fetchChapterPages' in query:
                raise TimeoutError('slow upstream')
            return gql_ok(query, timeout)

        degraded_client = FakeSuwayomiClient(gql_fail_pages)
        degraded = online.inspect_online(degraded_client, 88)
        self.assertEqual(degraded['chapterCount'], 2)
        self.assertEqual(degraded['latestChapter'], '第700话')
        self.assertFalse(degraded['qualityAvailable'])
        self.assertIsNone(degraded['sampleWidth'])
        self.assertEqual(degraded['qualityNote'], online.QUALITY_FALLBACK_NOTE)

    def test_subscribe_dynamically_resolves_online_category_and_unsubscribes(self):
        def gql(query, timeout):
            if '{ categories' in query:
                return {'categories': {'nodes': [
                    {'id': 1, 'name': '高清本地 (Komga)'},
                    {'id': 7, 'name': '在线追更'},
                ]}}
            if 'updateManga(input:{id:88,patch:{inLibrary:true}})' in query:
                return {'updateManga': {'manga': {'id': 88, 'inLibrary': True}}}
            if 'updateMangaCategories(input:{id:88,patch:{addToCategories:[7]}})' in query:
                return {'updateMangaCategories': {'manga': {
                    'id': 88, 'inLibrary': True,
                    'categories': {'nodes': [{'id': 7, 'name': '在线追更'}]},
                }}}
            if 'updateManga(input:{id:88,patch:{inLibrary:false}})' in query:
                return {'updateManga': {'manga': {
                    'id': 88, 'inLibrary': False,
                    'categories': {'nodes': []},
                }}}
            raise AssertionError(query)

        client = FakeSuwayomiClient(gql)
        sub = online.subscribe_online(client, 88, True)
        self.assertEqual(sub, {'mangaId': 88, 'inLibrary': True, 'categories': ['在线追更']})

        unsub = online.subscribe_online(client, 88, False)
        self.assertEqual(unsub, {'mangaId': 88, 'inLibrary': False, 'categories': []})

        # Missing category fails cleanly
        no_cat_client = FakeSuwayomiClient(lambda q, t: {'categories': {'nodes': [{'id': 1, 'name': '高清本地 (Komga)'}]}})
        with self.assertRaises(ValueError):
            online.subscribe_online(no_cat_client, 88, True)

    def test_worker_dispatches_online_actions(self):
        with patch.object(online, 'handle', return_value={'sources': []}) as mocked, \
             patch.object(worker, 'directory', return_value=None):
            result = worker.execute('manga', 'onlineSources', {})
        self.assertEqual(result, {'sources': []})
        mocked.assert_called_once_with('onlineSources', {})


if __name__ == '__main__':
    unittest.main()
