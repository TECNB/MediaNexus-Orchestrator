import assert from 'node:assert/strict';
import { createHash, verify } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync, mkdtempSync, rmSync } from 'node:fs';
import { resolve } from 'node:path';

const text = path => readFileSync(path, 'utf8');
const digest = path => createHash('sha256').update(readFileSync(path)).digest('hex');
const builder = resolve(process.argv[2]);
assert.equal(digest(builder), 'b81b084018b48549fced4d72ac6a9d820aec907aff4ec546aef4a8703fee8dcc');
const archive = resolve('novnc-1.7.0.tgz');
const integrity = 'sha512-ucEJOx4T2avIRCleodk7YobZj5O2Ga2AeLfQ69A/yjG9HHba2+PDgwSkN3FttrmG+70ZGx21sElNFouK13RzyA==';
const key = Buffer.from('MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEY6Ya7W++7aUPzvMTrezH6Ycx3c+HOKYCcNGybJZSCJq/fd7Qa8uuAKtdIkUQtQiEKERhAmE5lMMJhP8OkDOa2g==', 'base64');
const signature = Buffer.from(JSON.parse(text('meta.json')).dist.signatures[0].sig, 'base64');
assert(verify('sha256', Buffer.from('@novnc/novnc@1.7.0:' + integrity), {key, format:'der', type:'spki'}, signature));
assert.equal('sha512-' + createHash('sha512').update(readFileSync(archive)).digest('base64'), integrity);

const work = mkdtempSync('.build-');
const source = path => `${work}/package/${path}`;
const output = 'novnc-rfb.bundle.js';
function replace(path, pattern, replacement, count = 1) {
    const original = text(source(path));
    assert.equal(original.match(pattern)?.length, count);
    writeFileSync(source(path), original.replace(pattern, replacement));
}
try {
    execFileSync('tar', ['-xzf', archive, '-C', work]);
    replace('core/rfb.js', /^.*(?:import (?:Tight|TightPNG|JPEG)Decoder |this\._decoders\[encodings\.encoding(?:Tight|TightPNG|JPEG)\]|encs\.push\(encodings\.encoding(?:Tight|TightPNG|JPEG)\)).*\n/gm, '', 9);
    replace('core/rfb.js', /^.*Log.Info\(`connecting to .*\n/gm, '');
    replace('core/util/browser.js', /let _supportsCursorURIs = false;[\s\S]*?export const supportsCursorURIs = _supportsCursorURIs;/g, 'export const supportsCursorURIs = false;');
    replace('core/display.js', /    imageRect\([\s\S]*?\n    }\n/g, '');
    replace('core/display.js', /case 'img':[\s\S]*?case 'frame':/g, "case 'frame':");
    replace('core/util/cursor.js', / else \{\n +let url = this\._canvas\.toDataURL\(\);[\s\S]*?\n        }/g, '');
    execFileSync(builder, ['package/core/rfb.js', '--bundle', '--format=esm', '--platform=browser', '--legal-comments=inline', '--log-level=warning', '--metafile=graph.json', `--outfile=${output}`], {cwd:work, env:{}});
    const graph = JSON.parse(text(`${work}/graph.json`));
    assert.deepEqual(Object.keys(graph.outputs), [output]);
    assert.deepEqual(graph.outputs[output].exports, ['default']);
    assert.deepEqual(graph.outputs[output].imports, []);
    const notices = ['AUTHORS','LICENSE.txt','docs/LICENSE.MPL-2.0','docs/LICENSE.BSD-2-Clause','docs/LICENSE.BSD-3-Clause','vendor/pako/LICENSE'].map(path => path + '\n' + text(source(path)));
    for (const [path, input] of Object.entries(graph.inputs)) {
        assert(/^package\/(core|vendor\/pako)\/[\w/.-]+\.js$/.test(path) && !path.includes('..'));
        assert(input.imports.every(item => !item.external && item.kind === 'import-statement' && Object.hasOwn(graph.inputs, item.path)));
        const header = text(`${work}/${path}`).match(/^\s*(?:\/\*[\s\S]*?\*\/\s*)+/)?.[0];
        if (header) notices.push(path + '\n' + header);
    }
    const banner = ['noVNC 1.7.0 (MPL-2.0), adapted for restricted CSP. Corresponding source: accompanying novnc-1.7.0.tgz + build.mjs.', ...notices].join('\n').replace(/^/gm, '// ');
    const code = text(`${work}/${output}`);
    assert(!/\b(?:import\s*\(|fetch\s*\(|XMLHttpRequest|importScripts|new (?:Worker|SharedWorker|Image|Function)\(|eval\s*\()|\.src\s*=/.test(code));
    writeFileSync(output, banner + '\n' + code);
    writeFileSync('graph.json', JSON.stringify(graph, null, 2) + '\n');
    console.log(Object.keys(graph.inputs).length, digest(output));
} finally {
    rmSync(work, {recursive:true, force:true});
}
