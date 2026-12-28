import ipaddress
import os
import re
import socket
from pathlib import PurePosixPath

from .epub import require


SERVICES = {'manga': ('KOMGA', 'oracle-komga', 25600), 'novels': ('GRIMMORY', 'oracle-grimmory', 6060)}
PRIVATE = tuple(map(ipaddress.ip_network, ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')))
SOCKET = '/run/books-shelf/confirm.sock'


def confirm(key):
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
        client.settimeout(55)
        client.connect(SOCKET)
        client.sendall(key.encode('ascii'))
        client.shutdown(socket.SHUT_WR)
        return client.recv(1) == b'1'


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
        require(self.root.is_absolute() and root != '/' and root == str(self.root)
                and '..' not in self.root.parts and not root.startswith('//'))
        require(not relative.is_absolute() and '..' not in relative.parts)
        self.path = self.root / relative
        self.size = size
        self.binding = [name, self.identifier, str(self.root)]
        self.host = host

    def request(self, method, endpoint, expected=200):
        return self.session.request(method, endpoint, expected)


class Komga(Library):
    def verify(self):
        library = self.request('GET', self.endpoint)
        require(library['id'] == self.identifier and library['root'] == str(self.root)
                and library['unavailable'] is False and library['scanEpub'] is True)

    def scan(self):
        self.request('POST', self.endpoint + '/scan', 202)

    def indexed_book(self):
        page = self.request('GET', '/api/v1/books?library_id=' + self.identifier + '&unpaged=true')
        books = page['content']
        require(isinstance(books, list))
        matches = [book for book in books if book['libraryId'] == self.identifier and book['url'] == str(self.path)
                   and book['deleted'] is False]
        if len(matches) == 1 and matches[0]['sizeBytes'] == self.size and matches[0]['media']['status'] == 'READY':
            return matches[0]

    def indexed(self):
        return self.indexed_book() is not None


class ReadableKomga(Komga):
    def indexed(self):
        book = self.indexed_book()
        if not book:
            return False
        identifier = book['id']
        require(isinstance(identifier, str) and re.fullmatch('[A-Za-z0-9_-]{1,80}', identifier))
        return self.request('GET', f'/api/v1/books/{identifier}/pages/1') is True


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
