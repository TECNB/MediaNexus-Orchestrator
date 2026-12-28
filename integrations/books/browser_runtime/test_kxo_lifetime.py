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
    def test_owner_keeps_one_context_and_closes_request_pages(self):
        events = []
        context = Mock()
        startup = Mock(context=context)
        startup.evaluate.return_value = 42
        status, search, rejected = Mock(), Mock(), Mock()
        context.new_page.side_effect = [startup, status, search, rejected]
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
            handler = lambda stream: runtime.kxo_dispatch(stream, current, gate=gate)
            self.assertEqual(events, ['lease', 'context'])
            display, begin, complete, pause = control.bind.call_args.args
            self.assertEqual(display, ':synthetic')
            self.assertTrue(complete(begin()))
            for action, value, expected in [('health', None, True), ('status', None, {'available': True}),
                                            ('search', runtime.KXO_PROBE_QUERY, catalog)]:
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
        api = SimpleNamespace(sync_playwright=lambda: nullcontext(engine))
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
        lookup.assert_called_once_with(search, runtime.KXO_PROBE_QUERY)
        self.assertEqual(context.new_page.call_count, 4)
        self.assertEqual(events, ['lease', 'context', 'close context', 'close lease'])
