// Exercise the standalone HPP plugin against the same disposable service as Media.
import assert from 'node:assert/strict';
import { createHash, randomUUID } from 'node:crypto';
import { spawn } from 'node:child_process';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { pathToFileURL } from 'node:url';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';

const root = new URL(process.env.MDC_VALIDATION_URL);
assert.equal(root.protocol, 'http:');
assert.equal(root.hostname, '127.0.0.1');
const token = 'REPLACE_MOBILE_TOKEN';
const base = 'https://example.com/mdc';
function local(url) {
  assert.ok(url.startsWith(base + '/api/media/v1/swipe/'));
  return root.origin + url.slice(base.length);
}

async function check(url, headers) {
  assert.ok(url.startsWith(root.origin + '/api/media/v1/swipe/queue/'));
  const response = await fetch(url, { headers: { ...headers, Range: 'bytes=0-255' }, redirect: 'error' });
  assert.equal(response.status, 206);
  assert.equal((await response.arrayBuffer()).byteLength, 256);
  // The decoder sees only a loopback address. It never receives an account or session token.
  const relay = createServer(async (req, res) => {
    const signal = new AbortController();
    res.on('close', () => signal.abort());
    try {
      const request = { ...headers };
      if (req.headers.range) request.Range = req.headers.range;
      const media = await fetch(url, { headers: request, signal: signal.signal, redirect: 'error' });
      res.statusCode = media.status;
      for (const key of ['content-type', 'accept-ranges', 'content-range', 'content-length']) {
        if (media.headers.has(key)) res.setHeader(key, media.headers.get(key));
      }
      await pipeline(Readable.fromWeb(media.body), res);
    } catch { res.destroy(); }
  });
  relay.listen(0, '127.0.0.1');
  await once(relay, 'listening');
  try {
    const decoder = spawn('ffmpeg', ['-nostdin', '-v', 'error', '-protocol_whitelist', 'http,tcp',
      '-i', 'http://127.0.0.1:' + relay.address().port + '/', '-map', '0:v:0', '-frames:v', '2',
      '-an', '-progress', 'pipe:1', '-f', 'null', '-'], { timeout: 60000, stdio: ['ignore', 'pipe', 'ignore'] });
    let progress = '';
    decoder.stdout.on('data', chunk => { progress += chunk; });
    const [exit] = await once(decoder, 'close');
    assert.equal(exit, 0);
    assert.match(progress, /^frame=\s*2$/m);
  } finally {
    relay.close();
    relay.closeAllConnections();
  }
}

const paths = (await readFile(process.env.MDC_VALIDATION_RECEIPT, 'utf8')).trim().split('\n');
assert.equal(new Set(paths).size, 2);
for (const path of paths) await check(root.origin + path, { Authorization: 'Bearer ' + token });
console.log('Media local and OpenList streams decoded');

const data = new Map();
const { default: create } = await import(pathToFileURL(process.argv[2]));
const plugin = create({
  PluginError: Error, storage: data,
  crypto: { randomUUID, digest: (alg, value) => createHash(alg).update(value).digest() },
  http: { async fetch({ url, method, headers, body }) {
    const response = await fetch(local(url), { method, headers: { ...headers, 'Content-Type': 'application/json' },
      body: body ? JSON.stringify(body.json) : undefined, redirect: 'error' });
    return { status: response.status, ok: response.ok, data: await response.text() };
  } },
});
const ctx = { signal: { aborted: false } };
await plugin.auth.submit({ values: { base, token, library: 'MIX' } }, ctx);
let last;
try {
  const categories = await plugin.catalog.getCategories({}, ctx);
  const library = categories.find(category => category.label === '私人片库');
  const { items } = await plugin.catalog.list({ categoryId: library.id }, ctx);
  const mixed = await plugin.feed.list({}, ctx);
  assert.deepEqual(items.map(i => i.title).sort(), ['Test cloud', 'Test local']);
  assert.deepEqual(mixed.items.map(i => i.title).sort(), items.map(i => i.title).sort());
  for (const { id } of items) {
    const detail = await plugin.media.getDetail({ id }, ctx);
    const line = detail.playlists[0];
    const result = await plugin.media.resolvePlayback({
      mediaId: id, episodeId: line.episodes[0].id, playlistId: line.id, reason: 'refresh',
    }, ctx);
    last = result.streams[0];
    await check(local(last.url), last.headers);
  }
} finally {
  await plugin.auth.logout({}, ctx);
}
const revoked = await fetch(local(last.url), { headers: { ...last.headers, Range: 'bytes=0-1' } });
assert.equal(revoked.status, 401);
console.log('HPP local and OpenList streams decoded, logout verified');
