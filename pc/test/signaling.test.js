import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { WebSocket } from 'ws';
import { createCamXServer, loadOrCreateToken } from '../src/server.js';

const TOKEN = 'test-token-123';

function rawConnect(port, pathName) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}${pathName}`);
    ws.once('open', () => resolve(ws));
    ws.once('error', (error) => reject(error));
    ws.once('unexpected-response', (_req, res) => {
      res.resume();
      reject(Object.assign(new Error(`HTTP ${res.statusCode}`), { statusCode: res.statusCode }));
    });
  });
}

async function setup(t, options = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'camx-test-'));
  const publicDir = path.join(dir, 'public');
  const dataDir = path.join(dir, 'data');
  fs.mkdirSync(publicDir);
  fs.writeFileSync(path.join(publicDir, 'index.html'), '<!doctype html><title>CamX test</title>');
  fs.writeFileSync(path.join(publicDir, 'app.js'), 'console.log("ok");');
  fs.writeFileSync(path.join(dir, 'secret.txt'), 'no deberías leer esto');

  const app = createCamXServer({
    host: '127.0.0.1',
    port: 0,
    token: TOKEN,
    publicDir,
    dataDir,
    ...options,
  });
  const info = await app.start();
  const sockets = new Set();

  t.after(async () => {
    for (const ws of sockets) {
      try {
        ws.terminate();
      } catch {
        // Ya estaba cerrado.
      }
    }
    await app.close();
    fs.rmSync(dir, { recursive: true, force: true });
  });

  async function connect(role, token = TOKEN) {
    const ws = new WebSocket(
      `ws://127.0.0.1:${info.port}/ws?role=${role}&token=${encodeURIComponent(token)}`,
    );
    sockets.add(ws);

    const pending = [];
    const waiters = [];
    ws.on('message', (raw) => {
      let message;
      try {
        message = JSON.parse(raw.toString());
      } catch {
        return;
      }
      if (waiters.length > 0) waiters.shift()(message);
      else pending.push(message);
    });

    const closed = new Promise((resolve) => {
      ws.once('close', (code, reason) => resolve({ code, reason: reason.toString() }));
    });

    await new Promise((resolve, reject) => {
      ws.once('open', resolve);
      ws.once('error', reject);
      ws.once('unexpected-response', (_req, res) => {
        res.resume();
        reject(Object.assign(new Error(`HTTP ${res.statusCode}`), { statusCode: res.statusCode }));
      });
    });

    return {
      ws,
      closed,
      next(timeoutMs = 2000) {
        if (pending.length > 0) return Promise.resolve(pending.shift());
        return new Promise((resolve, reject) => {
          const timer = setTimeout(() => {
            const index = waiters.indexOf(onMessage);
            if (index >= 0) waiters.splice(index, 1);
            reject(new Error(`Timeout esperando mensaje (${role})`));
          }, timeoutMs);
          const onMessage = (message) => {
            clearTimeout(timer);
            resolve(message);
          };
          waiters.push(onMessage);
        });
      },
      expectNoMessage(ms = 150) {
        if (pending.length > 0) {
          return Promise.reject(new Error(`Mensaje inesperado: ${JSON.stringify(pending.shift())}`));
        }
        return new Promise((resolve, reject) => {
          const timer = setTimeout(() => {
            const index = waiters.indexOf(onMessage);
            if (index >= 0) waiters.splice(index, 1);
            resolve();
          }, ms);
          const onMessage = (message) => {
            clearTimeout(timer);
            reject(new Error(`Mensaje inesperado: ${JSON.stringify(message)}`));
          };
          waiters.push(onMessage);
        });
      },
      send(payload) {
        ws.send(typeof payload === 'string' ? payload : JSON.stringify(payload));
      },
      async close() {
        if (ws.readyState === WebSocket.CLOSED) return;
        ws.close();
        await closed;
      },
    };
  }

  return { app, info, connect, dir, publicDir, dataDir };
}

test('HTTP: /api/session, página estática y protección de rutas', async (t) => {
  const { info } = await setup(t);
  const base = `http://127.0.0.1:${info.port}`;

  const sessionResponse = await fetch(`${base}/api/session`);
  assert.equal(sessionResponse.status, 200);
  assert.match(sessionResponse.headers.get('content-type'), /application\/json/);
  const session = await sessionResponse.json();
  assert.equal(session.token, TOKEN);
  assert.equal(session.port, info.port);
  assert.equal(session.canConfigure, true);
  assert.ok(Array.isArray(session.addresses));
  assert.deepEqual(session.iceServers, []);

  const page = await fetch(`${base}/`);
  assert.equal(page.status, 200);
  assert.match(page.headers.get('content-type'), /text\/html/);
  assert.match(await page.text(), /CamX test/);

  const script = await fetch(`${base}/app.js`);
  assert.equal(script.status, 200);
  assert.match(script.headers.get('content-type'), /text\/javascript/);

  const missing = await fetch(`${base}/no-existe.js`);
  assert.equal(missing.status, 404);

  const traversal = await fetch(`${base}/..%2fsecret.txt`);
  assert.ok([403, 404].includes(traversal.status), `estado inesperado: ${traversal.status}`);
  assert.ok(!(await traversal.text()).includes('no deberías'));

  const malformed = await fetch(`${base}/%E0%A4%A`);
  assert.equal(malformed.status, 400);
  assert.equal((await fetch(`${base}/api/session`)).status, 200);

  const post = await fetch(`${base}/api/session`, { method: 'POST' });
  assert.equal(post.status, 405);

  const head = await fetch(`${base}/api/session`, { method: 'HEAD' });
  assert.equal(head.status, 200);
  assert.equal(await head.text(), '');
});

test('HTTP y WS: /api/config, STUN/TURN, /api/qr.svg y protección de proxy externo', async (t) => {
  const { info, connect } = await setup(t);
  const base = `http://127.0.0.1:${info.port}`;

  const pub = await connect('publisher');
  assert.deepEqual(await pub.next(), { type: 'config', iceServers: [] });

  // Guardar URL pública + TURN desde localhost.
  const cfgRes = await fetch(`${base}/api/config`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      publicUrl: 'https://mi-tunel.trycloudflare.com/',
      useStun: true,
      turnUrl: 'turn:relay.example.com:3478',
      turnUsername: 'camx',
      turnCredential: 'secreto',
    }),
  });
  assert.equal(cfgRes.status, 200);
  const cfg = await cfgRes.json();
  assert.equal(cfg.publicUrl, 'https://mi-tunel.trycloudflare.com');
  assert.equal(cfg.hasTurnCredential, true);
  assert.equal(cfg.iceServers.length, 2);
  assert.equal(cfg.iceServers[1].urls, 'turn:relay.example.com:3478');
  assert.equal(cfg.iceServers[1].username, 'camx');
  assert.equal(cfg.iceServers[1].credential, 'secreto');

  // El publisher conectado recibe la actualización de iceServers en vivo.
  const pushed = await pub.next();
  assert.equal(pushed.type, 'config');
  assert.equal(pushed.iceServers.length, 2);

  // QR SVG funciona para URL remota.
  const qrRes = await fetch(`${base}/api/qr.svg?mode=remote`);
  assert.equal(qrRes.status, 200);
  assert.match(qrRes.headers.get('content-type'), /image\/svg\+xml/);
  assert.match(await qrRes.text(), /<svg[\s>]/);

  // Validación de URLs inválidas.
  const badUrl = await fetch(`${base}/api/config`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ publicUrl: 'ftp://no-valido' }),
  });
  assert.equal(badUrl.status, 400);

  // Solicitudes que vienen a través de un túnel/proxy externo no pueden mutar config ni ver secretos sin token.
  const proxiedSession = await fetch(`${base}/api/session`, {
    headers: { 'cf-connecting-ip': '203.0.113.5' },
  });
  assert.equal(proxiedSession.status, 200);
  const proxiedJson = await proxiedSession.json();
  assert.equal(proxiedJson.requiresToken, true);
  assert.equal(proxiedJson.token, undefined);
  assert.equal(proxiedJson.canConfigure, false);

  const proxiedConfig = await fetch(`${base}/api/config`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'x-forwarded-for': '203.0.113.5' },
    body: JSON.stringify({ publicUrl: '' }),
  });
  assert.equal(proxiedConfig.status, 403);

  const proxiedQr = await fetch(`${base}/api/qr.svg?mode=remote`, {
    headers: { 'cf-connecting-ip': '203.0.113.5' },
  });
  assert.equal(proxiedQr.status, 401);
});

test('WebSocket: rechaza token inválido, rol inválido y ruta incorrecta', async (t) => {
  const { info } = await setup(t);

  const cases = [
    ['/ws?role=publisher&token=incorrecto', 401],
    [`/ws?role=viewer&token=${TOKEN}`, 101],
    [`/ws?role=otro&token=${TOKEN}`, 400],
    [`/ws?token=${TOKEN}`, 400],
    [`/otra?role=viewer&token=${TOKEN}`, 404],
  ];

  for (const [pathName, expected] of cases) {
    if (expected === 101) {
      const ws = await rawConnect(info.port, pathName);
      ws.terminate();
      continue;
    }
    await assert.rejects(
      rawConnect(info.port, pathName),
      (error) => error.statusCode === expected,
      `se esperaba ${expected} para ${pathName}`,
    );
  }
});

test('WebSocket: presencia, relay de señalización y desconexión', async (t) => {
  const { connect } = await setup(t);

  const publisher = await connect('publisher');
  assert.deepEqual(await publisher.next(), { type: 'config', iceServers: [] });
  await publisher.expectNoMessage(100);

  const viewer = await connect('viewer');
  assert.deepEqual(await viewer.next(), { type: 'config', iceServers: [] });
  assert.deepEqual(await publisher.next(), { type: 'viewer-ready' });
  assert.deepEqual(await viewer.next(), { type: 'publisher-ready' });

  const offer = { type: 'offer', sdp: 'v=0\r\noferta' };
  publisher.send({ type: 'signal', data: offer });
  assert.deepEqual(await viewer.next(), { type: 'signal', data: offer });

  const answer = { type: 'answer', sdp: 'v=0\r\nrespuesta' };
  viewer.send({ type: 'signal', data: answer });
  assert.deepEqual(await publisher.next(), { type: 'signal', data: answer });

  const candidate = {
    type: 'candidate',
    candidate: 'candidate:1 1 udp 2122260223 192.168.0.10 50000 typ host',
    sdpMid: '0',
    sdpMLineIndex: 0,
  };
  publisher.send({ type: 'signal', data: candidate });
  assert.deepEqual(await viewer.next(), { type: 'signal', data: candidate });

  // Mensajes inválidos no rompen el servidor ni se reenvían.
  publisher.send('esto no es json');
  publisher.send({ type: 'signal', data: 'no-objeto' });
  publisher.send({ type: 'signal' });
  publisher.send({ type: 'desconocido' });
  publisher.send('');
  const validOffer = { type: 'offer', sdp: 'v=0 válido' };
  publisher.send({ type: 'signal', data: validOffer });
  assert.deepEqual(await viewer.next(), { type: 'signal', data: validOffer });

  viewer.send({ type: 'ping' });
  assert.deepEqual(await viewer.next(), { type: 'pong' });

  await viewer.close();
  assert.deepEqual(await publisher.next(), { type: 'viewer-left' });

  const viewer2 = await connect('viewer');
  assert.deepEqual(await viewer2.next(), { type: 'config', iceServers: [] });
  assert.deepEqual(await publisher.next(), { type: 'viewer-ready' });
  assert.deepEqual(await viewer2.next(), { type: 'publisher-ready' });

  await publisher.close();
  assert.deepEqual(await viewer2.next(), { type: 'publisher-left' });

  viewer2.send({ type: 'viewer-request' });
  await viewer2.expectNoMessage(150);
});

test('WebSocket: viewer-request reinicia la sesión y una reconexión reemplaza al mismo rol', async (t) => {
  const { connect } = await setup(t);

  const pub1 = await connect('publisher');
  assert.deepEqual(await pub1.next(), { type: 'config', iceServers: [] });
  const viewer = await connect('viewer');
  assert.deepEqual(await viewer.next(), { type: 'config', iceServers: [] });
  assert.deepEqual(await pub1.next(), { type: 'viewer-ready' });
  assert.deepEqual(await viewer.next(), { type: 'publisher-ready' });

  viewer.send({ type: 'viewer-request' });
  assert.deepEqual(await viewer.next(), { type: 'reset-peer' });
  assert.deepEqual(await pub1.next(), { type: 'viewer-ready' });

  // Reconexión del publisher: reemplaza a pub1 y avisa a ambos.
  const pub2 = await connect('publisher');
  assert.deepEqual(await pub1.next(), { type: 'replaced' });
  assert.equal((await pub1.closed).code, 4001);
  assert.deepEqual(await pub2.next(), { type: 'config', iceServers: [] });
  assert.deepEqual(await pub2.next(), { type: 'viewer-ready' });
  assert.deepEqual(await viewer.next(), { type: 'publisher-ready' });

  // Reconexión del viewer: reemplaza al viewer anterior.
  const viewer2 = await connect('viewer');
  assert.deepEqual(await viewer.next(), { type: 'replaced' });
  assert.equal((await viewer.closed).code, 4001);
  assert.deepEqual(await viewer2.next(), { type: 'config', iceServers: [] });
  assert.deepEqual(await pub2.next(), { type: 'viewer-ready' });
  assert.deepEqual(await viewer2.next(), { type: 'publisher-ready' });

  // pub2 no recibe publisher-left del pub1 reemplazado.
  await pub2.expectNoMessage(150);
});

test('WebSocket: deduplica viewer-request simultáneos de Android y la PC', async (t) => {
  const { connect } = await setup(t, { restartDedupeMs: 120 });

  const publisher = await connect('publisher');
  assert.deepEqual(await publisher.next(), { type: 'config', iceServers: [] });
  const viewer = await connect('viewer');
  assert.deepEqual(await viewer.next(), { type: 'config', iceServers: [] });
  assert.deepEqual(await publisher.next(), { type: 'viewer-ready' });
  assert.deepEqual(await viewer.next(), { type: 'publisher-ready' });

  // Ambos extremos detectan el fallo de ICE y piden reiniciar a la vez.
  viewer.send({ type: 'viewer-request' });
  publisher.send({ type: 'viewer-request' });
  assert.deepEqual(await viewer.next(), { type: 'reset-peer' });
  assert.deepEqual(await publisher.next(), { type: 'viewer-ready' });
  await viewer.expectNoMessage(80);
  await publisher.expectNoMessage(80);

  // Pasada la ventana de deduplicación, un nuevo pedido sí reinicia la sesión.
  await new Promise((resolve) => setTimeout(resolve, 150));
  publisher.send({ type: 'viewer-request' });
  assert.deepEqual(await viewer.next(), { type: 'reset-peer' });
  assert.deepEqual(await publisher.next(), { type: 'viewer-ready' });
});

test('HTTP: /api/diagnostics muestra estado, eventos y clientes sin filtrar secretos', async (t) => {
  const { info, connect } = await setup(t);
  const base = `http://127.0.0.1:${info.port}`;

  const cfgRes = await fetch(`${base}/api/config`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      turnUrl: 'turn:relay.example.com:3478',
      turnUsername: 'usuario-turn',
      turnCredential: 'credencial-super-secreta',
    }),
  });
  assert.equal(cfgRes.status, 200);

  const initialRes = await fetch(`${base}/api/diagnostics`);
  assert.equal(initialRes.status, 200);
  assert.match(initialRes.headers.get('content-type'), /application\/json/);
  const initialText = await initialRes.text();
  assert.ok(!initialText.includes(TOKEN), 'el diagnóstico no debe incluir el token');
  assert.ok(!initialText.includes('credencial-super-secreta'), 'el diagnóstico no debe incluir la credencial TURN');
  const initial = JSON.parse(initialText);
  assert.equal(initial.server.port, info.port);
  assert.equal(initial.clients.publisher.connected, false);
  assert.equal(initial.clients.viewer.connected, false);
  assert.equal(initial.network.hasTurnUrl, true);
  assert.equal(initial.network.hasTurnCredential, true);
  assert.ok(initial.network.iceServers.some((server) => server.hasCredentials === true));
  assert.ok(Array.isArray(initial.events));
  assert.ok(initial.events.some((event) => /escuchando/i.test(event.message)));

  // Un cliente conectado aparece con metadatos y evento.
  const publisher = await connect('publisher');
  assert.deepEqual(await publisher.next(), {
    type: 'config',
    iceServers: [
      { urls: ['stun:stun.l.google.com:19302', 'stun:stun.cloudflare.com:3478'] },
      { urls: 'turn:relay.example.com:3478', username: 'usuario-turn', credential: 'credencial-super-secreta' },
    ],
  });

  const withPub = await (await fetch(`${base}/api/diagnostics`)).json();
  assert.equal(withPub.clients.publisher.connected, true);
  assert.ok(withPub.clients.publisher.remoteAddress);
  assert.ok(withPub.clients.publisher.connectedAt);
  assert.ok(withPub.events.some((event) => /Android \(teléfono\) conectado/i.test(event.message)));

  // Rechazo de token inválido queda registrado en eventos.
  await assert.rejects(
    rawConnect(info.port, '/ws?role=publisher&token=incorrecto'),
    (error) => error.statusCode === 401,
  );
  const withReject = await (await fetch(`${base}/api/diagnostics`)).json();
  assert.ok(withReject.events.some((event) => /token inválido/i.test(event.message)));
  assert.ok(!JSON.stringify(withReject).includes('incorrecto'));

  // Tras cerrar, el cliente figura desconectado con su último cierre.
  await publisher.close();
  await new Promise((resolve) => setTimeout(resolve, 40));
  const afterClose = await (await fetch(`${base}/api/diagnostics`)).json();
  assert.equal(afterClose.clients.publisher.connected, false);
  assert.ok(afterClose.lastDisconnect.publisher);
  assert.ok(Number.isInteger(afterClose.lastDisconnect.publisher.code));
  assert.ok(afterClose.events.some((event) => /desconectado/i.test(event.message)));

  // Vía proxy externo exige token; con token válido funciona; HEAD no devuelve cuerpo.
  const proxiedDenied = await fetch(`${base}/api/diagnostics`, {
    headers: { 'cf-connecting-ip': '203.0.113.9' },
  });
  assert.equal(proxiedDenied.status, 401);
  const proxiedAllowed = await fetch(`${base}/api/diagnostics?token=${encodeURIComponent(TOKEN)}`, {
    headers: { 'cf-connecting-ip': '203.0.113.9' },
  });
  assert.equal(proxiedAllowed.status, 200);
  const head = await fetch(`${base}/api/diagnostics`, { method: 'HEAD' });
  assert.equal(head.status, 200);
  assert.equal(await head.text(), '');
});

test('HTTP: /api/diagnostics/check ejecuta pruebas locales y rechaza uso remoto', async (t) => {
  const { info } = await setup(t);
  const base = `http://127.0.0.1:${info.port}`;

  const wrongMethod = await fetch(`${base}/api/diagnostics/check`);
  assert.equal(wrongMethod.status, 405);

  const proxied = await fetch(`${base}/api/diagnostics/check`, {
    method: 'POST',
    headers: { 'x-forwarded-for': '203.0.113.10' },
  });
  assert.equal(proxied.status, 403);

  const res = await fetch(`${base}/api/diagnostics/check`, { method: 'POST' });
  assert.equal(res.status, 200);
  const body = await res.json();
  assert.ok(Array.isArray(body.checks));
  const byId = Object.fromEntries(body.checks.map((check) => [check.id, check]));
  assert.equal(byId.server.ok, true);
  assert.equal(byId.loopback.ok, true);
  assert.equal(byId.public.skipped, true);
  assert.equal(byId.ice.skipped, true);
  assert.equal(typeof body.ok, 'boolean');

  // El evento de la prueba queda registrado en el diagnóstico.
  const diag = await (await fetch(`${base}/api/diagnostics`)).json();
  assert.ok(diag.events.some((event) => /Prueba de red/i.test(event.message)));
});

test('loadOrCreateToken genera, persiste y reutiliza el token', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'camx-token-'));
  try {
    const first = loadOrCreateToken({ dataDir: dir });
    assert.match(first, /^[0-9a-f]{32}$/);
    assert.equal(loadOrCreateToken({ dataDir: dir }), first);
    assert.equal(fs.readFileSync(path.join(dir, 'token.txt'), 'utf8').trim(), first);
    assert.equal(loadOrCreateToken({ token: 'explícito', dataDir: dir }), 'explícito');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
