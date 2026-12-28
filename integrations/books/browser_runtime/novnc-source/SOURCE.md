# KXO manual client — review candidate, not release approval

Target: `integrations/books/browser_runtime/novnc-rfb.bundle.js` alongside the joint manual_client.py for a4d87ca. This is not a blob in a4d87ca. After review the publisher must bind the actual integrated backend revision to the asset; do not substitute a filesystem fallback. Only the JS is needed at runtime. Ship this source kit with distributions, not via the manual channel.

## Inputs

- `meta.json`: https://registry.npmjs.org/@novnc/novnc/1.7.0 ; package repository https://github.com/novnc/noVNC , metadata gitHead `63107bd06d9e1f6136ff21aeda8cd62cbf0d433e` (not independently compared with Git).
- Unmodified corresponding ESM sources `novnc-1.7.0.tgz`: https://registry.npmjs.org/@novnc/novnc/-/novnc-1.7.0.tgz ; SHA256 `32689f18d6abe96bc6530828a6bd0b9ae33bda07c083a6575ed255b5a8f2e903`. build.mjs pins SHA512 SRI and verifies the npm registry ECDSA signature over name, version and SRI. Public key from https://registry.npmjs.org/-/npm/v1/keys , ID `SHA256:DhQ8wR5APBvFHLF/+Tc+AYvPOdTpcIDqOhxsBHRwC7U`. Registry signature, not independent publisher attestation.
- Node 16.20.2, macOS arm64. Existing MediaNexus package-lock.json `@esbuild/darwin-arm64` 0.21.5: https://registry.npmjs.org/@esbuild/darwin-arm64/-/darwin-arm64-0.21.5.tgz matched locked `sha512-DwqXqZyuk5AiWWf3UfLiRDJ5EDd49zg6O9wclZ7kUMv2WRFr4HKjXp/5t8JZ11QbQfUS6/cRCKGwYhtNAY88kQ==`. Its package/bin/esbuild matched the existing native executable SHA256 pinned in build.mjs. Builder not redistributed. No dependency install or lifecycle scripts.

## Sources and changes

noVNC core and local adaptations are available under MPL-2.0. Extract the accompanying source archive for package/AUTHORS, LICENSE.txt, docs/LICENSE.*, vendor/pako/LICENSE (MIT) and individual notices including core/crypto/des.js. The bundle embeds notices. Keep this kit, including the exact adaptation recipe build.mjs, available to recipients. No app assets, fonts or remote resources required.

The joint page has default-src 'none' without img-src. In fresh temporary sources build.mjs removes the Tight, TightPNG and JPEG offers/decoders and unused image URL queue path, forces the upstream canvas cursor fallback, and removes the connection URL log. No change to authentication, CSP or transport. Raw and ZRLE remain available; throughput and real server negotiation are not measured.

## Offline reproduction from this directory

```sh
shasum -a 256 -c SHA256SUMS
node build.mjs /absolute/path/to/MediaNexus/node_modules/@esbuild/darwin-arm64/bin/esbuild
node --experimental-vm-modules verify.mjs
shasum -a 256 -c SHA256SUMS
```

Expected bundle SHA256 `cd4f9c5d2b51728194271bf1d19d81a3c0d4102f2d8e53d2c28ebf2e04d4b6de`. Graph checks one ESM output, only local static inputs and no remaining imports. The VM reproduces the joint bootstrap with a synthetic endpoint, DOM and in-memory WebSocket; it does not exercise real browser CSP, x11vnc, OS input, relay or production login.
