import io
import json
import os
import socket
import subprocess
import unittest
from contextlib import nullcontext, redirect_stderr, redirect_stdout
from types import SimpleNamespace
from unittest.mock import Mock, patch

from ..manga.test_account_probe import Page, dispatch
from . import bridge, checks, handoff, runtime


class ReceiptTests(unittest.TestCase):
    def probe(self, source, replies):
        path = Mock()
        path.lstat.return_value = SimpleNamespace(st_mode=0o140600, st_uid=os.geteuid())
        connection = Mock()
        connection.makefile.side_effect = [nullcontext(Mock(readline=Mock(return_value=json.dumps(reply).encode() + b'\n')))
                                           for reply in replies]
        output = io.StringIO()
        with patch.object(bridge, 'endpoint', return_value=path), \
                patch.object(socket, 'socket', return_value=nullcontext(connection)), redirect_stdout(output), \
                self.assertRaises(SystemExit) as caught:
            runtime.probe(source)
        self.assertEqual(caught.exception.code, 1)
        return output.getvalue()

    def report(self, source, text, code='LOGIN_REQUIRED'):
        output = io.StringIO()
        result = subprocess.CompletedProcess([], 1, text.encode(), b'ignored')
        with patch.object(subprocess, 'run', return_value=result), redirect_stdout(output), \
                self.assertRaises(checks.Failure) as caught:
            handoff.verify_handoff('synthetic', source)
        self.assertEqual(caught.exception.code, code)
        self.assertNotIn('ignored', output.getvalue())
        return output.getvalue()

    def test_owner_to_handoff(self):
        page = Page()
        page.controls['/my.php'] = '登入'
        with patch.dict(os.environ, BOOKS_BROWSER_SOURCE='KXO'), redirect_stderr(io.StringIO()):
            failure = dispatch(page, 'status')
        report = self.report('KXO', self.probe('KXO', [failure]))
        self.assertIn('BROWSER_PROBE_FAILED KXO LOGIN LOGIN_REQUIRED\n', report)
        self.assertIn('KXO_LOGIN_REJECTED LOGIN ACCOUNT_CONTROL_CONFLICT\n', report)
        page.field.press.assert_not_called()

    def test_search_rejection_stays_on_business_channel(self):
        page = Page()
        page.controls['/'] = '登入'
        with patch.dict(os.environ, BOOKS_BROWSER_SOURCE='KXO'), redirect_stderr(io.StringIO()):
            failure = dispatch(page, 'search')
        self.assertEqual(failure, dict(ok=False, code='LOGIN_REQUIRED', kxo_stage='SEARCH', kxo_detail='HOME_CONTROL'))
        page.field.press.assert_not_called()

    def test_invalid_ipc_and_source(self):
        reply = dict(ok=False, code='LOGIN_REQUIRED', kxo_stage='LOGIN', kxo_detail='ACCOUNT_CONTROL')
        for source, changes in [('ZLIBRARY', {}), ('KXO', dict(kxo_stage='SEARCH')), ('KXO', dict(kxo_detail=[])),
                                ('KXO', dict(kxo_detail='HOME_CONTROL')), ('KXO', dict(kxo_detail='ignored')),
                                ('KXO', dict(code='CHALLENGE')), ('KXO', dict(extra=True))]:
            packet = dict(reply, **changes)
            text = self.probe(source, [packet])
            self.assertEqual(text, 'BROWSER_PROBE_FAILED LOGIN ' + packet['code'] + '\n')
        with patch.dict(os.environ, BOOKS_BROWSER_SOURCE='ZLIBRARY'), redirect_stderr(io.StringIO()):
            page = Page()
            page.reject = 'password'
            self.assertEqual(dispatch(page, 'status'), {'ok': False, 'code': 'LOGIN_REQUIRED'})

    def test_untrusted_output_is_not_forwarded(self):
        generic = 'BROWSER_PROBE_FAILED LOGIN LOGIN_REQUIRED\n'
        detail = 'KXO_LOGIN_REJECTED LOGIN ACCOUNT_CONTROL\n'
        for source, suffix in [('ZLIBRARY', detail), ('KXO', detail * 2), ('KXO', detail.replace('LOGIN ', 'SEARCH ')),
                               ('KXO', detail.replace('ACCOUNT', 'HOME')), ('KXO', detail + 'ignored\n'),
                               ('KXO', detail.replace('CONTROL', 'ignored'))]:
            report = self.report(source, generic + suffix)
            self.assertNotIn('KXO_LOGIN_REJECTED', report)
            self.assertIn(f'BROWSER_PROBE_FAILED {source} LOGIN LOGIN_REQUIRED', report)
        self.assertNotIn('KXO_LOGIN_REJECTED', self.report('KXO', generic.replace('LOGIN_REQUIRED', 'CHALLENGE') + detail,
                                                         'CHALLENGE'))
