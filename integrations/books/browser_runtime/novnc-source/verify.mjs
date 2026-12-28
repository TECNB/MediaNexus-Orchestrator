import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const bytes = readFileSync('novnc-rfb.bundle.js');
assert(bytes.length > 0 && bytes.length < 4 * 1024 * 1024);
const frames = [];
const endpoint = 'ws://127.0.0.1:12345/synthetic';
let socket, pagehide, pixel;
class Channel {
    static CONNECTING = 0; static OPEN = 1; static CLOSING = 2; static CLOSED = 3;
    readyState = 0; protocol = ''; binaryType = ''; onerror = null; onmessage = null; onopen = null;
    constructor(url, protocols) {
        assert.equal(url, endpoint);
        assert.equal(socket, undefined);
        assert.equal(protocols.length, 0);
        socket = this;
    }
    send(data) { frames.push(Buffer.from(data)); }
    close() { this.readyState = 3; }
    receive(data) { this.onmessage({data: Uint8Array.from(data).buffer}); }
}
class Observer { observe() {} disconnect() {} unobserve() {} }
const element = () => ({
    style: {}, width: 0, height: 0, appendChild(child) { child.parentNode = this; }, removeChild() {}, remove() {},
    addEventListener() {}, removeEventListener() {}, setAttribute() {},
    getBoundingClientRect: () => ({width: 50, height: 50}),
    getContext: () => ({clearRect() {}, putImageData(image) { pixel = [...image.data]; }, drawImage() {}}),
});
const context = vm.createContext({
    WebSocket: Channel, MutationObserver: Observer, ResizeObserver: Observer,
    navigator: {userAgent:'synthetic', platform:'test'}, isSecureContext:true,
    document: {...element(), body:element(), documentElement:element(), createElement:element, contains:()=>true},
    addEventListener(name, callback) { if (name === 'pagehide') pagehide = callback; },
    removeEventListener() {}, requestAnimationFrame() {}, setTimeout() {}, clearTimeout() {},
    CustomEvent: class { constructor(type) { this.type = type; } }, ImageData:class { constructor(data) { this.data = data; } },
    TextDecoder, TextEncoder, console,
}, {codeGeneration:{strings:false, wasm:false}});
context.window = context;
const rfb = new vm.SourceTextModule(bytes.toString(), {context});
assert.deepEqual(rfb.dependencySpecifiers, []);
await rfb.link(() => assert.fail('unexpected import'));
const start = new vm.SourceTextModule(`import RFB from '/rfb.js'; const desktop=new RFB(document.body,'${endpoint}');
    desktop.scaleViewport=true; addEventListener('pagehide',()=>desktop.disconnect(),{once:true}); export {desktop};`, {context});
await start.link(path => { assert.equal(path, '/rfb.js'); return rfb; });
await start.evaluate({timeout:2000});
assert.equal(start.namespace.desktop.scaleViewport, true);
assert.equal(socket.binaryType, 'arraybuffer');
socket.readyState = 1;
socket.onopen();
socket.receive(Buffer.from('RFB 003.008\n'));
assert.equal(frames.shift().toString(), 'RFB 003.008\n');
socket.receive([1, 1]);
assert.deepEqual([...frames.shift()], [1]);
socket.receive([0, 0, 0, 0]);
assert.deepEqual([...frames.shift()], [1]);
socket.receive([0, 2, 0, 2, 32, 24, 0, 1, 0, 255, 0, 255, 0, 255, 16, 8, 0, 0, 0, 0, 0, 0, 0, 0]);
const offer = frames.find(frame => frame[0] === 2);
const codecs = Array.from({length:offer.readUInt16BE(2)}, (_, index) => offer.readInt32BE(4 + index * 4));
assert(codecs.includes(0) && codecs.includes(16));
assert(!codecs.some(codec => [7, -260, 21].includes(codec)));
socket.receive([0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0, 12, 34, 56, 0]);
assert.deepEqual(pixel, [12, 34, 56, 255]);
pagehide();
assert.equal(socket.readyState, 3);
console.log('PASS: closed ESM, manual bootstrap, RFB 3.8, CSP codec offer, pagehide');
