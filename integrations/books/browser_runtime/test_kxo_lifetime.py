import io
import json
import os
import sys
import unittest
from contextlib import contextmanager, nullcontext
from types import SimpleNamespace
from unittest.mock import Mock, patch

from .. import manga
from . import checks, runtime


class LifetimeTests(unittest.TestCase):
    def prepare(self, context):
        api = SimpleNamespace(Error=TimeoutError)
        with patch.dict(sys.modules, {'playwright': Mock(), 'playwright.sync_api': api}):
            runtime.prepare_kxo_desktop(context)

    def test_empty_context_creates_only_one_landing_page(self):
        context = Mock(pages=[])
        page = context.new_page.return_value
        page.url = 'about:blank'
        page.evaluate.return_value = 42
        self.prepare(context)
        context.new_page.assert_called_once_with()
        page.goto.assert_called_once_with('https://kxo.moe/my.php', wait_until='domcontentloaded', timeout=5000)

    def test_existing_login_or_challenge_is_not_replaced(self):
        for url in ('https://kxo.moe/login', 'https://kxo.moe/my.php', 'https://kxo.moe/challenge'):
            blank = Mock(url='about:blank')
            existing = Mock(url=url)
            existing.evaluate.return_value = 42
            context = Mock(pages=[existing, blank])
            self.prepare(context)
            context.new_page.assert_not_called()
            existing.bring_to_front.assert_called_once_with()
            for page in context.pages:
                page.goto.assert_not_called()
                page.close.assert_not_called()

    def test_multiple_occupied_tabs_keep_focus(self):
        pages = [Mock(url='https://kxo.moe/login'), Mock(url='https://kxo.moe/challenge')]
        pages[0].evaluate.return_value = 42
        self.prepare(Mock(pages=pages))
        for page in pages:
            page.goto.assert_not_called()
            page.bring_to_front.assert_not_called()

    def test_owner_keeps_one_context_and_closes_request_pages(self):
        events = []
        context = Mock()
        startup = Mock(context=context, url='about:blank')
        context.pages = [startup, Mock(url='chrome://newtab/')]
        startup.evaluate.return_value = 42
        startup.goto.side_effect = TimeoutError('offline')
        status, search, rejected = Mock(), Mock(), Mock()
        context.new_page.side_effect = [status, search, rejected]
        control = Mock()
        control.snapshot.return_value = (True, True)
        control.bind.return_value = nullcontext()

        @contextmanager
        def lifetime(name, value):
            events.append(name)
            try:
                yield value
            finally:
                events.append('close ' + name)

        def listen(endpoint, current, gate):
            self.assertIs(current, context)
            startup.goto.assert_called_once_with('https://kxo.moe/my.php', wait_until='domcontentloaded', timeout=5000)
            startup.bring_to_front.assert_called_once_with()
            startup.close.assert_not_called()
            context.pages[1].goto.assert_not_called()
            self.assertEqual(gate.phase, 'paused')
            handler = lambda stream: runtime.kxo_dispatch(stream, current, gate=gate)
            self.assertEqual(events, ['lease', 'context'])
            display, begin, complete, pause = control.bind.call_args.args
            self.assertEqual(display, ':synthetic')
            self.assertTrue(complete(begin()))
            for action, value, expected in [('health', None, True), ('status', None, {'available': True}),
                                            ('search', '合成', catalog)]:
                packet = json.dumps([action, value]).encode() + b'\n'
                stream = io.BytesIO(packet)
                handler(stream)
                self.assertEqual(json.loads(stream.getvalue()[len(packet):]), {'ok': True, 'result': expected})
            with self.assertRaises(checks.Failure):
                handler(io.BytesIO(b'["status",null]\n'))
            with self.assertRaises(ValueError):
                handler(io.BytesIO(b'["download",null]\n'))
            for page in (status, search, rejected):
                page.set_default_timeout.assert_called_once_with(10000)
                page.close.assert_called_once_with()
            self.assertEqual(events, ['lease', 'context'])
            raise SystemExit(0)

        catalog = {'books': [{'bookId': '42', 'title': '合成'}]}
        engine = Mock()
        launch = engine.chromium.launch_persistent_context
        launch.return_value = lifetime('context', context)
        api = SimpleNamespace(sync_playwright=lambda: nullcontext(engine), Error=TimeoutError)
        with patch.dict(sys.modules, {'playwright': Mock(), 'playwright.sync_api': api}), \
                patch.object(runtime, 'handoff', return_value=lifetime('lease', object())), \
                patch.object(runtime, 'display', return_value=patch.dict(os.environ, DISPLAY=':synthetic')), \
                patch.object(manga, 'session', side_effect=AssertionError('unexpected relaunch')), \
                patch.object(manga, 'check_login', side_effect=[None, checks.Failure('LOGIN_REQUIRED')]), \
                patch.object(manga, 'search', return_value=catalog) as lookup, \
                patch.object(runtime, 'endpoint', return_value=None), \
                patch.object(runtime, 'kxo_socket', side_effect=listen), self.assertRaises(SystemExit):
            runtime.serve('KXO', control=control)
        launch.assert_called_once()
        self.assertIs(launch.call_args.kwargs['headless'], False)
        self.assertIs(launch.call_args.kwargs['chromium_sandbox'], True)
        self.assertEqual(launch.call_args.kwargs['proxy'], {'server': 'http://books-egress:3128'})
        context.route.assert_called_once_with('**/*', runtime.kxo_route)
        lookup.assert_called_once_with(search, '合成')
        self.assertEqual(context.new_page.call_count, 3)
        self.assertEqual(events, ['lease', 'context', 'close context', 'close lease'])
