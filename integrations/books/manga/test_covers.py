import base64
import json
import os
import subprocess
import unittest
from unittest.mock import patch

from .. import manga, worker
from ..browser_runtime import bridge
from .test_search import SearchPage, card, query


FIRST = 'https://kmimg.moex.ink/cover/sigl/001/002/' + 'a' * 32 + '.jpg!cover_l'
SECOND = FIRST.replace('aaaa', 'bbbb')
BACKGROUND = FIRST.replace('!cover_l', '!bgimg')


def evaluate(script, fixture):
    setup = "const [source, first, second, bg] = JSON.parse(require('fs').readFileSync(0, 'utf8'));"
    result = subprocess.check_output(['node', '-e', setup + fixture + '''
        process.stdout.write(JSON.stringify(eval('(' + source + ')')()));
    '''], input=json.dumps([script, FIRST, SECOND, BACKGROUND]), text=True, timeout=5)
    return json.loads(result)


class Covers(unittest.TestCase):
    def test_same_title_card_scope_and_background(self):
        page = SearchPage(card('A1'))
        query(page, 'search', {'query': '合成'})
        result = evaluate(page.predicate, '''
            const selector = 'td[id^="div_info_"]';
            function label(id, picture, other) {
                const parentElement = {href:`https://kxo.moe/c/${id}.htm`,innerText:'同名'};
                const box = (href, url, scope) => ({style:{backgroundImage:`url("${url}")`},
                    closest:kind => kind === 'a[href]' ? {href} : kind === selector ? scope : null});
                const card = {querySelectorAll:query => query === 'a[href] div[style]' ? [
                    box(parentElement.href,bg,card),box('https://kxo.moe/c/B3.htm',other,card),
                    box(parentElement.href,other,{}),box(parentElement.href,picture,card)] : []};
                return {parentElement,innerText:'同名',getClientRects:()=>[1],closest:key=>key===selector?card:null};
            }
            global.getComputedStyle = () => ({visibility:'visible'});
            global.document = {body:{innerText:''},querySelectorAll:()=>[label('A1',first,second),label('A2',second,first)]};
        ''')
        page = SearchPage(*result['anchors'])
        books = query(page, 'search', {'query': '合成'})['books']
        self.assertEqual([(book['candidateId'], book['coverUrl']) for book in books], [('A1', FIRST), ('A2', SECOND)])
        self.assertEqual(len(page.visits), 2)

    def test_missing_untrusted_or_conflicting_images_do_not_hide_results(self):
        for images in ([], [FIRST, SECOND], [BACKGROUND], [FIRST + '?other'], [FIRST.replace('https:', 'http:')],
                       [FIRST.replace('kmimg.moex.ink', 'kmimg.moex.ink.invalid')], [FIRST.replace('001', '../')]):
            page = SearchPage(dict(card('A1'), covers=images))
            self.assertEqual(query(page, 'search', {'query': '合成'})['books'], [{'candidateId': 'A1', 'title': '合成'}])

    def test_original_from_already_open_detail(self):
        for payload in ({'candidateId': 'A1'}, {'bookId': '731'}):
            page = SearchPage()
            normal = page.evaluate

            def detail(script):
                if 'og:image' not in script:
                    return normal(script)
                return evaluate(script, '''
                    global.document = {querySelectorAll:selector => selector === 'meta[property="og:image"], img.img_book' ? [
                        {tagName:'META',getAttribute:key=>key==='content'?first:null},
                        {tagName:'IMG',getAttribute:key=>key==='src'?first:null}] : []};
                ''')

            page.evaluate = detail
            with patch.object(manga, 'read_inventory', return_value=None):
                result = query(page, 'volumes', payload)
            catalog = result.get('catalog', result)
            self.assertEqual(catalog['coverUrl'], FIRST)
            self.assertEqual(catalog['volumes'][0]['itemId'], 'KXO:731:1001')
            self.assertEqual(len(page.visits), 2)

    def test_broken_image_metadata_does_not_block_selection_or_hide_challenge(self):
        page = SearchPage()
        normal = page.evaluate

        def optional(script):
            if 'og:image' in script:
                if challenge:
                    page.reject = 'challenge'
                raise TimeoutError()
            return normal(script)

        page.evaluate = optional
        with patch.object(manga, 'read_inventory', return_value=None), patch.object(manga, 'PlaywrightError', TimeoutError):
            challenge = False
            catalog = query(page, 'volumes', {'candidateId': 'A1'})['catalog']
            self.assertNotIn('coverUrl', catalog)
            self.assertEqual(catalog['volumes'][0]['itemId'], 'KXO:731:1001')
            challenge = True
            with self.assertRaises(manga.checks.Failure) as rejected:
                query(page, 'volumes', {'candidateId': 'A1'})
            self.assertEqual(rejected.exception.code, 'CHALLENGE')

    def test_cover_failure_is_independent_of_manual_selection_and_charge(self):
        with patch.dict(os.environ, BOOKS_READ_ONLY='true', BOOKS_KXO_SOCKET_DIR='offline'), \
                patch.object(worker, 'directory'), patch.object(bridge, 'request') as request, \
                patch.object(manga, 'cover', side_effect=TimeoutError) as fetch:
            for manual in ('false', 'true'):
                os.environ['BOOKS_KXO_MANUAL_INGEST'] = manual
                with self.assertRaises(TimeoutError):
                    worker.execute('manga', 'cover', {'coverUrl': FIRST})
            self.assertEqual(fetch.call_count, 2)
            request.assert_not_called()
            item = 'KXO:731:1001'
            request.return_value = dict(remainingBytes=100, volumes=[dict(itemId=item, stock='MISSING', sizeBytes=80)])
            selected = dict(source='KXO', itemIds=[item], replaceExisting=False)
            self.assertTrue(worker.execute('manga', 'validate', selected)['available'])
            request.assert_called_once_with('KXO', 'volumes', '731')
        page = SearchPage()
        page.path = '/my.php'
        page.url = manga.ORIGIN + '/c/731.htm'
        with patch.object(manga, 'read_inventory', return_value=None), patch.object(manga, 'detail_covers') as metadata:
            catalog = manga.parse_open_detail(page, '731', remaining=100, for_charge=True)
            metadata.assert_not_called()
            self.assertNotIn('coverUrl', catalog)

    def test_no_browser_or_arbitrary_network_access(self):
        with patch.object(worker, 'directory'), patch.object(manga, 'session') as browser, \
                patch.object(manga.socket, 'gethostbyname') as resolve, \
                patch.dict(os.environ, BOOKS_READ_ONLY='true', BOOKS_KXO_SOCKET_DIR='offline'):
            for payload in ({'bookId': '42'}, {'coverUrl': FIRST, 'extra': 'x'}, {'coverUrl': BACKGROUND},
                            {'coverUrl': FIRST + '#other'}, {'coverUrl': FIRST.replace('https://', 'https://test@')},
                            {'coverUrl': FIRST.replace('kmimg.moex.ink', '127.0.0.1')}):
                with self.assertRaises(ValueError):
                    worker.execute('manga', 'cover', payload)
            resolve.assert_not_called()
            resolve.return_value = '127.0.0.1'
            with patch.object(manga.socket, 'create_connection') as connect, self.assertRaises(ValueError):
                worker.execute('manga', 'cover', {'coverUrl': FIRST})
            connect.assert_not_called()
            browser.assert_not_called()

    def test_fixed_tls_target_strict_bytes_and_size(self):
        image = b'\xff\xd8\xff' + b'fixture' + b'\xff\xd9'
        with patch.object(manga.socket, 'gethostbyname', return_value='1.1.1.1'), \
                patch.object(manga.socket, 'create_connection') as connect, patch.object(manga.ssl, 'create_default_context') as tls, \
                patch.object(manga.http.client, 'HTTPSConnection') as http:
            connection = http.return_value
            reply = connection.getresponse.return_value.__enter__.return_value
            reply.status, reply.length = 200, len(image)
            reply.headers.get_content_type.return_value = 'image/jpeg'
            reply.headers.get.return_value = 'identity'
            reply.read.return_value = image
            self.assertEqual(manga.cover(FIRST), {'base64': base64.b64encode(image).decode('ascii')})
            connect.assert_called_once_with(('1.1.1.1', 443), timeout=4)
            tls.return_value.wrap_socket.assert_called_once_with(connect.return_value.__enter__.return_value,
                                                                server_hostname='kmimg.moex.ink')
            connection.request.assert_called_once_with('GET', manga.urlsplit(FIRST).path, headers={'Accept': 'image/jpeg'})
            reply.read.assert_called_once_with(1024**2 + 1)
            for status, mime, length, data in ((302, 'image/jpeg', None, image), (200, 'text/html', None, image),
                                                (200, 'image/jpeg', 1024**2 + 1, image), (200, 'image/jpeg', 1, image),
                                                (200, 'image/jpeg', None, image[:-1]), (200, 'image/jpeg', None, b'<html>'),
                                                (200, 'image/jpeg', None, image + bytes(1024**2) + image)):
                reply.status, reply.length = status, length
                reply.headers.get_content_type.return_value = mime
                reply.read.return_value = data
                with self.assertRaises(ValueError):
                    manga.cover(FIRST)
