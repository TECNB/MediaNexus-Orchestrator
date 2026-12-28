import io
import json
import sys
import unittest
from contextlib import contextmanager, nullcontext
from types import SimpleNamespace
from unittest.mock import Mock, patch

from .. import manga
from . import checks, runtime


class LifetimeTests(unittest.TestCase):
    def test_owner_keeps_one_context_and_closes_request_pages(self):
        events = []
        context = Mock()
        startup = Mock(context=context)
        startup.evaluate.return_value = 42
        status, search, rejected = Mock(), Mock(), Mock()
        context.new_page.side_effect = [status, search, rejected]

        @contextmanager
        def lifetime(name, value):
            events.append(name)
            try:
                yield value
            finally:
                events.append('close ' + name)

        def listen(endpoint, handler):
            self.assertEqual(events, ['lease', 'context'])
            for action, value, expected in [('health', None, True), ('status', None, {'available': True}),
                                            ('search', '合成', {'books': []})]:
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

        api = SimpleNamespace(sync_playwright=lambda: nullcontext(Mock()))
        with patch.dict(sys.modules, {'playwright': Mock(), 'playwright.sync_api': api}), \
                patch.object(runtime, 'handoff', return_value=lifetime('lease', object())), \
                patch.object(manga, 'browser_page', return_value=lifetime('context', startup)) as launch, \
                patch.object(manga, 'session', side_effect=AssertionError('unexpected relaunch')), \
                patch.object(manga, 'check_login', side_effect=[None, checks.Failure('LOGIN_REQUIRED')]), \
                patch.object(manga, 'search', return_value={'books': []}) as lookup, \
                patch.object(runtime, 'endpoint', return_value=None), \
                patch.object(runtime.owner, 'serve_socket', side_effect=listen), self.assertRaises(SystemExit):
            runtime.serve('KXO')
        launch.assert_called_once()
        lookup.assert_called_once_with(search, '合成')
        self.assertEqual(context.new_page.call_count, 3)
        self.assertEqual(events, ['lease', 'context', 'close context', 'close lease'])
