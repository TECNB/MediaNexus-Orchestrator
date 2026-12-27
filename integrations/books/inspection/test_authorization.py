import json
import multiprocessing
import os
import secrets
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from . import authorization as auth
from . import broker, epub


def successor():
    return dict(accessToken=secrets.token_hex(), refreshToken=secrets.token_hex(), expires=7200)


def provision(root):
    private = root / 'private'
    private.mkdir(mode=0o700)
    os.environ['BOOKS_AUTH_ROOT'] = str(private)
    auth.store('komga.json', dict(key=secrets.token_hex()))
    now = int(time.time())
    auth.store('grimmory.json', dict(accessToken=secrets.token_hex(), refreshToken=secrets.token_hex(),
                                     accessUntil=now + 7200, refreshUntil=now + 30 * 86400, refreshAfter=now - 1))


def contender(start, count, results):
    def rotate(*args):
        with count.get_lock():
            count.value += 1
        time.sleep(0.1)
        return successor()

    with patch.object(auth, 'exchange', side_effect=rotate):
        start.wait(5)
        results.put(epub.digest(auth.access('127.0.0.1', 6060)))


class AuthorizationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        environment = patch.dict(os.environ, BOOKS_GRIMMORY_USER_ID='17', BOOKS_GRIMMORY_HOST='127.0.0.1')
        environment.start()
        self.addCleanup(environment.stop)
        provision(Path(temporary.name).resolve())
        self.pair = auth.read('grimmory.json')
        self.session = auth.Session('GRIMMORY', '127.0.0.1', 6060)

    def test_processes_rotate_once(self):
        auth.store('grimmory.json', dict(self.pair, accessUntil=0))
        context = multiprocessing.get_context('spawn')
        start, count, results = context.Event(), context.Value('i', 0), context.Queue()
        workers = [context.Process(target=contender, args=(start, count, results)) for _ in range(3)]
        for worker in workers:
            worker.start()
        start.set()
        for worker in workers:
            worker.join(10)
            if worker.is_alive():
                worker.kill()
                worker.join()
            self.assertEqual(worker.exitcode, 0)
        self.assertEqual(count.value, 1)
        self.assertEqual({results.get(timeout=1) for _ in workers}, {epub.digest(auth.read('grimmory.json')['accessToken'])})

    def test_maintenance_and_rotation_contract(self):
        updated = successor()
        with patch.object(auth, 'exchange', return_value=updated) as transport:
            broker.main('maintain')
            transport.assert_not_called()
            auth.store('grimmory.json', dict(self.pair, refreshUntil=int(time.time()) + 86400))
            broker.main('maintain')
            broker.main('maintain')
            self.assertEqual(transport.call_count, 1)
            args = transport.call_args.args
            self.assertEqual(args[:4], ('127.0.0.1', 6060, 'POST', '/api/v1/auth/refresh'))
            self.assertEqual(set(args[4]), {'Content-Type', 'Accept'})
            self.assertTrue(json.loads(args[6]) == {'refreshToken': self.pair['refreshToken']})
            saved = auth.read('grimmory.json')
            self.assertTrue(all(saved[field] == updated[field] for field in ('accessToken', 'refreshToken')))
            self.assertGreater(saved['refreshAfter'], time.time() + 110)
            self.assertGreater(saved['refreshUntil'], time.time() + 29 * 86400)
            self.assertEqual((auth.private_root() / 'grimmory.json').stat().st_mode & 0o777, 0o600)

    def test_lost_response_and_process_interruption_never_replay(self):
        for failure in (TimeoutError(), SystemExit(), auth.Denied(401), auth.Denied(403)):
            auth.store('grimmory.json', dict(self.pair, accessUntil=0))
            with patch.object(auth, 'exchange', side_effect=failure) as transport:
                with self.assertRaises((auth.Reauthorize, SystemExit)):
                    auth.access('127.0.0.1', 6060)
                self.assertTrue(auth.read('grimmory.json') == {'pending': True})
                with self.assertRaises(auth.Reauthorize):
                    broker.main('maintain')
                self.assertEqual(transport.call_count, 1)

    def test_get_401_rotates_once_and_rechecks_identity(self):
        replies = [{'id': 17}, auth.Denied(401), successor(), {'id': 17}, auth.Denied(401)]
        with patch.object(auth, 'exchange', side_effect=replies) as transport:
            with self.assertRaises(auth.Denied):
                self.session.request('GET', '/api/v1/libraries/7', 200)
            self.assertEqual([call.args[2] for call in transport.call_args_list], ['GET', 'GET', 'POST', 'GET', 'GET'])

    def test_rotated_bearer_used_only_after_identity_check(self):
        updated = successor()
        replies = [{'id': 17}, auth.Denied(401), updated, {'id': 17}, {'id': 7}]
        with patch.object(auth, 'exchange', side_effect=replies) as transport:
            self.assertEqual(self.session.request('GET', '/api/v1/libraries/7', 200), {'id': 7})
            calls = transport.call_args_list
            self.assertEqual([call.args[3] for call in calls[2:]],
                             ['/api/v1/auth/refresh', '/api/v1/users/me', '/api/v1/libraries/7'])
            self.assertTrue(all(call.args[4]['Authorization'] == 'Bearer ' + updated['accessToken'] for call in calls[3:]))

    def test_successor_commit_failure_keeps_pending(self):
        auth.store('grimmory.json', dict(self.pair, accessUntil=0))
        replace = os.replace

        def interrupt(source, destination):
            if auth.read('grimmory.json').get('pending'):
                raise OSError()
            replace(source, destination)

        with patch.object(auth.os, 'replace', side_effect=interrupt), patch.object(auth, 'exchange', return_value=successor()) as transport:
            for _ in range(2):
                with self.assertRaises(auth.Reauthorize):
                    auth.access('127.0.0.1', 6060)
            self.assertEqual(transport.call_count, 1)
            self.assertTrue(auth.read('grimmory.json') == {'pending': True})

    def test_wrong_identity_forbidden_and_write_not_replayed(self):
        with patch.object(auth, 'exchange', return_value={'id': 18}) as transport:
            with self.assertRaises(epub.InvalidBook):
                self.session.request('GET', '/api/v1/libraries/7', 200)
            self.assertEqual(transport.call_count, 1)
        for method, status in [('GET', 403), ('PUT', 401), ('PUT', 403)]:
            session = auth.Session('GRIMMORY', '127.0.0.1', 6060)
            with patch.object(auth, 'exchange', side_effect=[{'id': 17}, auth.Denied(status)]) as transport:
                with self.assertRaises(auth.Denied):
                    session.request(method, '/api/v1/libraries/7', 200)
                self.assertEqual(transport.call_count, 2)

    def test_expiry_not_before_and_storage_permissions(self):
        with patch.object(auth, 'exchange') as transport:
            for changes in [dict(refreshUntil=0), dict(accessUntil=0, refreshAfter=int(time.time()) + 120)]:
                auth.store('grimmory.json', dict(self.pair, **changes))
                with self.assertRaises((epub.InvalidBook, auth.Reauthorize)):
                    auth.access('127.0.0.1', 6060)
            path = auth.private_root() / 'grimmory.json'
            path.chmod(0o644)
            with self.assertRaises(epub.InvalidBook):
                auth.read(path.name)
            path.unlink()
            path.symlink_to('komga.json')
            with self.assertRaises(OSError):
                auth.read(path.name)
            path.parent.chmod(0o750)
            with self.assertRaises(epub.InvalidBook):
                auth.private_root()
            transport.assert_not_called()
