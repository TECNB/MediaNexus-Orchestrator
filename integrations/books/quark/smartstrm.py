import ipaddress
import json
import os
import socket
from http.cookiejar import CookieJar
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPCookieProcessor, ProxyHandler, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class QuarkTV:
    origin = 'http://127.0.0.1:8024'

    def __init__(self):
        if os.environ.get('BOOKS_SMARTSTRM_HOST') == 'oracle-smartstrm':
            address = ipaddress.IPv4Address(socket.gethostbyname('oracle-smartstrm'))
            if not any(address in ipaddress.ip_network(network) for network in ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')):
                raise ValueError()
            self.origin = f'http://{address}:8024'
        elif os.environ.get('BOOKS_SMARTSTRM_HOST', '127.0.0.1') != '127.0.0.1':
            raise ValueError()
        self.cookies = CookieJar()
        self.client = build_opener(ProxyHandler({}), NoRedirect(), HTTPCookieProcessor(self.cookies))
        self.login()

    def login(self):
        username = os.environ.get('MEDIANEXUS_SMARTSTRM_USERNAME')
        password = os.environ.get('MEDIANEXUS_SMARTSTRM_PASSWORD')
        if not username or not password:
            raise ValueError()
        self.cookies.clear()
        body = urlencode({'username': username, 'password': password}).encode()
        try:
            self.client.open(self.origin + '/login', body, timeout=8).close()
        except HTTPError as error:
            error.close()
            if error.code not in (302, 303):
                raise
        if not len(self.cookies):
            raise ValueError()

    def read(self, action, path):
        url = self.origin + '/api/storage/QuarkTV/' + action + '?' + urlencode({'path': path})
        for attempt in range(2):
            try:
                with self.client.open(url, timeout=8) as response:
                    if response.status != 200:
                        raise ValueError()
                    if response.headers.get_content_type() != 'text/html':
                        raw = response.read(8 * 1024 * 1024 + 1)
                        if len(raw) > 8 * 1024 * 1024:
                            raise ValueError()
                        return json.loads(raw)
            except HTTPError as error:
                error.close()
                if error.code not in (401, 302, 303):
                    raise
            if not attempt:
                self.login()
        raise ValueError()

    def browse(self, path):
        listing = self.read('browse', path)
        if isinstance(listing, dict):
            if listing.get('success') is not True or listing.get('has_more') or listing.get('error'):
                raise ValueError()
            total = (listing.get('metadata') or {}).get('total')
            listing = listing.get('files', listing.get('items'))
            if total is not None and (type(total) is not int or total != len(listing)):
                raise ValueError()
        if not isinstance(listing, list):
            raise ValueError()
        return listing

    def stream(self, path):
        reply = self.read('get_strm_url', path)
        if reply.get('success') is not True:
            raise ValueError()
        url = reply.get('url') or reply.get('strm_url')
        target = urlsplit(url)
        if (target.scheme != 'https' or target.username is not None or target.port not in (None, 443)
                or not target.hostname or not target.hostname.endswith(('.quark.cn', '.uc.cn'))
                or target.fragment or '\\' in url):
            raise ValueError()
        return build_opener(ProxyHandler({}), NoRedirect()).open(url, timeout=30)
