import base64
import json
import re
import unicodedata
from urllib.parse import quote

from . import refresh
from .epub import require


SOURCE = '4508733312114627536'
BASE = 'http://oracle-komga:25600'
CATEGORY = {'id': 1, 'name': '高清本地 (Komga)'}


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

    def __call__(self, path, query=None):
        if query is None:
            return refresh.exchange(self.address, 4567, 'GET', path, self.headers, 200)
        reply = refresh.exchange(self.address, 4567, 'POST', path, self.headers, 200,
                                 json.dumps({'query': query}).encode())
        if reply.get('errors') or not reply.get('data'):
            raise Pending()
        return reply['data']


def verify_source(request):
    sources = request('/api/v1/source/list')
    configured = [source for source in sources if source.get('baseUrl') == BASE]
    if len(configured) != 1 or configured[0]['id'] != SOURCE or configured[0]['name'] != 'Komga':
        raise Conflict()


def preflight():
    request = Client()
    verify_source(request)
    categories = request('/api/graphql', '{categories{nodes{id name}}}')['categories']['nodes']
    require([item for item in categories if item['name'] == CATEGORY['name']] == [CATEGORY])


def title_key(title):
    return re.sub(r'[\W_]+', '', unicodedata.normalize('NFKC', title).casefold())


class Entry:
    def __init__(self, book, request):
        self.request = request
        self.title = book['seriesTitle'].strip()
        require(0 < len(self.title) <= 300 and self.title.isprintable() and title_key(self.title))
        for identifier in (book['seriesId'], book['id']):
            require(re.fullmatch('[A-Za-z0-9_-]{1,80}', identifier))
        self.series = BASE + '/api/v1/series/' + book['seriesId']
        self.volume = BASE + '/api/v1/books/' + book['id']
        self.intent = 'suwayomi-' + book['seriesId'] + '.pending.json'

    def lookup(self):
        stem = re.split(r'[（(【\[]|(?i:on\s*line)$', self.title, maxsplit=1)[0].strip() or self.title
        result = self.request('/api/graphql', '''{
          categories { nodes { id name } }
          mangas(first:40,filter:{or:[{title:{includesInsensitive:%s}},{url:{includes:%s}}]}) {
            totalCount nodes { id title url inLibrary sourceId categories { nodes { id name } } }
          }
        }''' % (json.dumps(stem), json.dumps(self.series)))
        categories = result['categories']['nodes']
        if [item for item in categories if item['name'] == CATEGORY['name']] != [CATEGORY]:
            raise Conflict()
        matches = result['mangas']
        if len(matches['nodes']) != matches['totalCount']:
            raise Conflict()
        exact = []
        for row in matches['nodes']:
            if row['sourceId'] == SOURCE and row['url'] == self.series:
                if title_key(row['title']) != title_key(self.title):
                    raise Conflict()
                require(type(row['id']) is int and row['id'] > 0 and type(row['inLibrary']) is bool)
                exact.append(row)
            elif row['inLibrary'] and title_key(row['title']).startswith(title_key(stem)):
                raise Conflict()
        if len(exact) > 1:
            raise Conflict()
        return exact[0] if exact else None

    def has_volume(self, manga_id):
        result = self.request('/api/graphql', '''{chapters(condition:{mangaId:%d},filter:{url:{includes:%s}}){nodes{url}}}'''
                              % (manga_id, json.dumps(self.volume)))
        volumes = [item for item in result['chapters']['nodes'] if item['url'] == self.volume]
        if len(volumes) > 1:
            raise Conflict()
        return bool(volumes)

    def resolve(self):
        row = self.lookup()
        if row:
            return row
        result = self.request('/api/v1/source/' + SOURCE + '/search?searchTerm=' + quote(self.title, safe='') + '&pageNum=1')
        exact = [item for item in result['mangaList'] if item['url'] == self.series]
        if result['hasNextPage'] or len(exact) > 1:
            raise Conflict()
        if not exact:
            raise Pending()
        row = self.lookup()
        if not row or row['id'] != exact[0]['id']:
            raise Pending()
        return row

    def confirm(self):
        row = self.resolve()
        manga_id = row['id']
        try:
            intent = refresh.read_state(self.intent)
        except FileNotFoundError:
            intent = None
        expected = dict(id=manga_id, volume=self.volume)
        if intent and intent != expected and not self.complete(row):
            raise Conflict()
        if row['inLibrary'] and not self.complete(row) and intent != expected:
            raise Conflict()
        if not self.has_volume(manga_id):
            self.request(f'/api/v1/manga/{manga_id}/chapters?onlineFetch=true')
            if not self.has_volume(manga_id):
                raise Pending()
        row = self.readback(manga_id)
        if not row['inLibrary']:
            refresh.store_state(self.intent, expected)
            self.request('/api/graphql', 'mutation {updateManga(input:{id:%d,patch:{inLibrary:true}}){manga{id}}}' % manga_id)
            row = self.readback(manga_id)
            if not row['inLibrary']:
                raise Pending()
            intent = expected
        if not self.complete(row):
            if intent != expected or any(item['id'] != 0 for item in row['categories']['nodes']):
                raise Conflict()
            self.request('/api/graphql', 'mutation {updateMangaCategories(input:{id:%d,patch:{addToCategories:[%d]}}){manga{id}}}'
                         % (manga_id, CATEGORY['id']))
            row = self.readback(manga_id)
        if not self.complete(row) or not self.has_volume(manga_id):
            raise Pending()
        (refresh.state_root() / self.intent).unlink(missing_ok=True)

    def readback(self, manga_id):
        row = self.lookup()
        if not row or row['id'] != manga_id:
            raise Pending()
        return row

    @staticmethod
    def complete(row):
        return row['inLibrary'] and CATEGORY in row['categories']['nodes']


def synchronize(book, request):
    with refresh.state_lock('suwayomi.lock'):
        verify_source(request)
        Entry(book, request).confirm()
