import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import QRCode from 'qrcode';
import { WebSocket, WebSocketServer } from 'ws';
import { createTunnelController } from './tunnel.js';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const DEFAULT_PUBLIC_DIR = path.resolve(__dirname, '..', 'public');
const DEFAULT_DATA_DIR = path.resolve(__dirname, '..', 'data');

const DEFAULT_STUN_URLS = [
  'stun:stun.l.google.com:19302',
  'stun:stun.cloudflare.com:3478',
];

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

export function loadOrCreateToken({ token, dataDir = DEFAULT_DATA_DIR } = {}) {
  if (token) return token;
  const tokenFile = path.join(dataDir, 'token.txt');
  try {
    const existing = fs.readFileSync(tokenFile, 'utf8').trim();
    if (existing) return existing;
  } catch {
    // Todavía no existe: se genera abajo.
  }
  const generated = crypto.randomBytes(16).toString('hex');
  fs.mkdirSync(dataDir, { recursive: true });
  fs.writeFileSync(tokenFile, `${generated}\n`, { encoding: 'utf8', mode: 0o600 });
  return generated;
}

export function normalizePublicUrl(raw) {
  const value = String(raw ?? '').trim();
  if (!value) return '';
  let parsed;
  try {
    parsed = new URL(value);
  } catch {
    return null;
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
  const cleanPath = parsed.pathname.replace(/\/+$/, '');
  return `${parsed.origin}${cleanPath}`;
}

export function normalizeIceUrl(raw) {
  const value = String(raw ?? '').trim();
  if (!value) return '';
  if (!/^(stuns?|turns?):/i.test(value)) return null;
  return value;
}

export function loadNetworkConfig(dataDir = DEFAULT_DATA_DIR) {
  const file = path.join(dataDir, 'config.json');
  const defaults = {
    publicUrl: '',
    useStun: false,
    turnUrl: '',
    turnUsername: '',
    turnCredential: '',
  };
  try {
    const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (!raw || typeof raw !== 'object') return defaults;
    return {
      publicUrl: normalizePublicUrl(raw.publicUrl) || '',
      useStun: Boolean(raw.useStun),
      turnUrl: normalizeIceUrl(raw.turnUrl) || '',
      turnUsername: String(raw.turnUsername ?? '').trim(),
      turnCredential: String(raw.turnCredential ?? '').trim(),
    };
  } catch {
    return defaults;
  }
}

export function saveNetworkConfig(dataDir, config) {
  fs.mkdirSync(dataDir, { recursive: true });
  const file = path.join(dataDir, 'config.json');
  fs.writeFileSync(file, `${JSON.stringify(config, null, 2)}\n`, { encoding: 'utf8', mode: 0o600 });
}

export function buildIceServers({ config, activePublicUrl, explicitIceServers, stunUrls = DEFAULT_STUN_URLS }) {
  if (Array.isArray(explicitIceServers)) {
    return explicitIceServers;
  }
  const servers = [];
  const remoteActive = Boolean(activePublicUrl) || Boolean(config.useStun) || Boolean(config.turnUrl);
  if (remoteActive && stunUrls.length > 0) {
    servers.push({ urls: stunUrls });
  }
  if (config.turnUrl) {
    const turn = { urls: config.turnUrl };
    if (config.turnUsername) turn.username = config.turnUsername;
    if (config.turnCredential) turn.credential = config.turnCredential;
    servers.push(turn);
  }
  return servers;
}

export function getLanAddresses() {
  const result = [];
  for (const entries of Object.values(os.networkInterfaces())) {
    for (const entry of entries ?? []) {
      if (entry.family === 'IPv4' && !entry.internal) result.push(entry.address);
    }
  }
  return [...new Set(result)];
}

export function getLanInterfaces() {
  const result = [];
  for (const [name, entries] of Object.entries(os.networkInterfaces())) {
    for (const entry of entries ?? []) {
      if (entry.family === 'IPv4' && !entry.internal) {
        result.push({ name, address: entry.address, netmask: entry.netmask, cidr: entry.cidr ?? null });
      }
    }
  }
  return result;
}

function sameToken(a, b) {
  const left = crypto.createHash('sha256').update(String(a ?? '')).digest();
  const right = crypto.createHash('sha256').update(String(b ?? '')).digest();
  return crypto.timingSafeEqual(left, right);
}

function isLoopbackAddress(addr) {
  return addr === '127.0.0.1' || addr === '::1' || addr === '::ffff:127.0.0.1';
}

function hasProxyHeaders(req) {
  return Boolean(
    req.headers['cf-connecting-ip'] ||
      req.headers['x-forwarded-for'] ||
      req.headers.forwarded ||
      req.headers['x-real-ip'],
  );
}

function isLocalDirectRequest(req) {
  return isLoopbackAddress(req.socket?.remoteAddress) && !hasProxyHeaders(req);
}

function readJsonBody(req, maxBytes = 16 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        reject(Object.assign(new Error('Body too large'), { statusCode: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      const text = Buffer.concat(chunks).toString('utf8').trim();
      if (!text) {
        resolve({});
        return;
      }
      try {
        const parsed = JSON.parse(text);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
          reject(Object.assign(new Error('Invalid JSON object'), { statusCode: 400 }));
          return;
        }
        resolve(parsed);
      } catch {
        reject(Object.assign(new Error('Invalid JSON'), { statusCode: 400 }));
      }
    });
    req.on('error', reject);
  });
}

function sendJsonResponse(res, statusCode, payload, headOnly = false) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
  });
  if (headOnly) res.end();
  else res.end(body);
}

function rejectUpgrade(socket, statusCode, statusText, body) {
  try {
    socket.write(
      `HTTP/1.1 ${statusCode} ${statusText}\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${Buffer.byteLength(body)}\r\n\r\n${body}`,
    );
  } catch {
    // El socket ya se cerró.
  }
  socket.destroy();
}

function sendJson(ws, payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return false;
  try {
    ws.send(JSON.stringify(payload));
    return true;
  } catch {
    return false;
  }
}

/**
 * Servidor único para Windows:
 *  - HTTP: sirve la página visora, /api/session, /api/config, /api/qr.svg y control de túnel.
 *  - WebSocket /ws: señalización + distribución de iceServers entre Android (publisher) y el navegador (viewer).
 *
 * El video y el canal de control NO pasan por este servidor: van por WebRTC P2P (o TURN si se configura).
 */
export function createCamXServer(options = {}) {
  const host = options.host ?? '0.0.0.0';
  const requestedPort = options.port ?? 8080;
  const publicDir = options.publicDir ?? DEFAULT_PUBLIC_DIR;
  const dataDir = options.dataDir ?? DEFAULT_DATA_DIR;
  const persistConfig = options.persistConfig ?? (options.dataDir !== undefined || options.token === undefined);
  const token = options.token ?? loadOrCreateToken({ dataDir });
  const log = options.log ?? (() => {});
  const explicitIceServers = options.iceServers;
  const stunUrls = options.stunUrls ?? DEFAULT_STUN_URLS;
  const restartDedupeMs = Math.max(0, options.restartDedupeMs ?? 2500);

  const stored = persistConfig ? loadNetworkConfig(dataDir) : {
    publicUrl: '',
    useStun: false,
    turnUrl: '',
    turnUsername: '',
    turnCredential: '',
  };

  const config = {
    publicUrl: options.publicUrl !== undefined ? (normalizePublicUrl(options.publicUrl) || '') : stored.publicUrl,
    useStun: options.useStun !== undefined ? Boolean(options.useStun) : stored.useStun,
    turnUrl: options.turnUrl !== undefined ? (normalizeIceUrl(options.turnUrl) || '') : stored.turnUrl,
    turnUsername: options.turnUsername !== undefined ? String(options.turnUsername).trim() : stored.turnUsername,
    turnCredential: options.turnCredential !== undefined ? String(options.turnCredential).trim() : stored.turnCredential,
  };

  /** @type {{ publisher: WebSocket | null, viewer: WebSocket | null }} */
  const clients = { publisher: null, viewer: null };
  const clientMeta = { publisher: null, viewer: null };
  const lastDisconnect = { publisher: null, viewer: null };
  const events = [];
  const startedAt = Date.now();
  let lastTunnelSignature;
  let lastEventMeta;
  let lastViewerRestartAt = 0;

  function recordEvent(level, message, { dedupeMs = 0 } = {}) {
    const now = Date.now();
    if (dedupeMs > 0 && lastEventMeta && lastEventMeta.level === level) {
      const elapsed = now - lastEventMeta.atMs;
      if (lastEventMeta.message === message && elapsed < dedupeMs) return;
    }
    lastEventMeta = { level, message, atMs: now };
    events.push({ at: new Date(now).toISOString(), level, message });
    if (events.length > 80) events.splice(0, events.length - 80);
  }

  function roleLabel(role) {
    return role === 'publisher' ? 'Android (teléfono)' : 'Visor (PC/reloj)';
  }

  function describeRequestOrigin(req) {
    const forwardedHeader =
      req.headers['cf-connecting-ip'] ||
      req.headers['x-forwarded-for'] ||
      req.headers['x-real-ip'] ||
      '';
    return {
      remoteAddress: req.socket?.remoteAddress ?? '',
      viaProxy: hasProxyHeaders(req),
      forwardedFor: String(forwardedHeader).split(',')[0].trim(),
    };
  }

  let actualPort = requestedPort;

  function handleTunnelChange() {
    const status = tunnel.getStatus();
    const signature = `${status.state}|${status.url}|${status.error}`;
    if (lastTunnelSignature !== undefined && signature !== lastTunnelSignature) {
      if (status.state === 'running') {
        recordEvent('info', `Túnel público activo: ${status.url}`);
      } else if (status.state === 'error') {
        recordEvent('error', `Túnel con error: ${status.error || 'desconocido'}`);
      } else if (status.state === 'starting') {
        recordEvent('info', 'Iniciando túnel cloudflared…');
      } else {
        recordEvent('info', 'Túnel detenido.');
      }
    }
    lastTunnelSignature = signature;
    broadcastConfig();
  }

  const tunnel =
    options.tunnelController ??
    createTunnelController({
      getPort: () => actualPort,
      onChange: () => handleTunnelChange(),
      log,
    });

  const wss = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 });
  const server = http.createServer((req, res) => {
    void handleHttp(req, res);
  });

  function getActivePublicUrl() {
    const tunnelStatus = tunnel.getStatus();
    if (tunnelStatus.state === 'running' && tunnelStatus.url) return tunnelStatus.url;
    return config.publicUrl;
  }

  function getEffectiveIceServers() {
    return buildIceServers({
      config,
      activePublicUrl: getActivePublicUrl(),
      explicitIceServers,
      stunUrls,
    });
  }

  function broadcastConfig() {
    const payload = { type: 'config', iceServers: getEffectiveIceServers() };
    if (clients.publisher) sendJson(clients.publisher, payload);
    if (clients.viewer) sendJson(clients.viewer, payload);
  }

  function buildDiagnostics() {
    const tunnelStatus = tunnel.getStatus();
    const iceServers = getEffectiveIceServers();
    const client = (role) => {
      const connected = Boolean(clients[role] && clients[role].readyState === WebSocket.OPEN);
      if (!connected) return { connected: false };
      return { connected: true, ...(clientMeta[role] ?? {}) };
    };
    return {
      generatedAt: new Date().toISOString(),
      server: {
        host,
        port: actualPort,
        startedAt: new Date(startedAt).toISOString(),
        uptimeMs: Math.max(0, Date.now() - startedAt),
        node: process.version,
        platform: process.platform,
        addresses: getLanAddresses(),
        interfaces: getLanInterfaces(),
      },
      network: {
        activePublicUrl: getActivePublicUrl(),
        manualPublicUrl: config.publicUrl,
        tunnel: tunnelStatus,
        useStun: config.useStun,
        hasTurnUrl: Boolean(config.turnUrl),
        turnUrls: config.turnUrl ? [config.turnUrl] : [],
        hasTurnCredential: Boolean(config.turnCredential),
        iceServers: iceServers.map((server) => ({
          urls: Array.isArray(server.urls) ? server.urls : [server.urls],
          hasCredentials: Boolean(server.username || server.credential),
        })),
      },
      clients: {
        publisher: client('publisher'),
        viewer: client('viewer'),
      },
      lastDisconnect: { ...lastDisconnect },
      events: events.slice(-60).reverse(),
    };
  }

  async function runNetworkChecks() {
    const checks = [];
    const started = Date.now();
    checks.push({
      id: 'server',
      label: 'Servidor local CamX',
      ok: true,
      detail: `Escuchando en ${host}:${actualPort}`,
    });

    const probes = [
      probeUrl('loopback', 'HTTP local (127.0.0.1)', `http://127.0.0.1:${actualPort}/api/session`, 3000),
    ];

    const interfaces = getLanInterfaces();
    const seenAddresses = new Set();
    for (const iface of interfaces) {
      if (seenAddresses.has(iface.address)) continue;
      seenAddresses.add(iface.address);
      probes.push(
        probeUrl(
          `lan:${iface.address}`,
          `Red local por ${iface.name} (${iface.address})`,
          `http://${iface.address}:${actualPort}/api/session`,
          2500,
          {},
          'Desde la misma PC puede responder aunque el Firewall de Windows bloquee conexiones de otros dispositivos. Si el teléfono no llega a esta IP, permití Node.js en el Firewall o usá el túnel.',
        ),
      );
    }

    const publicUrl = getActivePublicUrl();
    if (publicUrl) {
      const target = `${publicUrl.replace(/\/+$/, '')}/api/session?token=${encodeURIComponent(token)}`;
      probes.push(
        probeUrl(
          'public',
          'URL pública / túnel (desde esta PC)',
          target,
          7000,
          {},
          'Si el túnel venció o cloudflared cambió de URL, reinicialo. Algunos túneles no permiten salir y volver a entrar desde la misma PC (hairpin).',
        ),
      );
    }

    const probeResults = await Promise.all(probes);
    checks.push(...probeResults);

    if (!publicUrl) {
      checks.push({
        id: 'public',
        label: 'URL pública / túnel',
        ok: false,
        skipped: true,
        detail: 'Sin URL pública ni túnel activo: Android solo puede conectar en la misma red local (o VPN).',
      });
    }

    const iceServers = getEffectiveIceServers();
    checks.push({
      id: 'ice',
      label: 'Servidores STUN/TURN para WebRTC',
      ok: iceServers.length > 0,
      skipped: iceServers.length === 0,
      detail:
        iceServers.length > 0
          ? `Se anuncian ${iceServers.length} servidor(es) ICE al teléfono y al visor.`
          : 'Sin STUN/TURN: el video solo funciona en la misma red local sin aislamiento de clientes.',
    });

    return { ok: checks.every((check) => check.ok || check.skipped), elapsedMs: Date.now() - started, checks };
  }

  async function probeUrl(id, label, target, timeoutMs, extra = {}, note = '') {
    const started = Date.now();
    try {
      const response = await fetch(target, {
        signal: AbortSignal.timeout(timeoutMs),
        redirect: 'manual',
        headers: { Accept: 'application/json' },
      });
      const contentType = response.headers.get('content-type') ?? '';
      const okStatus = response.status >= 200 && response.status < 400;
      const ok = okStatus && /json/i.test(contentType);
      return {
        id,
        label,
        ok,
        status: response.status,
        elapsedMs: Date.now() - started,
        detail: ok
          ? `HTTP ${response.status}; el servidor CamX respondió correctamente.`
          : `HTTP ${response.status}${contentType ? ` (${contentType.split(';')[0]})` : ''}${
              id === 'public' ? '; la URL no llegó al servidor CamX (proxy corporativo, túnel caído o URL incorrecta).' : ''
            }`,
        ...(note ? { note } : {}),
        ...extra,
      };
    } catch (error) {
      const code = error?.cause?.code || error?.code || '';
      const timedOut = error?.name === 'TimeoutError' || error?.name === 'AbortError' || code === 'UND_ERR_CONNECT_TIMEOUT';
      const detail = timedOut
        ? `Sin respuesta en ${Math.round(timeoutMs / 1000)} s.`
        : `No se pudo conectar: ${code || error?.message || 'error desconocido'}.`;
      return {
        id,
        label,
        ok: false,
        elapsedMs: Date.now() - started,
        detail,
        ...(note ? { note } : {}),
        ...extra,
      };
    }
  }

  function buildSessionPayload(canExposeSecrets) {
    const tunnelStatus = tunnel.getStatus();
    const activePublicUrl = getActivePublicUrl();
    const iceServers = getEffectiveIceServers();
    if (!canExposeSecrets) {
      return {
        requiresToken: true,
        port: actualPort,
        addresses: [],
        publicUrl: activePublicUrl,
        canConfigure: false,
        iceServers: [],
      };
    }
    return {
      requiresToken: false,
      token,
      port: actualPort,
      addresses: getLanAddresses(),
      publicUrl: activePublicUrl,
      manualPublicUrl: config.publicUrl,
      tunnel: tunnelStatus,
      useStun: config.useStun,
      turnUrl: config.turnUrl,
      turnUsername: config.turnUsername,
      hasTurnCredential: Boolean(config.turnCredential),
      iceServers,
      canConfigure: true,
    };
  }

  async function handleHttp(req, res) {
    let url;
    try {
      url = new URL(req.url ?? '/', 'http://localhost');
    } catch {
      res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Bad request');
      return;
    }

    if (url.pathname === '/api/config') {
      if (req.method !== 'POST') {
        res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8', Allow: 'POST' });
        res.end('Method not allowed');
        return;
      }
      if (!isLocalDirectRequest(req)) {
        sendJsonResponse(res, 403, { error: 'La configuracion solo puede modificarse desde esta PC (localhost).' });
        return;
      }
      let body;
      try {
        body = await readJsonBody(req);
      } catch (err) {
        sendJsonResponse(res, err.statusCode ?? 400, { error: err.message });
        return;
      }

      if ('publicUrl' in body) {
        const normalized = normalizePublicUrl(body.publicUrl);
        if (normalized === null) {
          sendJsonResponse(res, 400, { error: 'URL publica invalida. Usa http:// o https://.' });
          return;
        }
        config.publicUrl = normalized;
      }
      if ('useStun' in body) {
        config.useStun = Boolean(body.useStun);
      }
      if ('turnUrl' in body) {
        const normalizedTurn = normalizeIceUrl(body.turnUrl);
        if (normalizedTurn === null) {
          sendJsonResponse(res, 400, { error: 'URL TURN invalida. Debe empezar con turn:, turns:, stun: o stuns:.' });
          return;
        }
        config.turnUrl = normalizedTurn;
      }
      if ('turnUsername' in body) {
        config.turnUsername = String(body.turnUsername ?? '').trim();
      }
      if ('turnCredential' in body && body.turnCredential !== null) {
        config.turnCredential = String(body.turnCredential ?? '').trim();
      }

      if (persistConfig) {
        saveNetworkConfig(dataDir, config);
      }
      recordEvent('info', 'Configuración de red/ICE actualizada desde la página de la PC');
      broadcastConfig();
      sendJsonResponse(res, 200, buildSessionPayload(true));
      return;
    }

    if (url.pathname === '/api/diagnostics') {
      if (req.method !== 'GET' && req.method !== 'HEAD') {
        res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8', Allow: 'GET, HEAD' });
        res.end('Method not allowed');
        return;
      }
      const providedToken = url.searchParams.get('token') ?? '';
      const trusted = !hasProxyHeaders(req) || sameToken(providedToken, token);
      if (!trusted) {
        sendJsonResponse(res, 401, {
          error: 'Token requerido para ver el diagnóstico fuera de esta PC.',
        });
        return;
      }
      sendJsonResponse(res, 200, buildDiagnostics(), req.method === 'HEAD');
      return;
    }

    if (url.pathname === '/api/diagnostics/check') {
      if (req.method !== 'POST') {
        res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8', Allow: 'POST' });
        res.end('Method not allowed');
        return;
      }
      if (!isLocalDirectRequest(req)) {
        sendJsonResponse(res, 403, {
          error: 'Las pruebas de red solo pueden ejecutarse desde esta PC (localhost).',
        });
        return;
      }
      const result = await runNetworkChecks();
      recordEvent(
        result.ok ? 'info' : 'error',
        result.ok
          ? 'Prueba de red completada: todo respondió desde esta PC.'
          : `Prueba de red con avisos: ${result.checks
              .filter((check) => !check.ok && !check.skipped)
              .map((check) => check.label)
              .join(', ')}`,
      );
      sendJsonResponse(res, 200, { generatedAt: new Date().toISOString(), ...result });
      return;
    }

    if (url.pathname === '/api/tunnel/start' || url.pathname === '/api/tunnel/stop') {
      if (req.method !== 'POST') {
        res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8', Allow: 'POST' });
        res.end('Method not allowed');
        return;
      }
      if (!isLocalDirectRequest(req)) {
        sendJsonResponse(res, 403, { error: 'El tunel solo puede controlarse desde esta PC (localhost).' });
        return;
      }
      if (url.pathname === '/api/tunnel/start') {
        await tunnel.start();
      } else {
        tunnel.stop();
      }
      sendJsonResponse(res, 200, buildSessionPayload(true));
      return;
    }

    if (req.method !== 'GET' && req.method !== 'HEAD') {
      res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8', Allow: 'GET, HEAD' });
      res.end('Method not allowed');
      return;
    }

    if (url.pathname === '/api/session') {
      const providedToken = url.searchParams.get('token') ?? '';
      const trusted = !hasProxyHeaders(req) || sameToken(providedToken, token);
      const canConfigure = isLocalDirectRequest(req);
      const payload = buildSessionPayload(trusted);
      payload.canConfigure = canConfigure;
      sendJsonResponse(res, 200, payload, req.method === 'HEAD');
      return;
    }

    if (url.pathname === '/api/qr.svg') {
      const providedToken = url.searchParams.get('token') ?? '';
      const trusted = !hasProxyHeaders(req) || sameToken(providedToken, token);
      if (!trusted) {
        res.writeHead(401, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end('Unauthorized');
        return;
      }

      const mode = url.searchParams.get('mode') ?? 'auto';
      const explicitUrl = url.searchParams.get('url');
      let targetUrl = '';
      if (explicitUrl) {
        const normalized = normalizePublicUrl(explicitUrl);
        if (!normalized) {
          res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' });
          res.end('Invalid url');
          return;
        }
        targetUrl = normalized;
      } else if (mode === 'remote' || (mode === 'auto' && getActivePublicUrl())) {
        targetUrl = getActivePublicUrl();
      } else {
        const lan = getLanAddresses()[0];
        if (lan) targetUrl = `http://${lan}:${actualPort}`;
      }

      if (!targetUrl) {
        res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end('No URL available');
        return;
      }

      const qrPayload = JSON.stringify({ v: 1, url: targetUrl, token });
      try {
        const svg = await QRCode.toString(qrPayload, {
          type: 'svg',
          margin: 1,
          errorCorrectionLevel: 'M',
          color: { dark: '#0e1116', light: '#ffffff' },
        });
        res.writeHead(200, {
          'Content-Type': 'image/svg+xml; charset=utf-8',
          'Cache-Control': 'no-store',
        });
        if (req.method === 'HEAD') res.end();
        else res.end(svg);
      } catch {
        res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end('QR generation failed');
      }
      return;
    }

    let decodedPath;
    try {
      decodedPath = decodeURIComponent(url.pathname);
    } catch {
      res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Bad request');
      return;
    }

    const relative = decodedPath === '/' ? '/index.html' : decodedPath;
    const filePath = path.resolve(publicDir, `.${relative}`);
    if (filePath !== publicDir && !filePath.startsWith(`${publicDir}${path.sep}`)) {
      res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Forbidden');
      return;
    }

    fs.stat(filePath, (err, stat) => {
      if (err || !stat.isFile()) {
        res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end('Not found');
        return;
      }
      res.writeHead(200, {
        'Content-Type': MIME[path.extname(filePath).toLowerCase()] ?? 'application/octet-stream',
        'Content-Length': stat.size,
        'Cache-Control': 'no-store',
      });
      if (req.method === 'HEAD') {
        res.end();
        return;
      }
      fs.createReadStream(filePath).pipe(res);
    });
  }

  server.on('upgrade', (req, socket, head) => {
    let url;
    try {
      url = new URL(req.url ?? '/', 'http://localhost');
    } catch {
      recordEvent('error', 'Conexión WS rechazada: URL inválida', { dedupeMs: 3000 });
      rejectUpgrade(socket, 400, 'Bad Request', 'Bad request');
      return;
    }
    const origin = describeRequestOrigin(req);
    const via = `${origin.forwardedFor || origin.remoteAddress || 'origen desconocido'}${
      origin.viaProxy ? ' (vía proxy/túnel)' : ''
    }`;
    if (url.pathname !== '/ws') {
      recordEvent('error', `Conexión WS rechazada: ruta ${url.pathname} incorrecta desde ${via}`, {
        dedupeMs: 3000,
      });
      rejectUpgrade(socket, 404, 'Not Found', 'Not found');
      return;
    }
    const role = url.searchParams.get('role');
    const suppliedToken = url.searchParams.get('token') ?? '';
    if (role !== 'publisher' && role !== 'viewer') {
      recordEvent('error', `Conexión WS rechazada: rol inválido (${role ?? 'vacío'}) desde ${via}`, {
        dedupeMs: 3000,
      });
      rejectUpgrade(socket, 400, 'Bad Request', 'Invalid role');
      return;
    }
    if (!sameToken(suppliedToken, token)) {
      recordEvent(
        'error',
        `Conexión WS rechazada: token inválido para ${roleLabel(role)} desde ${via}`,
        { dedupeMs: 5000 },
      );
      rejectUpgrade(socket, 401, 'Unauthorized', 'Invalid token');
      return;
    }
    wss.handleUpgrade(req, socket, head, (ws) => {
      wss.emit('connection', ws, req, role);
    });
  });

  wss.on('connection', (ws, req, role) => {
    attachClient(ws, req, role);
  });

  function attachClient(ws, req, role) {
    const otherRole = role === 'publisher' ? 'viewer' : 'publisher';

    // Una reconexión del mismo rol reemplaza a la conexión anterior.
    const previous = clients[role];
    if (previous) {
      clients[role] = null;
      sendJson(previous, { type: 'replaced' });
      try {
        previous.close(4001, 'Replaced');
      } catch {
        // Ya estaba cerrada.
      }
      recordEvent('info', `Nueva conexión de ${roleLabel(role)} reemplazó a la anterior`);
    }
    clients[role] = ws;
    ws.isAlive = true;
    const origin = describeRequestOrigin(req);
    clientMeta[role] = {
      connectedAt: new Date().toISOString(),
      remoteAddress: origin.remoteAddress,
      viaProxy: origin.viaProxy,
      forwardedFor: origin.forwardedFor,
      userAgent: String(req.headers['user-agent'] ?? '').slice(0, 160),
    };
    lastDisconnect[role] = null;
    recordEvent(
      'info',
      `${roleLabel(role)} conectado desde ${
        origin.forwardedFor || origin.remoteAddress || 'origen desconocido'
      }${origin.viaProxy ? ' (vía proxy/túnel)' : ''}`,
    );

    ws.on('pong', () => {
      ws.isAlive = true;
    });

    ws.on('message', (raw, isBinary) => {
      if (isBinary) return;
      let message;
      try {
        message = JSON.parse(raw.toString('utf8'));
      } catch {
        return;
      }
      if (!message || typeof message !== 'object') return;

      if (message.type === 'signal') {
        if (!message.data || typeof message.data !== 'object') return;
        const peer = clients[otherRole];
        if (peer) sendJson(peer, { type: 'signal', data: message.data });
        return;
      }

      if (message.type === 'viewer-request') {
        // Cualquiera de los dos lados puede pedir rehacer la sesión WebRTC.
        if (!clients.publisher || !clients.viewer) return;
        const now = Date.now();
        if (now - lastViewerRestartAt < restartDedupeMs) {
          // Evita la tormenta de ofertas/resets cuando ambos extremos detectan
          // el fallo de ICE casi al mismo tiempo (Android y la página PC).
          recordEvent('info', 'Solicitud de reinicio WebRTC duplicada ignorada', { dedupeMs: 1000 });
          return;
        }
        lastViewerRestartAt = now;
        sendJson(clients.viewer, { type: 'reset-peer' });
        sendJson(clients.publisher, { type: 'viewer-ready' });
        recordEvent('info', 'Se reinició la sesión WebRTC a pedido de un visor');
        return;
      }

      if (message.type === 'ping') {
        sendJson(ws, { type: 'pong' });
      }
    });

    ws.on('close', (code, reasonBuf) => {
      if (clients[role] !== ws) return;
      clients[role] = null;
      clientMeta[role] = null;
      const reasonText = reasonBuf?.toString()?.slice(0, 120) ?? '';
      lastDisconnect[role] = {
        at: new Date().toISOString(),
        code,
        reason: reasonText,
      };
      const peer = clients[otherRole];
      if (peer) {
        sendJson(peer, { type: role === 'publisher' ? 'publisher-left' : 'viewer-left' });
      }
      recordEvent(
        code === 1000 || code === 1005 ? 'info' : 'error',
        `${roleLabel(role)} desconectado (código ${code}${reasonText ? `: ${reasonText}` : ''})`,
      );
      log(`Se desconecto ${role}`);
    });

    ws.on('error', () => {
      // El evento close limpia el estado.
    });

    log(`Se conecto ${role}`);
    sendJson(ws, { type: 'config', iceServers: getEffectiveIceServers() });
    notifyPresence();
  }

  function notifyPresence() {
    if (!clients.publisher || !clients.viewer) return;
    sendJson(clients.publisher, { type: 'viewer-ready' });
    sendJson(clients.viewer, { type: 'publisher-ready' });
  }

  const heartbeat = setInterval(() => {
    for (const ws of wss.clients) {
      if (ws.isAlive === false) {
        ws.terminate();
        continue;
      }
      ws.isAlive = false;
      try {
        ws.ping();
      } catch {
        // Se limpia en el próximo ciclo o con close.
      }
    }
  }, 15_000);
  heartbeat.unref?.();

  async function start() {
    await new Promise((resolve, reject) => {
      const onError = (error) => {
        server.off('listening', onListening);
        reject(error);
      };
      const onListening = () => {
        server.off('error', onError);
        resolve();
      };
      server.once('error', onError);
      server.once('listening', onListening);
      server.listen(requestedPort, host);
    });
    const address = server.address();
    if (address && typeof address === 'object') actualPort = address.port;
    recordEvent('info', `Servidor CamX escuchando en ${host}:${actualPort}`);
    return {
      port: actualPort,
      url: `http://localhost:${actualPort}`,
      addresses: getLanAddresses().map((ip) => `http://${ip}:${actualPort}`),
      publicUrl: getActivePublicUrl(),
      token,
    };
  }

  async function close() {
    recordEvent('info', 'Servidor CamX detenido');
    tunnel.stop();
    clearInterval(heartbeat);
    for (const ws of wss.clients) {
      try {
        ws.terminate();
      } catch {
        // Sin problema.
      }
    }
    await new Promise((resolve) => wss.close(() => resolve()));
    await new Promise((resolve) => {
      server.close(() => resolve());
      server.closeAllConnections?.();
    });
  }

  return {
    server,
    wss,
    token,
    tunnel,
    start,
    close,
    clients,
    getDiagnostics: buildDiagnostics,
  };
}

function parseEnvIceServers() {
  const raw = process.env.CAMX_ICE_SERVERS?.trim();
  if (!raw) return undefined;
  try {
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed)) return parsed;
  } catch {
    console.error('CAMX_ICE_SERVERS debe ser un JSON valido (array de iceServers).');
    process.exit(1);
  }
  return undefined;
}

async function main() {
  const port = Number.parseInt(process.env.CAMX_PORT ?? '8080', 10);
  const host = process.env.CAMX_HOST ?? '0.0.0.0';
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    console.error('CAMX_PORT invalido.');
    process.exit(1);
  }
  const token = loadOrCreateToken({ token: process.env.CAMX_TOKEN });
  const envStun = process.env.CAMX_STUN_URLS
    ? process.env.CAMX_STUN_URLS.split(',').map((s) => s.trim()).filter(Boolean)
    : undefined;

  const app = createCamXServer({
    host,
    port,
    token,
    publicUrl: process.env.CAMX_PUBLIC_URL,
    useStun: process.env.CAMX_USE_STUN !== undefined ? process.env.CAMX_USE_STUN === '1' : undefined,
    turnUrl: process.env.CAMX_TURN_URL,
    turnUsername: process.env.CAMX_TURN_USERNAME,
    turnCredential: process.env.CAMX_TURN_CREDENTIAL,
    iceServers: parseEnvIceServers(),
    stunUrls: envStun,
    log: (line) => console.log(`[${new Date().toLocaleTimeString('es-AR')}] ${line}`),
  });

  let info;
  try {
    info = await app.start();
  } catch (error) {
    if (error?.code === 'EADDRINUSE') {
      console.error(`El puerto ${port} ya esta en uso. Cierra el otro proceso o usa CAMX_PORT=8081.`);
    } else {
      console.error('No se pudo iniciar el servidor CamX:', error?.message ?? error);
    }
    process.exit(1);
  }

  const autoTunnel = process.argv.includes('--tunnel') || process.env.CAMX_TUNNEL === '1';
  if (autoTunnel) {
    console.log('  Iniciando tunel cloudflared...');
    const status = await app.tunnel.start();
    if (status.url) {
      info.publicUrl = status.url;
    } else if (status.error) {
      console.error(`  Aviso de tunel: ${status.error}`);
    }
  }

  // La consola usa solo ASCII para que se vea bien tambien en Windows PowerShell 5.1.
  console.log('');
  console.log('  CamX PC - receptor y control remoto');
  console.log('  -----------------------------------');
  console.log(`  Abri en Chrome/Edge:  http://localhost:${info.port}`);
  if (info.addresses.length > 0) {
    console.log('  Desde la red local:');
    for (const address of info.addresses) console.log(`    ${address}`);
  } else {
    console.log('  No se detecto una IP Wi-Fi/Ethernet; conecta la PC a la red local.');
  }
  if (info.publicUrl) {
    console.log(`  Tunel / URL remota:   ${info.publicUrl}`);
  }
  console.log('');
  console.log('  Configuracion en la app Android (podes escanear el QR en la web):');
  console.log(`    URL/IP: ${info.publicUrl || getLanAddresses()[0] || '<IP-de-la-PC>'}`);
  if (!info.publicUrl) console.log(`    Puerto: ${info.port}`);
  console.log(`    Token:  ${info.token}`);
  console.log('');
  console.log('  La app funciona sin la PC. Si Windows no esta, CamX graba igual en el telefono.');
  console.log('  Si Windows bloquea conexiones entrantes, permiti Node.js en el Firewall.');
  console.log('  Ctrl+C para cerrar.');
  console.log('');

  let closing = false;
  const shutdown = async () => {
    if (closing) return;
    closing = true;
    await app.close();
    process.exit(0);
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === __filename;
if (isMain) {
  main().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
