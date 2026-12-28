import io
import socket
import struct
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from . import assets, manual_client, manual_control
from .test_resident import frame


ROOT = Path(__file__).resolve().parent


class DisplayTests(unittest.TestCase):
    def test_pinned_client_kit_and_corruption(self):
        revision = 'b' * 40
        prefix = revision + ':integrations/books/browser_runtime/'
        touched = []

        def git(args, **kwargs):
            if 'rev-parse' in args:
                return (revision.encode() + b'\n') * 2
            self.assertEqual(args[-3:-1], ['cat-file', 'blob'])
            self.assertTrue(args[-1].startswith(prefix))
            name = args[-1][len(prefix):]
            touched.append(name)
            return (ROOT / name).read_bytes() if name != broken else b'corrupt'

        with patch.object(manual_client.subprocess, 'check_output', side_effect=git):
            broken = None
            self.assertEqual(manual_client.bundle(revision), (ROOT / 'novnc-rfb.bundle.js').read_bytes())
            self.assertIn('novnc-source/novnc-1.7.0.tgz', touched)
            for broken in ('novnc-rfb.bundle.js', 'novnc-source/novnc-1.7.0.tgz', 'novnc-source/build.mjs'):
                with self.assertRaises(ConnectionError):
                    manual_client.bundle(revision)

    def test_real_bundle_with_manual_bootstrap(self):
        script = (ROOT / 'novnc-source/verify.mjs').read_text()
        start = script.index('const start = new vm.SourceTextModule(')
        end = script.index('await start.link', start)
        entry = manual_client.bootstrap('127.0.0.1:12345', 'synthetic').decode()
        script = script[:start] + 'const start = new vm.SourceTextModule(`' + entry + 'export {desktop};`, {context});\n' + script[end:]
        script = script.replace('context.window = context;', '''
context.window = context;
const finish = Object.assign(new EventTarget(), {disabled:true});
const elements = {finish, notice:{}, desktop:element()};
context.document.getElementById = id => elements[id];
const closeCodes = [];
const events = new EventTarget();
const closed = Channel.prototype.close;
Channel.prototype.addEventListener = events.addEventListener.bind(events);
Channel.prototype.close = function(code) { closeCodes.push(code); this.readyState = Channel.CLOSING; };''')
        script = script.replace('pagehide();', '''
assert.equal(finish.disabled, false);
assert.deepEqual(closeCodes, []);
if (process.argv[2] === 'finish') {
    finish.dispatchEvent(new Event('click'));
    assert.equal(finish.disabled, true);
    assert.equal(socket.readyState, Channel.CLOSING);
}
pagehide?.();
closed.call(socket);
events.dispatchEvent(new Event('close'));
assert.equal(finish.disabled, true);
assert.deepEqual(closeCodes, process.argv[2] === 'finish' ? [4000] : []);
console.log('CHECKED:', process.argv[2]);''')
        for action in ('finish', 'pagehide'):
            with self.subTest(action=action):
                result = subprocess.run(['node', '--experimental-vm-modules', '--input-type=module', '-', action],
                                        input=script, text=True, cwd=ROOT, capture_output=True, timeout=6)
                self.assertEqual(result.returncode, 0, result.stderr[-850:])
                self.assertIn('CHECKED: ' + action, result.stdout)
                self.assertIn('PASS:', result.stdout)

    def test_close_is_not_an_implicit_detach(self):
        for code in (b'', b'\x03\xe8', b'\x03\xe9', b'\x0f\xa0'):
            source, destination = socket.socketpair()
            with source, destination:
                source.sendall(frame(0x88, code))
                if code == b'\x0f\xa0':
                    self.assertIsNone(manual_client.browser_frame(destination))
                else:
                    with self.assertRaises(ConnectionError):
                        manual_client.browser_frame(destination)

    def test_rfb_smoke_rejects_removed_encodings(self):
        for codec in (16, 0, 7, -260, 21):
            stream = b'RFB 003.008\n\1\1' + bytes(4) + struct.pack('!HHB', 1280, 800, 32) + bytes(19)
            stream += struct.pack('!BBHHHHHi', 0, 0, 1, 0, 0, 1, 1, codec)
            stream += (struct.pack('!I', 4) if codec == 16 else b'') + bytes(4)
            client = Mock(recv=io.BytesIO(stream).read)
            if codec in (16, 0):
                self.assertEqual(manual_control.negotiate(client), 'ZRLE' if codec else 'RAW')
            else:
                with self.assertRaisesRegex(ValueError, 'encoding'):
                    manual_control.negotiate(client)

    def test_unverified_package_rejected_before_build(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'desktop'
            reply = io.BytesIO(b'invalid')
            reply.geturl = lambda: assets.UBUNTU + next(iter(assets.DESKTOP))
            with patch.object(assets.urllib.request, 'urlopen', return_value=reply), self.assertRaisesRegex(ValueError, 'package'):
                assets.prepare_desktop(root)
            self.assertFalse(list(root.iterdir()))
