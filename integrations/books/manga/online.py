import base64
import concurrent.futures
import http.client
import json
import re
import time

from ..inspection import refresh
from ..inspection.epub import require


ONLINE_CATEGORY_NAME = '在线追更'
PER_SOURCE_TIMEOUT = 8.0
SEARCH_TOTAL_TIMEOUT = 10.0
INSPECT_STEP_TIMEOUT = 6.0
QUALITY_TOTAL_TIMEOUT = 4.0
MAX_COVER_BYTES = 1024 * 1024
MAX_SAMPLE_BYTES = 8 * 1024 * 1024
MAX_JSON_BYTES = 4 * 1024 * 1024
QUALITY_FALLBACK_NOTE = '暂未获取到清晰度信息，仍可直接订阅'

MANGA_ASSET_PATH = re.compile(
    r'/api/v1/manga/[1-9][0-9]{0,11}/[A-Za-z0-9_/-]{1,120}(?:\?[A-Za-z0-9_=&.%+-]{1,256})?'
)
SOURCE_ID_PATTERN = re.compile(r'[A-Za-z0-9_-]{1,64}')


def _is_valid_asset_path(path):
    return (
        isinstance(path, str)
        and path.startswith('/api/v1/manga/')
        and '..' not in path
        and '//' not in path
        and bool(MANGA_ASSET_PATH.fullmatch(path))
    )


def _category_names(node):
    categories = (node or {}).get('categories') or {}
    nodes = categories.get('nodes') or []
    return [str(item['name']) for item in nodes if isinstance(item, dict) and item.get('name')]


def detect_image_content_type(data):
    if not isinstance(data, (bytes, bytearray)) or len(data) < 12:
        return None
    if data.startswith(b'\xff\xd8\xff'):
        return 'image/jpeg'
    if data.startswith(b'\x89PNG\r\n\x1a\n'):
        return 'image/png'
    if data[:4] == b'RIFF' and data[8:12] == b'WEBP':
        return 'image/webp'
    return None


def parse_image_dimensions(data):
    """Pure-Python JPEG / PNG / WebP header parser returning (width, height, format) or None."""
    if not isinstance(data, (bytes, bytearray)) or len(data) < 12:
        return None

    # PNG: 8-byte signature + IHDR chunk
    if data.startswith(b'\x89PNG\r\n\x1a\n'):
        if len(data) >= 24 and data[12:16] == b'IHDR':
            width = int.from_bytes(data[16:20], 'big')
            height = int.from_bytes(data[20:24], 'big')
            if width > 0 and height > 0:
                return (width, height, 'PNG')
        return None

    # WebP: RIFF <size> WEBP <chunk>
    if data[:4] == b'RIFF' and data[8:12] == b'WEBP':
        if len(data) < 20:
            return None
        chunk = data[12:16]
        if chunk == b'VP8 ' and len(data) >= 30 and data[23:26] == b'\x9d\x01\x2a':
            width = int.from_bytes(data[26:28], 'little') & 0x3FFF
            height = int.from_bytes(data[28:30], 'little') & 0x3FFF
            if width > 0 and height > 0:
                return (width, height, 'WEBP')
        elif chunk == b'VP8L' and len(data) >= 25 and data[20] == 0x2F:
            bits = int.from_bytes(data[21:25], 'little')
            width = (bits & 0x3FFF) + 1
            height = ((bits >> 14) & 0x3FFF) + 1
            if width > 0 and height > 0:
                return (width, height, 'WEBP')
        elif chunk == b'VP8X' and len(data) >= 30:
            width = int.from_bytes(data[24:27], 'little') + 1
            height = int.from_bytes(data[27:30], 'little') + 1
            if width > 0 and height > 0:
                return (width, height, 'WEBP')
        return None

    # JPEG: scan SOF markers
    if data.startswith(b'\xff\xd8'):
        pos = 2
        length = len(data)
        sof_markers = {
            0xC0, 0xC1, 0xC2, 0xC3,
            0xC5, 0xC6, 0xC7,
            0xC9, 0xCA, 0xCB,
            0xCD, 0xCE, 0xCF,
        }
        while pos + 1 < length:
            if data[pos] != 0xFF:
                pos += 1
                continue
            while pos < length and data[pos] == 0xFF:
                pos += 1
            if pos >= length:
                break
            marker = data[pos]
            pos += 1
            if marker in (0xD8, 0xD9, 0xDA):
                if marker in (0xD9, 0xDA):
                    break
                continue
            if marker == 0x01 or (0xD0 <= marker <= 0xD7):
                continue
            if pos + 2 > length:
                break
            seg_len = int.from_bytes(data[pos:pos + 2], 'big')
            if seg_len < 2 or pos + seg_len > length:
                break
            if marker in sof_markers and seg_len >= 7:
                height = int.from_bytes(data[pos + 3:pos + 5], 'big')
                width = int.from_bytes(data[pos + 5:pos + 7], 'big')
                if width > 0 and height > 0:
                    return (width, height, 'JPEG')
                return None
            pos += seg_len
        return None

    return None


class SuwayomiOnlineClient:
    def __init__(self, address=None, auth_header=None, port=4567):
        self.address = address or refresh.service_address('SUWAYOMI', 'oracle-suwayomi')
        self.port = port
        if auth_header is None:
            account = refresh.read_auth('suwayomi.json')
            user, password = account['username'], account['password']
            require(user and password and ':' not in user and user.isprintable() and password.isprintable())
            encoded = base64.b64encode(f'{user}:{password}'.encode()).decode('ascii')
            auth_header = 'Basic ' + encoded
        self.auth_header = auth_header

    def graphql(self, query, timeout=6.0):
        headers = {
            'Authorization': self.auth_header,
            'Content-Type': 'application/json',
            'Accept': 'application/json',
        }
        body = json.dumps({'query': query}).encode()
        connection = http.client.HTTPConnection(self.address, self.port, timeout=timeout)
        try:
            connection.request('POST', '/api/graphql', headers=headers, body=body)
            response = connection.getresponse()
            require(response.status == 200)
            raw = response.read(MAX_JSON_BYTES + 1)
            require(len(raw) <= MAX_JSON_BYTES)
            payload = json.loads(raw)
        finally:
            connection.close()
        if payload.get('errors') or not payload.get('data'):
            raise RuntimeError('Suwayomi GraphQL 请求失败')
        return payload['data']

    def get_bytes(self, path, max_bytes, timeout=6.0):
        require(_is_valid_asset_path(path))
        headers = {
            'Authorization': self.auth_header,
            'Accept': 'image/*',
        }
        connection = http.client.HTTPConnection(self.address, self.port, timeout=timeout)
        try:
            connection.request('GET', path, headers=headers)
            response = connection.getresponse()
            require(response.status == 200)
            data = response.read(max_bytes + 1)
            require(0 < len(data) <= max_bytes)
            return data
        finally:
            connection.close()


def _is_online_source(node):
    if not isinstance(node, dict):
        return False
    source_id = str(node.get('id') or '').strip()
    name = str(node.get('name') or '').strip()
    display_name = str(node.get('displayName') or name).strip()
    if not source_id or source_id == '0':
        return False
    if name.lower() == 'local source' or name.lower().startswith('komga') or display_name.lower().startswith('komga'):
        return False
    return True


def list_sources(client):
    data = client.graphql('{ sources { nodes { id name lang displayName } } }', timeout=6.0)
    nodes = ((data.get('sources') or {}).get('nodes')) or []
    sources = []
    for node in nodes:
        if not _is_online_source(node):
            continue
        source_id = str(node['id']).strip()
        name = str(node.get('name') or '').strip()
        lang = str(node.get('lang') or '').strip()
        display_name = str(node.get('displayName') or name).strip()
        sources.append({
            'id': source_id,
            'name': name,
            'lang': lang,
            'displayName': display_name,
        })
    return {'sources': sources}


def search_online(client, query, source_ids=None, per_source_timeout=PER_SOURCE_TIMEOUT, total_timeout=SEARCH_TOTAL_TIMEOUT):
    require(isinstance(query, str))
    cleaned = query.strip()
    require(0 < len(cleaned) <= 80 and cleaned.isprintable())
    available = list_sources(client)['sources']
    if source_ids is not None:
        require(isinstance(source_ids, list) and 0 < len(source_ids) <= 20)
        require(all(isinstance(sid, str) and SOURCE_ID_PATTERN.fullmatch(sid) for sid in source_ids))
        allowed = set(source_ids)
        targets = [src for src in available if src['id'] in allowed]
    else:
        targets = available

    if not targets:
        return {'items': [], 'warnings': []}

    def _query_one(src):
        gql = (
            'mutation { fetchSourceManga(input:{source:%s,type:SEARCH,query:%s,page:1}) {'
            ' mangas { id sourceId title thumbnailUrl inLibrary categories { nodes { id name } } }'
            ' } }'
        ) % (json.dumps(src['id']), json.dumps(cleaned))
        data = client.graphql(gql, timeout=per_source_timeout)
        mangas = ((data.get('fetchSourceManga') or {}).get('mangas')) or []
        results = []
        for item in mangas:
            if not isinstance(item, dict):
                continue
            manga_id = item.get('id')
            if type(manga_id) is not int or manga_id <= 0:
                continue
            thumb = item.get('thumbnailUrl')
            results.append({
                'mangaId': manga_id,
                'sourceId': str(item.get('sourceId') or src['id']),
                'sourceName': src['displayName'],
                'title': str(item.get('title') or '').strip(),
                'hasCover': _is_valid_asset_path(thumb),
                'inLibrary': bool(item.get('inLibrary')),
                'categories': _category_names(item),
            })
        return results

    items = []
    warnings = []
    executor = concurrent.futures.ThreadPoolExecutor(max_workers=min(len(targets), 6))
    try:
        future_map = {executor.submit(_query_one, src): src for src in targets}
        done, not_done = concurrent.futures.wait(future_map.keys(), timeout=total_timeout)
        for src in targets:
            future = next(f for f, s in future_map.items() if s['id'] == src['id'])
            if future in not_done:
                future.cancel()
                warnings.append({
                    'sourceId': src['id'],
                    'sourceName': src['displayName'],
                    'message': f"{src['displayName']} 响应超时，已跳过",
                })
                continue
            try:
                items.extend(future.result())
            except Exception:
                warnings.append({
                    'sourceId': src['id'],
                    'sourceName': src['displayName'],
                    'message': f"{src['displayName']} 暂未响应，已跳过",
                })
    finally:
        executor.shutdown(wait=False, cancel_futures=True)

    return {'items': items, 'warnings': warnings}


def fetch_cover(client, manga_id):
    require(type(manga_id) is int and manga_id > 0)
    data = client.graphql('{ manga(id: %d) { id thumbnailUrl } }' % manga_id, timeout=6.0)
    manga = data.get('manga') or {}
    thumb = manga.get('thumbnailUrl')
    require(_is_valid_asset_path(thumb))
    raw = client.get_bytes(thumb, MAX_COVER_BYTES, timeout=6.0)
    content_type = detect_image_content_type(raw)
    require(content_type is not None)
    return {
        'base64': base64.b64encode(raw).decode('ascii'),
        'contentType': content_type,
    }


def _pick_latest_chapter(chapters):
    valid = [ch for ch in chapters if isinstance(ch, dict) and type(ch.get('id')) is int and ch['id'] > 0]
    if not valid:
        return None
    return max(
        valid,
        key=lambda ch: (
            ch['chapterNumber'] if isinstance(ch.get('chapterNumber'), (int, float)) else -1,
            ch['id'],
        ),
    )


def _probe_quality(client, chapter_id, total_timeout=QUALITY_TOTAL_TIMEOUT):
    fallback = {
        'qualityAvailable': False,
        'sampleWidth': None,
        'sampleHeight': None,
        'sampleBytes': None,
        'sampleFormat': None,
        'qualityNote': QUALITY_FALLBACK_NOTE,
    }
    deadline = time.monotonic() + total_timeout
    try:
        remaining = deadline - time.monotonic()
        if remaining <= 0.1:
            return fallback
        data = client.graphql(
            'mutation { fetchChapterPages(input:{chapterId:%d}) { pages } }' % chapter_id,
            timeout=remaining,
        )
        pages = ((data.get('fetchChapterPages') or {}).get('pages')) or []
        if not isinstance(pages, list) or not pages:
            return fallback
        page_url = pages[1] if len(pages) >= 2 else pages[0]
        if not _is_valid_asset_path(page_url):
            return fallback
        remaining = deadline - time.monotonic()
        if remaining <= 0.1:
            return fallback
        raw = client.get_bytes(page_url, MAX_SAMPLE_BYTES, timeout=remaining)
        parsed = parse_image_dimensions(raw)
        if not parsed:
            return fallback
        width, height, fmt = parsed
        return {
            'qualityAvailable': True,
            'sampleWidth': width,
            'sampleHeight': height,
            'sampleBytes': len(raw),
            'sampleFormat': fmt,
            'qualityNote': None,
        }
    except Exception:
        return fallback


def inspect_online(client, manga_id, step_timeout=INSPECT_STEP_TIMEOUT, quality_timeout=QUALITY_TOTAL_TIMEOUT):
    require(type(manga_id) is int and manga_id > 0)
    manga_data = client.graphql(
        'mutation { fetchManga(input:{id:%d}) { manga { id title author status inLibrary categories { nodes { id name } } } } }' % manga_id,
        timeout=step_timeout,
    )
    manga = ((manga_data.get('fetchManga') or {}).get('manga')) or {}
    require(manga.get('id') == manga_id)

    chapters_data = client.graphql(
        'mutation { fetchChapters(input:{mangaId:%d}) { chapters { id name chapterNumber pageCount } } }' % manga_id,
        timeout=step_timeout,
    )
    chapters = ((chapters_data.get('fetchChapters') or {}).get('chapters')) or []
    latest = _pick_latest_chapter(chapters)

    if latest is not None:
        quality = _probe_quality(client, latest['id'], total_timeout=quality_timeout)
    else:
        quality = {
            'qualityAvailable': False,
            'sampleWidth': None,
            'sampleHeight': None,
            'sampleBytes': None,
            'sampleFormat': None,
            'qualityNote': QUALITY_FALLBACK_NOTE,
        }

    return {
        'mangaId': manga_id,
        'title': str(manga.get('title') or '').strip(),
        'author': str(manga.get('author') or '').strip(),
        'status': str(manga.get('status') or '').strip(),
        'chapterCount': len(chapters),
        'latestChapter': str(latest.get('name') or '').strip() if latest else None,
        'inLibrary': bool(manga.get('inLibrary')),
        'categories': _category_names(manga),
        **quality,
    }


def subscribe_online(client, manga_id, subscribe):
    require(type(manga_id) is int and manga_id > 0 and type(subscribe) is bool)
    if subscribe:
        cat_data = client.graphql('{ categories { nodes { id name } } }', timeout=6.0)
        nodes = ((cat_data.get('categories') or {}).get('nodes')) or []
        matches = [
            node for node in nodes
            if isinstance(node, dict) and node.get('name') == ONLINE_CATEGORY_NAME
            and type(node.get('id')) is int
        ]
        if not matches:
            raise ValueError(f'未找到「{ONLINE_CATEGORY_NAME}」分类')
        category_id = matches[0]['id']
        client.graphql(
            'mutation { updateManga(input:{id:%d,patch:{inLibrary:true}}) { manga { id inLibrary } } }' % manga_id,
            timeout=6.0,
        )
        updated = client.graphql(
            'mutation { updateMangaCategories(input:{id:%d,patch:{addToCategories:[%d]}}) {'
            ' manga { id inLibrary categories { nodes { id name } } } } }' % (manga_id, category_id),
            timeout=6.0,
        )
        manga = ((updated.get('updateMangaCategories') or {}).get('manga')) or {}
    else:
        updated = client.graphql(
            'mutation { updateManga(input:{id:%d,patch:{inLibrary:false}}) {'
            ' manga { id inLibrary categories { nodes { id name } } } } }' % manga_id,
            timeout=6.0,
        )
        manga = ((updated.get('updateManga') or {}).get('manga')) or {}

    return {
        'mangaId': manga_id,
        'inLibrary': bool(manga.get('inLibrary')),
        'categories': _category_names(manga),
    }


def handle(action, payload, client=None):
    require(isinstance(payload, dict))
    client = client or SuwayomiOnlineClient()
    if action == 'onlineSources':
        require(payload == {})
        return list_sources(client)
    if action == 'onlineSearch':
        require(set(payload) <= {'query', 'sourceIds'} and 'query' in payload)
        return search_online(client, payload['query'], payload.get('sourceIds'))
    if action == 'onlineCover':
        require(set(payload) == {'mangaId'})
        return fetch_cover(client, payload['mangaId'])
    if action == 'onlineInspect':
        require(set(payload) == {'mangaId'})
        return inspect_online(client, payload['mangaId'])
    if action == 'onlineSubscribe':
        require(set(payload) == {'mangaId', 'subscribe'})
        return subscribe_online(client, payload['mangaId'], payload['subscribe'])
    raise ValueError('不支持的在线漫画操作')
