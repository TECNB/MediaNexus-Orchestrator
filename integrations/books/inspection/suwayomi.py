import base64
import json
import re

from . import refresh
from .epub import require


LOCAL_SOURCE = '0'
CATEGORY_PREFIX = '高清本地'
MAX_PAGES = 20
ASSET_PATH_RE = re.compile(r'/api/v1/manga/[1-9][0-9]{0,11}/[A-Za-z0-9_/-]{1,120}(?:\?[A-Za-z0-9_=&.%+-]{1,256})?')


class Conflict(Exception):
    pass


class Pending(Exception):
    pass


class Client:
    def __init__(self):
        self.address = refresh.service_address('SUWAYOMI', 'oracle-suwayomi')
        account = refresh.read_auth('suwayomi.json')
        user, password = account['username'], account['password']
        require(user and password and ':' not in user and user.isprintable() and password.isprintable())
        encoded = base64.b64encode(f'{user}:{password}'.encode()).decode('ascii')
        self.headers = {'Authorization': 'Basic ' + encoded, 'Content-Type': 'application/json'}

    def graphql(self, query):
        reply = refresh.exchange(self.address, 4567, 'POST', '/api/graphql', self.headers, 200,
                                 json.dumps({'query': query}).encode())
        if reply.get('errors') or not reply.get('data'):
            raise Pending()
        return reply['data']

    def get_image(self, path):
        require(isinstance(path, str) and path.startswith('/api/v1/manga/') and '..' not in path and '//' not in path
                and ASSET_PATH_RE.fullmatch(path))
        headers = {**self.headers, 'Accept': 'image/*'}
        return refresh.exchange(self.address, 4567, 'GET', path, headers, 200) is True


def _find_local_category(client):
    data = client.graphql('{ categories { nodes { id name } } }')
    nodes = ((data.get('categories') or {}).get('nodes')) or []
    exact = [node for node in nodes if isinstance(node, dict) and node.get('name') == CATEGORY_PREFIX
             and type(node.get('id')) is int]
    if exact:
        return exact[0]
    prefixed = [node for node in nodes if isinstance(node, dict) and str(node.get('name') or '').startswith(CATEGORY_PREFIX)
                and type(node.get('id')) is int]
    if prefixed:
        return prefixed[0]
    raise Conflict()


def _find_local_manga(client, series_folder):
    for page in range(1, MAX_PAGES + 1):
        data = client.graphql(
            'mutation { fetchSourceManga(input:{source:"%s",type:POPULAR,page:%d}) {'
            ' hasNextPage mangas { id title sourceId inLibrary categories { nodes { id name } } }'
            ' } }' % (LOCAL_SOURCE, page)
        )
        payload = data.get('fetchSourceManga') or {}
        mangas = payload.get('mangas') or []
        for item in mangas:
            if (isinstance(item, dict) and str(item.get('sourceId', LOCAL_SOURCE)) == LOCAL_SOURCE
                    and item.get('title') == series_folder):
                require(type(item.get('id')) is int and item['id'] > 0)
                return item
        if not payload.get('hasNextPage'):
            break
    return None


def confirm_local(state, client=None):
    series_folder = (state.get('seriesFolder') or '').strip()
    chapter_name = (state.get('chapterName') or '').strip()
    require(0 < len(series_folder) <= 300 and series_folder.isprintable())
    require(0 < len(chapter_name) <= 300 and chapter_name.isprintable())

    client = client or Client()
    with refresh.state_lock('suwayomi.lock'):
        manga = _find_local_manga(client, series_folder)
        if not manga:
            return False
        manga_id = manga['id']

        chapters_data = client.graphql(
            'mutation { fetchChapters(input:{mangaId:%d}) { chapters { id name pageCount } } }' % manga_id
        )
        chapters = ((chapters_data.get('fetchChapters') or {}).get('chapters')) or []
        matched = [
            ch for ch in chapters
            if isinstance(ch, dict)
            and ch.get('name') in (chapter_name, chapter_name + '.cbz')
            and type(ch.get('id')) is int and ch['id'] > 0
            and type(ch.get('pageCount')) is int and ch['pageCount'] > 0
        ]
        if not matched:
            return False
        chapter_id = matched[0]['id']

        category = _find_local_category(client)
        if not manga.get('inLibrary'):
            client.graphql(
                'mutation { updateManga(input:{id:%d,patch:{inLibrary:true}}) { manga { id inLibrary } } }' % manga_id
            )
        existing_ids = {
            node['id'] for node in ((manga.get('categories') or {}).get('nodes') or [])
            if isinstance(node, dict) and type(node.get('id')) is int
        }
        if category['id'] not in existing_ids:
            client.graphql(
                'mutation { updateMangaCategories(input:{id:%d,patch:{addToCategories:[%d]}}) {'
                ' manga { id categories { nodes { id name } } } } }' % (manga_id, category['id'])
            )

        pages_data = client.graphql(
            'mutation { fetchChapterPages(input:{chapterId:%d}) { pages } }' % chapter_id
        )
        pages = ((pages_data.get('fetchChapterPages') or {}).get('pages')) or []
        if not isinstance(pages, list) or not pages or not isinstance(pages[0], str):
            return False
        return client.get_image(pages[0])
