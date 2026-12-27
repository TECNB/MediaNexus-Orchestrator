import http.client
import ipaddress
import json
import os
import re
import socket
import time
from pathlib import PurePosixPath

from .epub import require


SERVICES = {'manga': ('KOMGA', 'oracle-komga', 25600), 'novels': ('GRIMMORY', 'oracle-grimmory', 6060)}
PRIVATE = tuple(map(ipaddress.ip_network, ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')))


def service_address(name, host):
    configured = os.environ.get(f'BOOKS_{name}_HOST', host)
    if configured == '127.0.0.1':
        return configured
    require(configured == host)
    address = socket.gethostbyname(host)
    require(any(ipaddress.ip_address(address) in network for network in PRIVATE))
    return address


class Library:
    def __init__(self, target, relative, size):
        name, host, self.port = SERVICES[target]
        self.name = name
        self.identifier = os.environ[f'BOOKS_{name}_LIBRARY_ID']
        require(re.fullmatch('[A-Za-z0-9_-]{1,80}' if name == 'KOMGA' else '[1-9][0-9]{0,17}', self.identifier))
        self.endpoint = '/api/v1/libraries/' + self.identifier
        root = os.environ[f'BOOKS_{name}_LIBRARY_ROOT']
        self.root = PurePosixPath(root)
        require(self.root.is_absolute() and root == str(self.root) and '..' not in self.root.parts and not root.startswith('//'))
        require(not relative.is_absolute() and '..' not in relative.parts)
        self.path = self.root / relative
        self.size = size
        self.address = service_address(name, host)

    def request(self, method, endpoint, expected=200):
        if self.name == 'KOMGA':
            value = os.environ['BOOKS_KOMGA_BASIC']
            require(re.fullmatch('[A-Za-z0-9+/]{1,4096}={0,2}', value))
            authorization = 'Basic ' + value
        else:
            value = os.environ['BOOKS_GRIMMORY_ACCESS_TOKEN']
            require(re.fullmatch('[A-Za-z0-9_.-]{1,8192}', value))
            authorization = 'Bearer ' + value
        connection = http.client.HTTPConnection(self.address, self.port, timeout=5)
        try:
            connection.request(method, endpoint, headers={'Authorization': authorization, 'Accept': 'application/json'})
            response = connection.getresponse()
            require(response.status == expected)
            if method == 'GET':
                limit = 16 * 1024**2
                data = response.read(limit + 1)
                require(len(data) <= limit)
                return json.loads(data)
        finally:
            connection.close()


class Komga(Library):
    def verify(self):
        library = self.request('GET', self.endpoint)
        require(library['id'] == self.identifier and library['root'] == str(self.root)
                and library['unavailable'] is False and library['scanEpub'] is True)

    def scan(self):
        self.request('POST', self.endpoint + '/scan', 202)

    def indexed(self):
        page = self.request('GET', '/api/v1/books?library_id=' + self.identifier + '&unpaged=true')
        books = page['content']
        require(isinstance(books, list))
        matches = [book for book in books if book['libraryId'] == self.identifier and book['url'] == str(self.path)
                   and book['deleted'] is False]
        return (len(matches) == 1 and matches[0]['sizeBytes'] == self.size
                and matches[0]['media']['status'] == 'READY')


class Grimmory(Library):
    def verify(self):
        library = self.request('GET', self.endpoint)
        require(type(library['id']) is int and library['id'] == int(self.identifier))
        path, = [entry for entry in library['paths'] if entry['path'] == str(self.root)]
        self.path_id = path['id']
        require(type(self.path_id) is int and self.path_id > 0 and path.get('libraryId', library['id']) == library['id'])

    def scan(self):
        self.request('PUT', self.endpoint + '/refresh', 204)

    def indexed(self):
        books = self.request('GET', self.endpoint + '/book')
        require(isinstance(books, list))
        matches = []
        for book in books:
            if (book.get('libraryId') != int(self.identifier) or (book.get('libraryPath') or {}).get('id') != self.path_id):
                continue
            primary = book.get('primaryFile') or {}
            if (primary.get('filePath') == str(self.path) and primary.get('fileName') == self.path.name
                    and primary.get('bookType') == 'EPUB'):
                matches.append(book)
        return len(matches) == 1


def confirm(state, relative, size, save):
    target = state['library']
    library = {'manga': Komga, 'novels': Grimmory}[target](target, relative, size)
    library.verify()
    binding = [library.name, library.identifier, str(library.root)]
    require(state.get('libraryBinding', binding) == binding)
    if library.indexed():
        return True
    now = time.time()
    if now >= state.get('nextScanAt', 0):
        state.update(libraryBinding=binding, nextScanAt=now + 60)
        save()
        library.scan()
    for delay in (0.25, 0.75, 1.5):
        time.sleep(delay)
        if library.indexed():
            return True
    return False
