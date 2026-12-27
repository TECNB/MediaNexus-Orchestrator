import os
import socket
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
from pathlib import Path
from unittest.mock import Mock, patch

from . import LIGHT, ZLIB, browser, handle, owner


class OwnerTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        settings = patch.dict(os.environ, BOOKS_ZLIBRARY_SOCKET_DIR=str(self.root),
                              BOOKS_NOVELS_PROFILE_ROOT=str(self.root))
        settings.start()
        self.addCleanup(settings.stop)
        self.context = Mock()
        self.page = self.context.new_page.return_value
        self.page.url = browser.ORIGINS[ZLIB] + '/'
        self.page.goto.return_value.request = None
        self.page.title.return_value = '合成书目'
        self.page.locator.side_effect = lambda selector: Mock(count=lambda: int('logout' in selector))

    @contextmanager
    def bridge(self):
        def accept():
            connection, _ = listener.accept()
            with connection, connection.makefile('rwb') as stream:
                connection.settimeout(2)
                owner.respond(stream, lambda channel: owner.dispatch(self.context, channel))

        with socket.socket(socket.AF_UNIX) as listener, ThreadPoolExecutor(1) as executor:
            path = owner.socket_path()
            listener.bind(str(path))
            path.chmod(0o600)
            listener.settimeout(2)
            listener.listen(1)
            future = executor.submit(accept)
            try:
                yield
                future.result(timeout=3)
            finally:
                path.unlink(missing_ok=True)

    def test_no_fallback_or_profile_takeover(self):
        profile = self.root / ZLIB
        profile.mkdir()
        marker = profile / 'SingletonLock'
        marker.symlink_to('active')
        self.assertFalse(handle('status', {'source': ZLIB})['available'])
        with patch.dict(os.environ, BOOKS_ZLIBRARY_SINGLE_OWNER='1', DISPLAY=':test',
                        BOOKS_ZLIBRARY_OWNER_PROFILE=str(profile)):
            with self.assertRaises(browser.Unavailable):
                owner.main()
        self.assertTrue(marker.is_symlink())
        self.assertFalse((profile / '.worker.lock').exists())
        self.root.chmod(0o755)
        with self.assertRaises(browser.Unavailable):
            owner.socket_path()

    def test_single_context_only_private_tabs(self):
        with self.bridge():
            self.assertTrue(handle('status', {'source': ZLIB})['available'])
        with self.bridge(), patch.object(browser, 'verify_edition', wraps=browser.verify_edition):
            selection = ['/book/12/abc', '星河', '作者', '星河']
            self.page.url = browser.ORIGINS[ZLIB] + selection[0]
            self.assertTrue(owner.OwnerClient().call('verify', selection))
        self.assertEqual(2, self.context.new_page.call_count)
        self.assertEqual(2, self.page.close.call_count)
        self.assertEqual(2, self.page.route.call_count)
        self.context.route.assert_not_called()
        self.context.close.assert_not_called()

    def test_no_login_no_success_or_secret_echo(self):
        self.page.url = browser.ORIGINS[ZLIB] + '/login'
        with patch.dict(os.environ, BOOKS_READ_ONLY='true'), self.bridge():
            result = handle('search', dict(source=ZLIB, query='星河'))
            self.assertFalse(result['available'])
            self.assertEqual([], result['books'])
            self.assertIn('登录页面', result['message'])
        self.page.close.assert_called_once()

    def test_only_fixed_actions_and_references(self):
        for request in (['goto', '/'], ['verify', ['../book', '星河', '', '星河']], ['search', '../']):
            stream = Mock()
            with patch.object(owner, 'read', return_value=request), self.assertRaises(ValueError):
                owner.dispatch(self.context, stream)
        self.context.new_page.assert_not_called()

    def test_transfer_registers_before_bytes(self):
        events = []

        def synthetic(page, source, selection, target, confirm):
            confirm()
            events.append('transfer')
            target.write_bytes(b'synthetic')

        target = self.root / 'output.part'
        with self.bridge(), patch.object(browser, 'acquire', side_effect=synthetic):
            owner.OwnerClient().download(['/book/12/abc', '星河', '', '星河'], target, lambda: events.append('intent'))
        self.assertEqual(['intent', 'transfer'], events)
        self.assertEqual(b'synthetic', target.read_bytes())


class CatalogTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        settings = patch.dict(os.environ, BOOKS_NOVELS_PROFILE_ROOT=temporary.name)
        settings.start()
        self.addCleanup(settings.stop)
        self.entries = {
            'top/weekvisit': [dict(nid=1, name='其他作品')],
            'top/monthvisit': dict(novels=[dict(id=2, title='月榜作品')]),
            'top/weekvote': dict(items=[dict(nid=2, name='月榜作品'), dict(nid=3, name='票榜作品')]),
        }
        for nid, name in [('2', '月榜作品'), ('3', '票榜作品'), ('4', '榜外作品')]:
            self.entries['novel/' + nid] = dict(name=name, authors=[dict(name='作者' + nid)],
                                                volumes=[dict(vid=21, name='第一卷')])
        for stub in (patch.object(browser, 'session', return_value=nullcontext(Mock())),
                     patch.object(browser, 'visit'), patch.object(browser, 'image', return_value=None)):
            stub.start()
            self.addCleanup(stub.stop)

    def search(self, query):
        with patch.object(browser, 'catalog', side_effect=lambda page, path: self.entries[path]) as api:
            result = handle('search', dict(source=LIGHT, query=query))
        self.calls = [call.args[1] for call in api.call_args_list]
        return result

    def test_monthly_and_votes_deduplicate_and_report_partial(self):
        del self.entries['top/weekvisit']
        result = self.search('作品')
        self.assertEqual(['月榜作品', '票榜作品'], [book['title'] for book in result['books']])
        self.assertIn('周访问榜暂不可用', result['message'])
        self.assertEqual(1, self.calls.count('novel/2'))

    def test_verified_off_chart_index_rechecks_by_id(self):
        self.assertTrue(self.search('4')['available'])
        self.assertEqual(['novel/4'], self.calls)
        self.entries = {'novel/4': self.entries['novel/4']}
        self.assertEqual('榜外作品', self.search('榜外')['books'][0]['title'])
        self.assertIn('novel/4', self.calls)
        self.assertEqual('榜外作品', self.search('作者4')['books'][0]['title'])
        self.entries.clear()
        self.assertFalse(self.search('榜外')['available'])
        self.assertFalse(self.search('其他')['available'])

    def test_unknown_scope_and_stale_title(self):
        self.assertEqual([], self.search('榜外')['books'])
        self.entries['novel/2']['name'] = '已改名'
        self.assertEqual([], self.search('月榜')['books'])
