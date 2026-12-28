import io
import json
import os
import subprocess
import unittest
from contextlib import contextmanager, nullcontext
from types import SimpleNamespace
from unittest.mock import Mock, patch

from .. import manga, worker
from ..browser_runtime import bridge, checks, runtime
from ..novels import owner
from .inventory import Snapshot
from .test_account_probe import Page, dispatch


def card(key, title='合成'):
    return dict(href=f'{manga.ORIGIN}/c/{key}.htm', title=title)


def query(page, action, payload):
    def exchange(source, operation, value):
        packet = json.dumps([operation, value]).encode() + b'\n'
        stream = io.BytesIO(packet)
        owner.respond(stream, runtime.kxo_dispatch)
        reply = json.loads(stream.getvalue()[len(packet):])
        if not reply['ok']:
            raise checks.Failure(reply['code'])
        return reply['result']

    with patch.dict(os.environ, BOOKS_READ_ONLY='true', BOOKS_KXO_SOCKET_DIR='offline'), \
            patch.object(worker, 'directory'), patch.object(bridge, 'request', side_effect=exchange), \
            patch.object(manga, 'session', return_value=nullcontext(page)), \
            patch.object(checks.time, 'monotonic', lambda: page.now):
        return worker.execute('manga', action, payload)


class PageTimeout(Exception):
    pass


class SearchPage(Page):
    def __init__(self, *anchors):
        super().__init__()
        self.anchors = anchors
        self.empty = False
        self.method = 'GET'
        self.destination = None
        self.identity = dict(ids=['731', '731'], references=['731', '731'])
        self.detail_redirect = None
        self.detail_challenge = False
        self.after_results = None

    @contextmanager
    def expect_navigation(self, **options):
        with super().expect_navigation(**options) as event:
            yield event
        self.url = self.destination or self.url
        event.value.url = event.value.request.url = self.url
        event.value.request.method = self.method

    def goto(self, url, **options):
        if not url.startswith(manga.ORIGIN + '/c/'):
            return super().goto(url, **options)
        self.visits.append((url[len(manga.ORIGIN):], options.get('timeout')))
        self.url = self.detail_redirect or url
        if self.detail_challenge:
            self.reject = 'challenge'
        return SimpleNamespace(ok=True, url=self.url, request=SimpleNamespace(url=self.url, redirected_from=None))

    def get_by_role(self, *args, **options):
        return Mock(count=lambda: 0)

    def locator(self, selector):
        if selector == 'body':
            return Mock(inner_text=lambda: self.bodies[self.path])
        if selector == 'input[name="checkbox_vol"]:visible':
            row = dict(volume='1001', label='卷01', description='卷01 1 MB', links=[], disabled=False)
            snapshot = dict(books=self.identity['ids'], references=self.identity['references'], rows=[row])
            return Mock(evaluate_all=lambda script: snapshot)
        if 'getdownurl.php' in selector:
            row = dict(href=manga.ORIGIN + '/getdownurl.php?b=731&v=1001&mobi=2&vip=0', label='卷01', description='卷01 1 MB')
            return Mock(evaluate_all=lambda script: [row])
        return super().locator(selector)

    def evaluate(self, script):
        if 'input[name="bookid"]' in script:
            return self.identity
        return super().evaluate(script)

    def wait_for_function(self, script, **options):
        self.url = self.after_results or self.url
        self.predicate = script
        return Mock(json_value=lambda: dict(empty=self.empty, anchors=list(self.anchors)))


class SearchTests(unittest.TestCase):
    def assert_rejected(self, page, code='SEARCH_PARSE'):
        self.assertEqual(dispatch(page), {'ok': False, 'code': code})

    def test_only_search2_text_field_and_same_page_enter(self):
        page = SearchPage(card('42'))
        legacy = 'input[type=search]:visible, input[name=key]:visible, input[name=keyword]:visible, input[placeholder*=搜]:visible'
        self.assertEqual(page.locator(legacy).count(), 0)
        self.assertTrue(dispatch(page)['ok'])
        page.field.fill.assert_called_once_with('合成', timeout=8000)
        page.field.press.assert_called_once_with('Enter', timeout=8000)
        self.assertEqual(len(page.visits), 2)
        for count, valid in ((0, True), (2, True), (1, False)):
            page = SearchPage(card('42'))
            page.field.count.return_value = count
            page.field.evaluate.return_value = valid
            self.assert_rejected(page)
            page.field.fill.assert_not_called()
            page.field.press.assert_not_called()

    def test_wrong_navigation_never_accepts_cards(self):
        for suffix in ('/list.php?s=other', '/list.php?s=合成&s='):
            page = SearchPage(card('42'))
            page.destination = manga.ORIGIN + suffix
            self.assert_rejected(page)
        for suffix in ('/', '/getdownurl.php?s=合成'):
            page = SearchPage(card('42'))
            page.destination = manga.ORIGIN + suffix
            self.assert_rejected(page, 'LOGIN_UNKNOWN')
        page = SearchPage(card('42'))
        page.method = 'POST'
        self.assert_rejected(page)
        page = SearchPage(card('42'))
        page.destination = 'https://invalid.example/list.php?s=合成'
        self.assert_rejected(page, 'ORIGIN_REJECTED')
        page = SearchPage(card('42'))
        page.after_results = manga.ORIGIN + '/login'
        self.assert_rejected(page, 'LOGIN_REQUIRED')

    def test_visible_title_link_preserves_version_and_explicit_empty(self):
        page = SearchPage(card('42'))
        self.assertTrue(dispatch(page)['ok'])
        script = '''
const predicate = eval('(' + require('fs').readFileSync(0, 'utf8') + ')');
const parentElement = {href:'https://kxo.moe/c/42.htm', innerText:'  阿衰on line  ', title:'其他标题'};
const label = {parentElement, innerText:'阿衰', getClientRects:() => [1], visibility:'visible', closest:() => null};
const color = {...label, parentElement:{href:'https://kxo.moe/c/43.htm', innerText:'阿衰on line(全彩)'}};
let labels = [label, color, {...label, visibility:'hidden'}, {...label, getClientRects:() => []}];
global.getComputedStyle = element => element;
global.document = {body:{innerText:''}, querySelectorAll(selector) {
    if (selector !== 'div > a[href*="/c/"][href$=".htm"] > b') throw Error('unexpected selector');
    return labels;
}};
const visible = predicate();
labels = [];
const waiting = predicate();
document.body.innerText = '没有找到';
process.stdout.write(JSON.stringify([visible, waiting, predicate()]));
'''
        observed = subprocess.check_output(['node', '-e', script], input=page.predicate, text=True, timeout=5)
        anchors = [card('42', '阿衰on line'), card('43', '阿衰on line(全彩)')]
        self.assertEqual(json.loads(observed), [dict(empty=False, anchors=anchors), False, dict(empty=True, anchors=[])])
        page = SearchPage()
        page.empty = True
        self.assertEqual(dispatch(page), {'ok': True, 'result': {'books': []}})
        page = SearchPage(card('42'))
        page.empty = True
        self.assert_rejected(page)

    def test_list_then_open_only_the_chosen_candidate(self):
        anchors = [card(f'a{index}B', f'合成{index}') for index in range(14)]
        page = SearchPage(*anchors)
        with patch.object(manga, 'read_inventory', return_value=Snapshot(empty=False)) as inventory:
            books = query(page, 'search', {'query': '合成'})['books']
            self.assertEqual(books, [dict(candidateId=f'a{index}B', title=f'合成{index}') for index in range(14)])
            self.assertEqual(len(page.visits), 2)
            inventory.assert_not_called()
            result = query(page, 'volumes', {'candidateId': books[12]['candidateId']})
            inventory.assert_called_once_with('731')
        self.assertEqual([path for path, _ in page.visits], ['/my.php', '/', '/my.php', '/c/a12B.htm'])
        self.assertEqual(result['bookId'], '731')
        self.assertEqual(result['catalog']['volumes'][0]['itemId'], 'KXO:731:1001')
        self.assertEqual(result['catalog']['volumes'][0]['stock'], 'MISSING')

    def test_distinct_titles_and_legacy_numeric_lookup(self):
        page = SearchPage(card('a12B9', '阿衰on line'), card('B2', '阿衰on line 全彩版'), card('731'), card('731'),
                          card('b5', ''), card('B9', '不合法/标题'), card('E3'), card('E3', '不同标题'))
        self.assertEqual(dispatch(page)['result']['books'], [dict(candidateId='a12B9', title='阿衰on line'),
                         dict(candidateId='B2', title='阿衰on line 全彩版'), dict(bookId='731', title='合成')])
        with patch.object(manga, 'read_inventory', return_value=None) as inventory:
            details = query(page, 'volumes', {'bookId': '731'})
            inventory.assert_called_once_with('731')
        self.assertEqual(details['volumes'][0]['itemId'], 'KXO:731:1001')
        self.assertEqual([path for path, _ in page.visits[2:]], ['/my.php', '/c/731.htm'])

    def test_missing_or_conflicting_ids_reject_only_that_selection(self):
        page = SearchPage()
        with patch.object(manga, 'read_inventory', return_value=None) as inventory:
            for ids, references in (([], ['731']), (['731', '129'], []), (['01'], []), (['a12B9'], []),
                                    (['731'], ['731', '129']), (['731', ''], []), (['1' * 13], [])):
                page.identity = dict(ids=ids, references=references)
                with self.assertRaises(checks.Failure) as rejected:
                    query(page, 'volumes', {'candidateId': 'a12B9'})
                self.assertEqual(rejected.exception.code, 'SEARCH_PARSE')
            inventory.assert_not_called()
            for count, references in ((1, []), (3, ['731']), (1, ['731'] * 3)):
                page.identity = dict(ids=['731'] * count, references=references)
                self.assertEqual(query(page, 'volumes', {'candidateId': 'C3'})['bookId'], '731')

    def test_reject_out_of_scope_before_opening(self):
        for value in ('', '731', 'ABC', '0', 'a1/2', 'b1?', 'a1%23', 'a1\n', 'a1.abc', 'a' * 128 + '1',
                      'https://invalid.example/c/a1.htm', 1, None):
            with self.assertRaises(ValueError):
                bridge.kxo_query('volumes', {'candidateId': value})
        with patch.object(bridge, 'request') as request:
            for payload in ({'bookId': 'a12B9'}, {'bookId': '42', 'candidateId': 'a12B9'},
                            {'candidateId': 'a12B9', 'url': 'other'}, {'bookId': {'candidateId': 'a12B9'}}):
                with self.assertRaises(ValueError):
                    bridge.manga_request('volumes', payload)
            request.assert_not_called()
        for anchor in (card('00042'), card('42?b=3'), dict(href='https://invalid.example/c/a12B9.htm', title='合成')):
            self.assert_rejected(SearchPage(anchor))

    def test_detail_redirect_or_challenge_is_not_a_parse_error(self):
        for redirect, challenge, code in ((manga.ORIGIN + '/c/731.htm', False, 'LOGIN_UNKNOWN'),
                                          ('https://invalid.example/', False, 'ORIGIN_REJECTED'),
                                          (manga.ORIGIN + '/login', False, 'LOGIN_REQUIRED'), (None, True, 'CHALLENGE')):
            page = SearchPage()
            page.detail_redirect = redirect
            page.detail_challenge = challenge
            with self.assertRaises(checks.Failure) as rejected:
                query(page, 'volumes', {'candidateId': 'a12B9'})
            self.assertEqual(rejected.exception.code, code)

    @patch.object(manga, 'PlaywrightTimeout', PageTimeout)
    def test_only_known_safe_timeouts_are_query_errors(self):
        for action, code in (('fill', 'SEARCH_PARSE'), ('press', 'NAVIGATION'), ('expect_navigation', 'NAVIGATION'),
                             ('wait_for_function', 'SEARCH_PARSE')):
            page = SearchPage(card('42'))
            setattr(page.field if action in ('fill', 'press') else page, action, Mock(side_effect=PageTimeout()))
            self.assert_rejected(page, code)
        for url, reject, code in ((manga.ORIGIN + '/', 'challenge', 'CHALLENGE'), (manga.ORIGIN + '/login', None, 'LOGIN_REQUIRED'),
                                  ('https://invalid.example/', None, 'ORIGIN_REJECTED'), (manga.ORIGIN + '/unknown', None, 'LOGIN_UNKNOWN')):
            page = SearchPage(card('42'))
            def timeout(*args, **kwargs):
                page.url, page.reject = url, reject
                raise PageTimeout()
            page.field.fill.side_effect = timeout
            self.assert_rejected(page, code)
        page = SearchPage(card('42'))
        page.field.fill.side_effect = RuntimeError('unexpected')
        self.assert_rejected(page, 'OWNER_FAILED')
