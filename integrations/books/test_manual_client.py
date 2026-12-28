import subprocess
import unittest

from .browser_runtime.manual_client import PAGE, bootstrap


class ManualClientTests(unittest.TestCase):
    def test_only_explicit_completion_closes_with_4000(self):
        html = PAGE.decode()
        self.assertRegex(html, r'<button id="finish"[^>]* disabled')
        self.assertIn('完成登录', html)
        self.assertIn('<main id="desktop"', html)
        self.assertIn('src="/start.js"', html)
        script = bootstrap('127.0.0.1:0', 'synthetic').decode()
        self.assertNotIn('pagehide', script)
        harness = '''
const assert = require('node:assert/strict');
const run = new Function('document', 'WebSocket', 'RFB', require('node:fs').readFileSync(0, 'utf8'));
for (const mode of ['finish', 'disconnect', 'error', 'close', 'closing']) {
    const elements = {finish: new EventTarget(), notice: {}, desktop: {}};
    const button = elements.finish;
    button.disabled = true;
    const calls = [];
    let socket, rfb;
    class Channel extends EventTarget {
        static OPEN = 1;
        constructor() { super(); socket = this; this.readyState = Channel.OPEN; }
        close(code) { calls.push(code); this.readyState = 2; }
    }
    class Desktop extends EventTarget {
        constructor(target, channel) {
            super(); rfb = this;
            assert.equal(target, elements.desktop);
            assert.equal(channel, socket);
        }
        disconnect() {
            if (socket.readyState === Channel.OPEN) socket.close();
            calls.push('disconnect');
            this.dispatchEvent(new Event('disconnect'));
        }
    }
    run({getElementById: id => elements[id]}, Channel, Desktop);
    const click = () => button.dispatchEvent(new Event('click'));
    click();
    assert.deepEqual(calls, []);
    rfb.dispatchEvent(new Event('connect'));
    assert.equal(button.disabled, false);
    if (mode === 'disconnect') rfb.dispatchEvent(new Event('disconnect'));
    if (mode === 'closing') socket.readyState = 2;
    if (mode === 'close' || mode === 'error') socket.dispatchEvent(new Event(mode));
    click();
    socket.dispatchEvent(new Event('close'));
    rfb.dispatchEvent(new Event('connect'));
    click();
    assert.equal(button.disabled, true);
    assert.deepEqual(calls, mode === 'finish' ? [4000, 'disconnect'] : []);
    assert.match(elements.notice.textContent, mode === 'finish' ? /等待.*回执.*尚未验证/ : /交接未确认/);
}
'''
        subprocess.run(['node', '-e', harness], input=script.removeprefix("import RFB from '/rfb.js';"),
                       text=True, check=True, timeout=5)
