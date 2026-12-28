const $ = (id) => document.getElementById(id);

const els = {
  videoStage: $('videoStage'),
  video: $('remoteVideo'),
  liveBadge: $('liveBadge'),
  statusDot: $('statusDot'),
  wsStatusTitle: $('wsStatusTitle'),
  wsStatusDetail: $('wsStatusDetail'),
  publisherPill: $('publisherPill'),
  recBadge: $('recBadge'),
  recTimer: $('recTimer'),
  recHint: $('recHint'),
  recFileRow: $('recFileRow'),
  recFileLabel: $('recFileLabel'),
  recFile: $('recFile'),
  recError: $('recError'),
  commandError: $('commandError'),
  btnStart: $('btnStart'),
  btnPause: $('btnPause'),
  btnResume: $('btnResume'),
  btnStop: $('btnStop'),
  btnPhoto: $('btnPhoto'),
  photoFileRow: $('photoFileRow'),
  photoFileLabel: $('photoFileLabel'),
  photoFile: $('photoFile'),
  photoError: $('photoError'),
  btnReconnect: $('btnReconnect'),
  btnCopyToken: $('btnCopyToken'),
  btnCopyUrl: $('btnCopyUrl'),
  zoomValue: $('zoomValue'),
  zoomSlider: $('zoomSlider'),
  btnZoomOut: $('btnZoomOut'),
  btnZoomIn: $('btnZoomIn'),
  zoomPresets: $('zoomPresets'),
  zoomHint: $('zoomHint'),
  qrModeSwitch: $('qrModeSwitch'),
  btnQrLocal: $('btnQrLocal'),
  btnQrRemote: $('btnQrRemote'),
  qrBox: $('qrBox'),
  qrImage: $('qrImage'),
  qrModeLabel: $('qrModeLabel'),
  qrTargetUrl: $('qrTargetUrl'),
  remoteUrlRow: $('remoteUrlRow'),
  pcPublicUrl: $('pcPublicUrl'),
  remoteDetails: $('remoteDetails'),
  btnTunnelToggle: $('btnTunnelToggle'),
  tunnelStatus: $('tunnelStatus'),
  inputPublicUrl: $('inputPublicUrl'),
  inputUseStun: $('inputUseStun'),
  inputTurnUrl: $('inputTurnUrl'),
  inputTurnUser: $('inputTurnUser'),
  inputTurnPass: $('inputTurnPass'),
  btnSaveNetConfig: $('btnSaveNetConfig'),
  netConfigMsg: $('netConfigMsg'),
  netConfigError: $('netConfigError'),
  ipList: $('ipList'),
  pcPort: $('pcPort'),
  pcToken: $('pcToken'),
  logList: $('logList'),
  diagCard: $('diagCard'),
  diagBadge: $('diagBadge'),
  diagSummary: $('diagSummary'),
  diagList: $('diagList'),
  diagHints: $('diagHints'),
  btnDiagRefresh: $('btnDiagRefresh'),
  btnDiagCheck: $('btnDiagCheck'),
  btnDiagCopy: $('btnDiagCopy'),
  diagError: $('diagError'),
  diagChecks: $('diagChecks'),
  diagEvents: $('diagEvents'),
};

const STATE_LABELS = {
  offline: 'Sin conexión',
  idle: 'Sin grabar',
  starting: 'Iniciando…',
  recording: 'Grabando',
  paused: 'En pausa',
  stopping: 'Finalizando…',
  error: 'Error',
};

const VALID_STATES = new Set(['idle', 'starting', 'recording', 'paused', 'stopping', 'error']);

const OFFLINE_RECORDING = Object.freeze({
  cameraActive: false,
  state: 'offline',
  durationMs: 0,
  file: null,
  error: null,
  receivedAt: 0,
});

const DEFAULT_ZOOM = Object.freeze({
  ratio: 1,
  min: 1,
  max: 1,
});

const DEFAULT_PHOTO = Object.freeze({
  inProgress: false,
  file: null,
  error: null,
});

const CANDIDATE_TYPE_KEYS = {
  host: 'Host',
  srflx: 'Srflx',
  prflx: 'Prflx',
  relay: 'Relay',
};

const app = {
  session: null,
  iceServers: [],
  qrMode: 'auto', // 'auto' | 'local' | 'remote'
  ws: null,
  wsAttempt: 0,
  wsTimer: null,
  reconnect: true,
  pc: null,
  remoteSet: false,
  control: null,
  pendingCandidates: [],
  recording: { ...OFFLINE_RECORDING },
  zoom: { ...DEFAULT_ZOOM },
  photo: { ...DEFAULT_PHOTO },
  zoomDragging: false,
  zoomSendTimer: null,
  pendingZoomRatio: null,
  lastPresetsKey: '',
  commandErrorTimer: null,
  lastTimerText: '',
  copyTimers: new Map(),
  diagnostics: null,
  diagChecks: null,
  peerDiag: null,
  lastPeerDiag: null,
  peerStatsTimer: null,
  diagRenderQueued: false,
};

// ---------------------------------------------------------------------------
// Registro de actividad
// ---------------------------------------------------------------------------

function addLog(text, important = false) {
  const li = document.createElement('li');
  if (important) li.className = 'is-important';

  const time = document.createElement('time');
  time.textContent = new Date().toLocaleTimeString('es-AR', { hour12: false });

  const span = document.createElement('span');
  span.textContent = text;

  li.append(time, span);
  els.logList.prepend(li);
  while (els.logList.children.length > 40) {
    els.logList.lastElementChild?.remove();
  }
}

// ---------------------------------------------------------------------------
// Indicadores generales y sesión / QR / Red remota
// ---------------------------------------------------------------------------

function setStatus(kind, title, detail = '') {
  els.statusDot.dataset.kind = kind;
  els.wsStatusTitle.textContent = title;
  els.wsStatusDetail.textContent = detail;
}

function setPublisherOnline(online, text) {
  els.publisherPill.dataset.state = online ? 'online' : 'offline';
  els.publisherPill.textContent = text ?? (online ? 'Android: conectado' : 'Android: sin conexión');
}

function setVideoLive(live) {
  els.videoStage.classList.toggle('is-live', live);
  els.liveBadge.hidden = !live;
}

function getEffectiveQrMode() {
  const hasRemote = Boolean(app.session?.publicUrl);
  const hasLocal = Array.isArray(app.session?.addresses) && app.session.addresses.length > 0;
  if (app.qrMode === 'remote' && hasRemote) return 'remote';
  if (app.qrMode === 'local' && hasLocal) return 'local';
  if (hasRemote) return 'remote';
  if (hasLocal) return 'local';
  return null;
}

function renderQr() {
  const session = app.session;
  if (!session || session.requiresToken || !session.token) {
    els.qrBox.hidden = true;
    els.qrModeSwitch.hidden = true;
    return;
  }

  const hasRemote = Boolean(session.publicUrl);
  const hasLocal = Array.isArray(session.addresses) && session.addresses.length > 0;
  els.qrModeSwitch.hidden = !(hasRemote && hasLocal);

  const mode = getEffectiveQrMode();
  if (!mode) {
    els.qrBox.hidden = true;
    return;
  }

  els.btnQrLocal.classList.toggle('is-active', mode === 'local');
  els.btnQrRemote.classList.toggle('is-active', mode === 'remote');

  const targetUrl = mode === 'remote'
    ? session.publicUrl
    : `http://${session.addresses[0]}:${session.port}`;

  els.qrModeLabel.textContent = mode === 'remote' ? 'QR Remoto (Túnel HTTPS)' : 'QR Red local';
  els.qrTargetUrl.textContent = targetUrl;

  const tokenParam = getUrlTokenParam();
  const tokenQuery = tokenParam ? `&token=${encodeURIComponent(tokenParam)}` : '';
  els.qrImage.src = `/api/qr.svg?url=${encodeURIComponent(targetUrl)}${tokenQuery}&_=${Date.now()}`;
  els.qrBox.hidden = false;
}

function renderSession(syncInputs = true) {
  const session = app.session;
  if (!session) return;

  if (Array.isArray(session.iceServers)) {
    app.iceServers = session.iceServers;
  }

  els.pcPort.textContent = String(session.port);
  els.pcToken.textContent = session.token ?? 'Token requerido (?token=...)';
  els.ipList.replaceChildren();

  const addresses = Array.isArray(session.addresses) ? session.addresses : [];
  if (addresses.length === 0) {
    const li = document.createElement('li');
    li.textContent = 'Sin IP de red local detectada';
    els.ipList.append(li);
  } else {
    for (const ip of addresses) {
      const li = document.createElement('li');
      const code = document.createElement('code');
      code.textContent = ip;
      li.append(code);
      els.ipList.append(li);
    }
  }

  if (session.publicUrl) {
    els.pcPublicUrl.textContent = session.publicUrl;
    els.remoteUrlRow.hidden = false;
  } else {
    els.remoteUrlRow.hidden = true;
    els.pcPublicUrl.textContent = '—';
  }

  const canConfigure = Boolean(session.canConfigure);
  els.remoteDetails.hidden = !canConfigure;
  if (canConfigure) {
    const tunnel = session.tunnel ?? { state: 'stopped', url: '', error: '' };
    if (tunnel.state === 'running') {
      els.btnTunnelToggle.textContent = 'Detener túnel';
      els.btnTunnelToggle.classList.remove('btn-primary');
      els.btnTunnelToggle.classList.add('btn-danger');
      els.btnTunnelToggle.disabled = false;
      els.tunnelStatus.textContent = 'Túnel cloudflared activo';
    } else if (tunnel.state === 'starting') {
      els.btnTunnelToggle.textContent = 'Iniciando túnel…';
      els.btnTunnelToggle.disabled = true;
      els.tunnelStatus.textContent = 'Esperando URL de cloudflared…';
    } else {
      els.btnTunnelToggle.textContent = 'Iniciar túnel (cloudflared)';
      els.btnTunnelToggle.classList.add('btn-primary');
      els.btnTunnelToggle.classList.remove('btn-danger');
      els.btnTunnelToggle.disabled = false;
      els.tunnelStatus.textContent = tunnel.error ? tunnel.error : 'Túnel inactivo';
    }

    if (syncInputs) {
      els.inputPublicUrl.value = session.manualPublicUrl ?? '';
      els.inputUseStun.checked = Boolean(session.useStun);
      els.inputTurnUrl.value = session.turnUrl ?? '';
      els.inputTurnUser.value = session.turnUsername ?? '';
      els.inputTurnPass.value = '';
      els.inputTurnPass.placeholder = session.hasTurnCredential ? 'Guardada (dejá vacío para mantener)' : 'Opcional';
    }
  }

  renderQr();
}

function getUrlTokenParam() {
  try {
    return new URLSearchParams(location.search).get('token') ?? '';
  } catch {
    return '';
  }
}

// ---------------------------------------------------------------------------
// Señalización (WebSocket con el servidor de la PC)
// ---------------------------------------------------------------------------

async function loadSession() {
  const tokenParam = getUrlTokenParam();
  const suffix = tokenParam ? `?token=${encodeURIComponent(tokenParam)}` : '';
  const response = await fetch(`/api/session${suffix}`, { cache: 'no-store' });
  if (!response.ok) throw new Error(`HTTP ${response.status}`);
  const data = await response.json();
  if (!data || !Number.isFinite(data.port)) {
    throw new Error('Respuesta de sesión inválida');
  }
  return data;
}

function wsSend(payload) {
  const ws = app.ws;
  if (!ws || ws.readyState !== WebSocket.OPEN) return false;
  try {
    ws.send(JSON.stringify(payload));
    return true;
  } catch {
    return false;
  }
}

function sendSignal(data) {
  return wsSend({ type: 'signal', data });
}

function scheduleReconnect() {
  if (!app.reconnect) return;
  clearTimeout(app.wsTimer);
  const delays = [1000, 2000, 4000, 8000];
  const delay = delays[Math.min(app.wsAttempt, delays.length - 1)];
  app.wsAttempt += 1;
  app.wsTimer = setTimeout(async () => {
    app.wsTimer = null;
    if (!app.reconnect) return;
    if (!app.session) {
      try {
        app.session = await loadSession();
        renderSession(true);
      } catch {
        // El servidor sigue sin responder; se reintenta abajo.
      }
    }
    connectSignaling();
  }, delay);
}

function connectSignaling() {
  if (!app.reconnect) return;
  clearTimeout(app.wsTimer);
  app.wsTimer = null;

  const previous = app.ws;
  app.ws = null;
  if (previous) {
    previous.onopen = null;
    previous.onmessage = null;
    previous.onclose = null;
    previous.onerror = null;
    try {
      previous.close();
    } catch {
      // Ya estaba cerrada.
    }
  }

  if (!app.session) {
    setStatus('error', 'No se pudo consultar /api/session', 'Reintentando…');
    scheduleReconnect();
    return;
  }

  if (app.session.requiresToken || !app.session.token) {
    setStatus(
      'error',
      'Token requerido para acceso externo',
      'Abrí http://localhost:8080 en la PC o agregá ?token=... a esta URL.',
    );
    return;
  }

  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const url = `${protocol}//${location.host}/ws?role=viewer&token=${encodeURIComponent(app.session.token)}`;

  setStatus('connecting', 'Conectando al servidor local…', location.host || 'local');

  let ws;
  try {
    ws = new WebSocket(url);
  } catch (error) {
    setStatus('error', 'No se pudo abrir la señalización', error.message);
    scheduleReconnect();
    return;
  }
  app.ws = ws;

  ws.onopen = () => {
    if (app.ws !== ws) return;
    app.wsAttempt = 0;
    setStatus('waiting', 'Esperando a que Android inicie la transmisión…', 'Señalización conectada');
    addLog('Señalización conectada con el servidor local', true);
  };

  ws.onmessage = (event) => {
    if (app.ws !== ws) return;
    let message;
    try {
      message = JSON.parse(event.data);
    } catch {
      return;
    }
    handleSignalingMessage(message);
  };

  ws.onclose = (event) => {
    if (app.ws !== ws) return;
    app.ws = null;
    teardownPeer(null);

    if (event.code === 4001) {
      app.reconnect = false;
      setStatus('error', 'Otra pestaña tomó la sesión', 'Cerrá esta pestaña o pulsá “Reconectar”.');
      addLog('La sesión de visor fue reemplazada por otra pestaña', true);
      return;
    }

    setStatus('warning', 'Sin conexión con el servidor local', 'Reintentando automáticamente…');
    addLog('Señalización cerrada; reintentando');
    scheduleReconnect();
  };

  ws.onerror = () => {
    // El evento close dispara el reintento.
  };
}

function handleSignalingMessage(message) {
  if (!message || typeof message !== 'object') return;

  switch (message.type) {
    case 'config':
      if (Array.isArray(message.iceServers)) {
        app.iceServers = message.iceServers;
        if (app.iceServers.length > 0) {
          addLog(`Configuración ICE actualizada (${app.iceServers.length} servidor/es)`);
        }
      }
      break;

    case 'publisher-ready':
      ensurePeer();
      setPublisherOnline(true, 'Android: conectado');
      setStatus('connecting', 'Android conectado', 'Esperando oferta de video…');
      addLog('Android disponible; esperando oferta WebRTC', true);
      break;

    case 'reset-peer':
      teardownPeer(null);
      setPublisherOnline(true, 'Android: conectado');
      setStatus('connecting', 'Reiniciando sesión de video…', 'Esperando nueva oferta de Android');
      addLog('Sesión WebRTC reiniciada');
      break;

    case 'publisher-left':
      teardownPeer(null);
      setStatus('waiting', 'Android dejó de transmitir', 'Iniciá la transmisión en la app para reconectar.');
      addLog('Android se desconectó', true);
      break;

    case 'viewer-ready':
    case 'viewer-left':
    case 'replaced':
      break;

    case 'signal':
      if (message.data && typeof message.data === 'object') {
        handleSignalData(message.data);
      }
      break;

    default:
      break;
  }
}

function handleSignalData(data) {
  if (data.type === 'offer') {
    if (typeof data.sdp === 'string' && data.sdp.length > 0) {
      void acceptOffer(data.sdp);
    }
  } else if (data.type === 'candidate') {
    if (typeof data.candidate === 'string' && data.candidate.length > 0) {
      addRemoteCandidate(data);
    }
  }
}

function requestNewSession() {
  return wsSend({ type: 'viewer-request' });
}

function restartSession(reason) {
  addLog(reason, true);
  teardownPeer(null);
  if (!requestNewSession()) {
    setStatus('warning', 'Sin conexión con Android', 'Esperando que vuelva la señalización…');
    return;
  }
  setPublisherOnline(true, 'Android: conectado');
  setStatus('connecting', 'Reiniciando sesión de video…', 'Solicitando nueva oferta a Android');
}

// ---------------------------------------------------------------------------
// WebRTC (lado visor)
// ---------------------------------------------------------------------------

function newPeerDiag() {
  return {
    startedAt: Date.now(),
    endedAt: null,
    connectionState: 'new',
    iceConnectionState: 'new',
    iceGatheringState: 'new',
    localCandidates: 0,
    localHost: 0,
    localSrflx: 0,
    localPrflx: 0,
    localRelay: 0,
    localOther: 0,
    localList: [],
    remoteCandidates: 0,
    remoteHost: 0,
    remoteSrflx: 0,
    remotePrflx: 0,
    remoteRelay: 0,
    remoteOther: 0,
    remoteList: [],
    pendingRemote: 0,
    rejectedRemote: 0,
    lastRejectedError: null,
    iceErrors: 0,
    lastIceError: null,
    iceErrorKeys: [],
    selectedPair: null,
  };
}

function parseIceCandidate(candidate) {
  const text = typeof candidate === 'string' ? candidate.trim() : '';
  const typeMatch = /\btyp\s+([a-z0-9]+)/i.exec(text);
  const type = typeMatch ? typeMatch[1].toLowerCase() : 'desconocido';
  const parts = text.split(/\s+/);
  const protocol = (parts[2] ?? '').toLowerCase();
  const address = parts[4] ?? '';
  const port = parts[5] ?? '';
  const summary = address && port
    ? `${type} ${address}:${port}${protocol ? ` ${protocol}` : ''}`
    : type;
  return { type, protocol, address, port, summary };
}

function recordPeerCandidate(direction, candidateText) {
  const diag = app.peerDiag;
  if (!diag) return null;
  const parsed = parseIceCandidate(candidateText);
  const side = direction === 'local' ? 'local' : 'remote';
  const typeKey = CANDIDATE_TYPE_KEYS[parsed.type] ?? 'Other';
  diag[`${side}Candidates`] += 1;
  diag[`${side}${typeKey}`] += 1;
  const list = diag[`${side}List`];
  const isNew = !list.includes(parsed.summary);
  if (isNew && list.length < 24) list.push(parsed.summary);
  return { ...parsed, isNew };
}

function describeIceCandidateError(event) {
  const url = event.url || '';
  const target = url || [event.address, event.port].filter(Boolean).join(':') || 'servidor ICE';
  const text = event.errorText || `error ICE ${event.errorCode}`;
  return `${target} — ${text} (código ${event.errorCode})`;
}

function snapshotPeerDiag() {
  const diag = app.peerDiag;
  if (!diag) return;
  app.lastPeerDiag = {
    ...diag,
    endedAt: Date.now(),
    localList: [...diag.localList],
    remoteList: [...diag.remoteList],
    iceErrorKeys: [...diag.iceErrorKeys],
  };
  app.peerDiag = null;
}

function formatPeerCandidateCounts(diag, side) {
  if (!diag) return 'sin datos';
  const total = diag[`${side}Candidates`] ?? 0;
  if (total === 0) return 'ninguno';
  const parts = [];
  for (const key of ['Host', 'Srflx', 'Prflx', 'Relay', 'Other']) {
    const count = diag[`${side}${key}`] ?? 0;
    if (count > 0) parts.push(`${key.toLowerCase()} ${count}`);
  }
  return `${total} (${parts.join(', ')})`;
}

function formatPeerCandidateList(diag, side) {
  if (!diag) return 'sin datos';
  const counts = formatPeerCandidateCounts(diag, side);
  const list = diag[`${side}List`] ?? [];
  if (list.length === 0) return counts;
  const shown = list.slice(0, 8).join(', ');
  const more = list.length > 8 ? ', …' : '';
  return `${counts}: ${shown}${more}`;
}

function formatPeerStates(diag) {
  if (!diag) return 'sin sesión WebRTC';
  return `conexión ${diag.connectionState ?? '—'} · ICE ${diag.iceConnectionState ?? '—'} · recolección ${diag.iceGatheringState ?? '—'}`;
}

async function refreshPeerStats(pc) {
  if (!pc || typeof pc.getStats !== 'function' || app.pc !== pc) return false;
  let stats;
  try {
    stats = await pc.getStats();
  } catch {
    return false;
  }
  if (app.pc !== pc) return false;
  const diag = app.peerDiag;
  if (!diag) return false;

  const reports = new Map();
  stats.forEach((report) => reports.set(report.id, report));

  let pair = null;
  for (const report of reports.values()) {
    if (report.type === 'transport' && report.selectedCandidatePairId) {
      pair = reports.get(report.selectedCandidatePairId) ?? null;
      if (pair) break;
    }
  }
  if (!pair) {
    const pairs = [];
    for (const report of reports.values()) {
      if (report.type === 'candidate-pair') pairs.push(report);
    }
    pair =
      pairs.find((item) => item.nominated && item.state === 'succeeded') ??
      pairs.find((item) => item.state === 'succeeded') ??
      pairs.find((item) => item.nominated) ??
      null;
  }

  let summary = null;
  if (pair) {
    const describe = (candidate) => {
      if (!candidate) return 'desconocido';
      const type = candidate.candidateType ?? 'desconocido';
      const address = candidate.address ?? candidate.ip ?? '';
      const port = candidate.port ?? '';
      const protocol = candidate.protocol ? ` ${candidate.protocol}` : '';
      return address && port ? `${type} ${address}:${port}${protocol}` : type;
    };
    const local = describe(reports.get(pair.localCandidateId));
    const remote = describe(reports.get(pair.remoteCandidateId));
    const flags = [pair.state, pair.nominated ? 'nominado' : null].filter(Boolean).join(', ');
    summary = `local ${local} ↔ remoto ${remote}${flags ? ` (${flags})` : ''}`;
  }

  if (diag.selectedPair === summary) return false;
  diag.selectedPair = summary;
  return true;
}

function schedulePeerStats(pc) {
  if (!pc || app.pc !== pc) return;
  void refreshPeerStats(pc).then((changed) => {
    if (changed && app.pc === pc && app.diagnostics) renderDiagnostics();
  });
}

function scheduleDiagRender() {
  if (app.diagRenderQueued || !app.diagnostics) return;
  app.diagRenderQueued = true;
  queueMicrotask(() => {
    app.diagRenderQueued = false;
    if (app.diagnostics) renderDiagnostics();
  });
}

function pickPeerDiagForHints() {
  const current = app.peerDiag;
  const last = app.lastPeerDiag;
  if (!current) return last;
  const isConnected = (diag) =>
    diag.connectionState === 'connected' ||
    diag.iceConnectionState === 'connected' ||
    diag.iceConnectionState === 'completed';
  if (isConnected(current)) return current;
  const isFailed = (diag) =>
    Boolean(diag) && (diag.connectionState === 'failed' || diag.iceConnectionState === 'failed');
  if (isFailed(current)) return current;
  if (isFailed(last)) return last;
  return current;
}

function ensurePeer() {
  teardownPeer(null);

  const iceServers = Array.isArray(app.iceServers) ? app.iceServers : [];
  const pc = new RTCPeerConnection({ iceServers, bundlePolicy: 'max-bundle' });
  app.pc = pc;
  app.remoteSet = false;
  app.pendingCandidates = [];
  app.peerDiag = newPeerDiag();
  app.peerStatsTimer = setInterval(() => {
    if (app.pc !== pc) return;
    void refreshPeerStats(pc).then((changed) => {
      if (changed && app.pc === pc && app.diagnostics) renderDiagnostics();
    });
  }, 2000);
  renderRecording();
  renderZoom();

  pc.onicecandidate = (event) => {
    if (app.pc !== pc) return;
    const candidate = event.candidate;
    if (!candidate) return;
    const recorded = recordPeerCandidate('local', candidate.candidate);
    if (recorded?.isNew) {
      addLog(`Candidato ICE local (PC): ${recorded.summary}`);
      scheduleDiagRender();
    }
    sendSignal({
      type: 'candidate',
      candidate: candidate.candidate,
      sdpMid: candidate.sdpMid ?? undefined,
      sdpMLineIndex: candidate.sdpMLineIndex ?? 0,
    });
  };

  pc.onicecandidateerror = (event) => {
    if (app.pc !== pc || !app.peerDiag) return;
    const error = describeIceCandidateError(event);
    app.peerDiag.iceErrors += 1;
    app.peerDiag.lastIceError = error;
    const key = `${event.errorCode ?? ''}|${event.url ?? ''}`;
    if (!app.peerDiag.iceErrorKeys.includes(key)) {
      app.peerDiag.iceErrorKeys.push(key);
      addLog(`Error ICE en la PC: ${error}`, true);
    }
    scheduleDiagRender();
  };

  pc.oniceconnectionstatechange = () => {
    if (app.pc !== pc || !app.peerDiag) return;
    app.peerDiag.iceConnectionState = pc.iceConnectionState;
    addLog(
      `Estado ICE (PC): ${pc.iceConnectionState}`,
      pc.iceConnectionState === 'failed' || pc.iceConnectionState === 'disconnected',
    );
    schedulePeerStats(pc);
    scheduleDiagRender();
  };

  pc.onicegatheringstatechange = () => {
    if (app.pc !== pc || !app.peerDiag) return;
    app.peerDiag.iceGatheringState = pc.iceGatheringState;
    if (pc.iceGatheringState === 'complete') {
      addLog(`Recolección ICE (PC) completa: locales ${formatPeerCandidateCounts(app.peerDiag, 'local')}`);
    }
    scheduleDiagRender();
  };

  pc.ontrack = (event) => {
    if (app.pc !== pc) return;
    let stream = event.streams && event.streams[0];
    if (!stream) {
      stream = new MediaStream();
      stream.addTrack(event.track);
    }
    els.video.srcObject = stream;
    els.video.play().catch(() => {
      // autoplay silenciado: no debería fallar, pero si falla queda el botón de play nativo.
    });
    addLog('Pista de video recibida; esperando fotogramas');
  };

  pc.ondatachannel = (event) => {
    if (app.pc !== pc) return;
    if (event.channel.label !== 'control') return;
    attachControl(event.channel);
  };

  pc.onconnectionstatechange = () => {
    if (app.pc !== pc) return;
    if (app.peerDiag) app.peerDiag.connectionState = pc.connectionState;
    if (
      pc.connectionState === 'connected' ||
      pc.connectionState === 'failed' ||
      pc.connectionState === 'disconnected'
    ) {
      schedulePeerStats(pc);
    }
    scheduleDiagRender();
    handlePeerState(pc.connectionState);
  };

  return pc;
}

function handlePeerState(state) {
  switch (state) {
    case 'connected':
      setStatus('live', 'Transmitiendo en directo', 'Video y control conectados con Android');
      setPublisherOnline(true, 'Android: transmitiendo');
      addLog('WebRTC conectado', true);
      break;

    case 'connecting':
      setStatus('connecting', 'Negociando video…', 'Estableciendo conexión WebRTC con Android');
      break;

    case 'disconnected':
      setStatus('warning', 'Conexión inestable', 'Intentando recuperar el video…');
      break;

    case 'failed':
      restartSession('La conexión WebRTC falló; solicitando nueva sesión');
      break;

    case 'closed':
      break;

    default:
      break;
  }
}

async function acceptOffer(sdp) {
  const reuse = app.pc && !app.remoteSet;
  const pc = reuse ? app.pc : ensurePeer();
  if (!pc) return;

  try {
    await pc.setRemoteDescription({ type: 'offer', sdp });
    if (app.pc !== pc) return;
    app.remoteSet = true;
    flushRemoteCandidates();

    const answer = await pc.createAnswer();
    if (app.pc !== pc) return;

    await pc.setLocalDescription(answer);
    if (app.pc !== pc) return;

    const localSdp = pc.localDescription?.sdp ?? answer.sdp;
    if (!sendSignal({ type: 'answer', sdp: localSdp })) {
      throw new Error('la señalización se cerró antes de enviar la respuesta');
    }
    if (pc.connectionState === 'new' || pc.connectionState === 'connecting') {
      setStatus('connecting', 'Negociando video…', 'Estableciendo conexión directa con Android');
    }
    addLog('Oferta aceptada; respuesta SDP enviada');
  } catch (error) {
    if (app.pc !== pc) return;
    restartSession(`No se pudo aceptar la oferta: ${error.message}`);
  }
}

function applyRemoteCandidate(pc, init) {
  pc.addIceCandidate(init).catch((error) => {
    if (app.pc !== pc) return;
    if (app.peerDiag) {
      app.peerDiag.rejectedRemote += 1;
      app.peerDiag.lastRejectedError = error.message;
    }
    addLog(`Candidato ICE remoto rechazado: ${error.message}`);
    scheduleDiagRender();
  });
}

function addRemoteCandidate(data) {
  const pc = app.pc;
  if (!pc) return;

  const init = {
    candidate: data.candidate,
    sdpMid: typeof data.sdpMid === 'string' ? data.sdpMid : undefined,
    sdpMLineIndex: Number.isInteger(data.sdpMLineIndex) ? data.sdpMLineIndex : 0,
  };

  const recorded = recordPeerCandidate('remote', data.candidate);
  if (recorded?.isNew) addLog(`Candidato ICE remoto (Android): ${recorded.summary}`);

  if (!app.remoteSet) {
    app.pendingCandidates.push(init);
    if (app.peerDiag) app.peerDiag.pendingRemote = app.pendingCandidates.length;
    scheduleDiagRender();
    return;
  }

  applyRemoteCandidate(pc, init);
}

function flushRemoteCandidates() {
  const pc = app.pc;
  if (!pc || !app.remoteSet) return;

  if (app.peerDiag) app.peerDiag.pendingRemote = 0;
  const queued = app.pendingCandidates.splice(0);
  for (const init of queued) {
    applyRemoteCandidate(pc, init);
  }
  scheduleDiagRender();
}

function teardownPeer(reason) {
  const pc = app.pc;
  app.pc = null;
  app.remoteSet = false;
  app.pendingCandidates = [];
  clearInterval(app.peerStatsTimer);
  app.peerStatsTimer = null;
  snapshotPeerDiag();

  const channel = app.control;
  app.control = null;
  if (channel) {
    channel.onopen = null;
    channel.onclose = null;
    channel.onmessage = null;
    channel.onerror = null;
    try {
      channel.close();
    } catch {
      // Ya estaba cerrado.
    }
  }

  if (pc) {
    pc.onicecandidate = null;
    pc.onicecandidateerror = null;
    pc.oniceconnectionstatechange = null;
    pc.onicegatheringstatechange = null;
    pc.ontrack = null;
    pc.ondatachannel = null;
    pc.onconnectionstatechange = null;
    try {
      pc.close();
    } catch {
      // Ya estaba cerrada.
    }
  }

  try {
    els.video.pause();
  } catch {
    // Sin video montado.
  }
  els.video.srcObject = null;
  setVideoLive(false);

  clearTimeout(app.zoomSendTimer);
  app.zoomSendTimer = null;
  app.pendingZoomRatio = null;
  app.zoomDragging = false;
  app.zoom = { ...DEFAULT_ZOOM };

  app.recording = { ...OFFLINE_RECORDING };
  app.photo = { ...DEFAULT_PHOTO };
  clearCommandError();
  renderRecording();
  renderZoom();
  renderPhoto();
  setPublisherOnline(false, 'Android: sin conexión');

  if (reason) addLog(reason);
  if (app.diagnostics) renderDiagnostics();
}

// ---------------------------------------------------------------------------
// Canal de control (DataChannel "control")
// ---------------------------------------------------------------------------

function attachControl(channel) {
  app.control = channel;
  let opened = false;

  const handleOpen = () => {
    if (opened || app.control !== channel) return;
    opened = true;
    addLog('Canal de control abierto', true);
    sendControl({ type: 'state.request' });
    renderRecording();
    renderZoom();
  };

  channel.onopen = handleOpen;

  channel.onclose = () => {
    if (app.control !== channel) return;
    app.control = null;

    if (app.pc && app.pc.connectionState !== 'closed') {
      restartSession('Canal de control cerrado; reiniciando sesión');
      return;
    }

    app.recording = { ...OFFLINE_RECORDING };
    app.zoom = { ...DEFAULT_ZOOM };
    app.photo = { ...DEFAULT_PHOTO };
    renderRecording();
    renderZoom();
    renderPhoto();
    addLog('Canal de control cerrado');
  };

  channel.onerror = () => {};

  channel.onmessage = (event) => {
    if (app.control !== channel) return;
    if (typeof event.data !== 'string') return;
    let message;
    try {
      message = JSON.parse(event.data);
    } catch {
      return;
    }
    handleControlMessage(message);
  };

  if (channel.readyState === 'open') handleOpen();
  renderRecording();
  renderZoom();
  renderPhoto();
}

function sendControl(payload) {
  const channel = app.control;
  if (!channel || channel.readyState !== 'open') return false;
  try {
    channel.send(JSON.stringify(payload));
    return true;
  } catch {
    return false;
  }
}

function isControlOpen() {
  return Boolean(app.control && app.control.readyState === 'open');
}

function handleControlMessage(message) {
  if (!message || typeof message !== 'object') return;

  if (message.type === 'recording.state') {
    const state = typeof message.state === 'string' && VALID_STATES.has(message.state) ? message.state : 'error';
    const previous = app.recording.state;
    const duration = Number(message.durationMs);

    app.recording = {
      cameraActive: Boolean(message.cameraActive),
      state,
      durationMs: Number.isFinite(duration) ? Math.max(0, duration) : 0,
      file: typeof message.file === 'string' && message.file.length > 0 ? message.file : null,
      error: typeof message.error === 'string' && message.error.length > 0 ? message.error : null,
      receivedAt: performance.now(),
    };

    if (message.zoom && typeof message.zoom === 'object') {
      const min = Number(message.zoom.min);
      const max = Number(message.zoom.max);
      const ratio = Number(message.zoom.ratio);
      if (Number.isFinite(min) && Number.isFinite(max) && Number.isFinite(ratio)) {
        const cleanMin = Math.max(0.1, min);
        const cleanMax = Math.max(cleanMin, max);
        app.zoom = {
          min: cleanMin,
          max: cleanMax,
          ratio: Math.min(cleanMax, Math.max(cleanMin, ratio)),
        };
      }
    }

    if (message.photo && typeof message.photo === 'object') {
      const previousPhoto = app.photo;
      const nextPhoto = {
        inProgress: Boolean(message.photo.inProgress),
        file: typeof message.photo.file === 'string' && message.photo.file.length > 0 ? message.photo.file : null,
        error: typeof message.photo.error === 'string' && message.photo.error.length > 0 ? message.photo.error : null,
      };
      app.photo = nextPhoto;
      if (nextPhoto.error && nextPhoto.error !== previousPhoto.error) {
        addLog(`Foto rechazada: ${nextPhoto.error}`, true);
      } else if (nextPhoto.file && nextPhoto.file !== previousPhoto.file) {
        addLog(`Foto guardada: ${baseName(nextPhoto.file)}`, true);
      }
    }

    if (previous !== state) {
      const important = state === 'recording' || state === 'paused' || state === 'error' || state === 'idle';
      addLog(`Grabación: ${STATE_LABELS[state] ?? state}`, important);
      if (state !== 'error') clearCommandError();
    }

    renderRecording();
    renderZoom();
    renderPhoto();
    return;
  }

  if (message.type === 'command.error') {
    const text =
      typeof message.message === 'string' && message.message.length > 0
        ? message.message
        : 'La app rechazó el comando.';
    showCommandError(text);
    addLog(`Comando rechazado: ${text}`, true);
  }
}

function showCommandError(text) {
  els.commandError.textContent = text;
  els.commandError.hidden = false;
  clearTimeout(app.commandErrorTimer);
  app.commandErrorTimer = setTimeout(clearCommandError, 5000);
}

function clearCommandError() {
  clearTimeout(app.commandErrorTimer);
  app.commandErrorTimer = null;
  els.commandError.hidden = true;
  els.commandError.textContent = '';
}

// ---------------------------------------------------------------------------
// Panel de grabación y Zoom
// ---------------------------------------------------------------------------

function renderRecording() {
  const rec = app.recording;
  const controlOpen = isControlOpen();
  const state = rec.state;

  els.recBadge.dataset.state = state;
  els.recBadge.textContent = STATE_LABELS[state] ?? state;
  els.recTimer.dataset.state = state;

  els.btnStart.disabled = !controlOpen || !rec.cameraActive || !(state === 'idle' || state === 'error');
  els.btnPause.disabled = !controlOpen || state !== 'recording';
  els.btnResume.disabled = !controlOpen || state !== 'paused';
  els.btnStop.disabled = !controlOpen || !(state === 'starting' || state === 'recording' || state === 'paused');

  let hint;
  if (state === 'offline') {
    hint = app.pc
      ? 'Canal de control no disponible; esperando conexión con la app…'
      : 'Conectá con Android para ver el estado y controlar la grabación.';
  } else if (!controlOpen) {
    hint = 'Canal de control no disponible; esperando conexión con la app…';
  } else if (!rec.cameraActive && (state === 'idle' || state === 'error')) {
    hint = 'Android tiene la cámara inactiva. Iniciá la transmisión en la app.';
  } else {
    switch (state) {
      case 'idle':
        hint = 'Listo para grabar. “Iniciar grabación” crea un MP4 nuevo en el teléfono.';
        break;
      case 'starting':
        hint = 'La app está preparando el archivo MP4…';
        break;
      case 'recording':
        hint = 'Grabando en el teléfono. Podés pausar o detener desde acá.';
        break;
      case 'paused':
        hint = 'Grabación en pausa; el archivo sigue abierto en el teléfono.';
        break;
      case 'stopping':
        hint = 'La app está finalizando el archivo MP4…';
        break;
      case 'error':
        hint = 'La última operación de grabación falló. Podés reintentar.';
        break;
      default:
        hint = '';
        break;
    }
  }
  els.recHint.textContent = hint;

  if (rec.file) {
    els.recFileLabel.textContent = state === 'idle' || state === 'error' ? 'Último archivo' : 'Archivo';
    els.recFile.textContent = baseName(rec.file);
    els.recFile.title = rec.file;
    els.recFileRow.hidden = false;
  } else {
    els.recFileRow.hidden = true;
    els.recFile.textContent = '—';
    els.recFile.title = '';
  }

  if (rec.error) {
    els.recError.textContent = rec.error;
    els.recError.hidden = false;
  } else {
    els.recError.hidden = true;
    els.recError.textContent = '';
  }

  updateTimer(true);
}

function renderPhoto() {
  const rec = app.recording;
  const photo = app.photo;
  const controlOpen = isControlOpen();
  const cameraReady = controlOpen && rec.cameraActive;

  els.btnPhoto.disabled = !cameraReady || photo.inProgress;
  els.btnPhoto.textContent = photo.inProgress ? 'Tomando foto…' : 'Tomar foto';

  if (photo.file) {
    els.photoFileLabel.textContent = 'Última foto';
    els.photoFile.textContent = baseName(photo.file);
    els.photoFile.title = photo.file;
    els.photoFileRow.hidden = false;
  } else {
    els.photoFileRow.hidden = true;
    els.photoFile.textContent = '—';
    els.photoFile.title = '';
  }

  if (photo.error) {
    els.photoError.textContent = photo.error;
    els.photoError.hidden = false;
  } else {
    els.photoError.hidden = true;
    els.photoError.textContent = '';
  }
}

function buildZoomPresetValues(min, max) {
  const candidates = [];
  if (min <= 0.65) candidates.push(Number(min.toFixed(1)));
  for (const preset of [1, 2, 3, 5, 8]) {
    if (preset >= min - 0.01 && preset <= max + 0.01) {
      candidates.push(Math.min(max, Math.max(min, preset)));
    }
  }
  if (max > 1.05 && candidates.every((v) => Math.abs(v - max) > 0.25)) {
    candidates.push(Number(max.toFixed(1)));
  }
  const unique = [];
  for (const v of candidates) {
    if (unique.every((u) => Math.abs(u - v) > 0.05)) unique.push(v);
  }
  return unique;
}

function renderZoom() {
  const controlOpen = isControlOpen();
  const rec = app.recording;
  const { min, max, ratio } = app.zoom;
  const supported = max - min > 0.02;
  const enabled = controlOpen && rec.cameraActive && supported;

  els.zoomValue.textContent = `${ratio.toFixed(1)}×`;
  els.zoomSlider.min = String(min);
  els.zoomSlider.max = String(max);
  if (!app.zoomDragging) {
    els.zoomSlider.value = String(ratio);
  }
  els.zoomSlider.disabled = !enabled;
  els.btnZoomOut.disabled = !enabled || ratio <= min + 0.01;
  els.btnZoomIn.disabled = !enabled || ratio >= max - 0.01;

  if (!controlOpen || !rec.cameraActive) {
    els.zoomHint.textContent = 'Conectá con Android para ajustar el zoom en vivo.';
  } else if (!supported) {
    els.zoomHint.textContent = 'La cámara activa no reporta rango de zoom ajustable.';
  } else {
    els.zoomHint.textContent = `Rango disponible: ${min.toFixed(1)}× a ${max.toFixed(1)}× (se aplica al video en vivo y a la grabación MP4).`;
  }

  const presetKey = supported ? `${min.toFixed(2)}:${max.toFixed(2)}` : 'none';
  if (presetKey !== app.lastPresetsKey) {
    app.lastPresetsKey = presetKey;
    els.zoomPresets.replaceChildren();
    if (supported) {
      for (const value of buildZoomPresetValues(min, max)) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'chip-btn';
        btn.dataset.ratio = String(value);
        btn.textContent = `${Number.isInteger(value) ? value : value.toFixed(1)}×`;
        btn.addEventListener('click', () => setRemoteZoom(value, true));
        els.zoomPresets.append(btn);
      }
    }
  }

  for (const btn of els.zoomPresets.querySelectorAll('button')) {
    const val = Number(btn.dataset.ratio);
    btn.disabled = !enabled;
    btn.classList.toggle('is-active', enabled && Math.abs(val - ratio) < 0.08);
  }
}

function setRemoteZoom(targetRatio, immediate = false) {
  const { min, max } = app.zoom;
  if (max - min <= 0.02 || !isControlOpen()) return;
  const clamped = Number(Math.min(max, Math.max(min, targetRatio)).toFixed(2));
  app.zoom.ratio = clamped;
  els.zoomValue.textContent = `${clamped.toFixed(1)}×`;
  if (!app.zoomDragging) {
    els.zoomSlider.value = String(clamped);
  }
  app.pendingZoomRatio = clamped;

  const flush = () => {
    clearTimeout(app.zoomSendTimer);
    app.zoomSendTimer = null;
    if (app.pendingZoomRatio == null) return;
    const value = app.pendingZoomRatio;
    app.pendingZoomRatio = null;
    sendControl({ type: 'camera.zoom', ratio: value });
  };

  if (immediate) {
    flush();
  } else if (!app.zoomSendTimer) {
    app.zoomSendTimer = setTimeout(flush, 75);
  }
}

function updateTimer(force = false) {
  const rec = app.recording;
  let ms = rec.durationMs;
  if (isControlOpen() && rec.state === 'recording') {
    ms += Math.max(0, performance.now() - rec.receivedAt);
  }
  const text = rec.state === 'offline' ? '00:00:00' : formatDuration(ms);
  if (force || text !== app.lastTimerText) {
    app.lastTimerText = text;
    els.recTimer.textContent = text;
  }
}

function formatDuration(ms) {
  const totalSeconds = Math.floor(Math.max(0, ms) / 1000);
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  return [hours, minutes, seconds].map((value) => String(value).padStart(2, '0')).join(':');
}

function baseName(filePath) {
  const parts = String(filePath).split(/[\\/]/);
  return parts[parts.length - 1] || filePath;
}

function sendCommand(type) {
  clearCommandError();
  if (!isControlOpen()) {
    showCommandError('Sin conexión con Android; no se envió el comando.');
    return;
  }
  if (!sendControl({ type })) {
    showCommandError('No se pudo enviar el comando a Android.');
  }
}

// ---------------------------------------------------------------------------
// Configuración de red remota y túnel
// ---------------------------------------------------------------------------

function showNetError(text) {
  els.netConfigError.textContent = text;
  els.netConfigError.hidden = !text;
}

async function saveNetworkConfig() {
  showNetError('');
  els.netConfigMsg.textContent = 'Guardando…';
  els.btnSaveNetConfig.disabled = true;
  try {
    const payload = {
      publicUrl: els.inputPublicUrl.value.trim(),
      useStun: els.inputUseStun.checked,
      turnUrl: els.inputTurnUrl.value.trim(),
      turnUsername: els.inputTurnUser.value.trim(),
      turnCredential: els.inputTurnPass.value.trim() ? els.inputTurnPass.value.trim() : null,
    };
    const res = await fetch('/api/config', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
    app.session = data;
    renderSession(true);
    els.netConfigMsg.textContent = 'Configuración guardada.';
    addLog('Configuración de red / ICE guardada', true);
  } catch (error) {
    els.netConfigMsg.textContent = '';
    showNetError(error.message);
  } finally {
    els.btnSaveNetConfig.disabled = false;
  }
}

async function toggleTunnel() {
  showNetError('');
  const running = app.session?.tunnel?.state === 'running';
  const endpoint = running ? '/api/tunnel/stop' : '/api/tunnel/start';
  els.btnTunnelToggle.disabled = true;
  els.tunnelStatus.textContent = running ? 'Deteniendo túnel…' : 'Iniciando cloudflared…';
  try {
    const res = await fetch(endpoint, { method: 'POST' });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
    app.session = data;
    if (data.publicUrl && !running) {
      app.qrMode = 'remote';
    }
    renderSession(false);
    if (data.tunnel?.error) {
      showNetError(data.tunnel.error);
    } else if (data.tunnel?.state === 'running') {
      addLog(`Túnel activo: ${data.tunnel.url}`, true);
    } else {
      addLog('Túnel detenido');
    }
  } catch (error) {
    showNetError(error.message);
    renderSession(false);
  } finally {
    els.btnTunnelToggle.disabled = false;
  }
}

function setDiagError(text) {
  els.diagError.textContent = text;
  els.diagError.hidden = !text;
}

function formatDiagTime(value) {
  if (!value) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return String(value);
  return date.toLocaleTimeString('es-AR', { hour12: false });
}

function describeDiagClient(info, lastDisconnect) {
  if (info?.connected) {
    const origin = info.forwardedFor || info.remoteAddress || '';
    const parts = ['Conectado'];
    if (origin) parts.push(`desde ${origin}`);
    if (info.viaProxy) parts.push('(vía túnel/proxy)');
    if (info.connectedAt) parts.push(`· ${formatDiagTime(info.connectedAt)}`);
    return parts.join(' ');
  }
  if (lastDisconnect) {
    const when = formatDiagTime(lastDisconnect.at);
    return `Sin conexión · último cierre ${when} (código ${lastDisconnect.code})`;
  }
  return 'Sin conexión';
}

function collectDiagHints(diag) {
  if (!diag) return [];
  const hints = [];
  const publisher = Boolean(diag.clients?.publisher?.connected);
  const viewer = Boolean(diag.clients?.viewer?.connected);
  const events = Array.isArray(diag.events) ? diag.events : [];

  if (publisher && viewer) {
    hints.push(
      'Android y el visor están conectados al servidor de señalización. Si no aparece el video, ejecutá “Probar red” y revisá STUN/TURN (el video va directo por WebRTC, no por este servidor).',
    );
  } else if (publisher && !viewer) {
    hints.push('Android ya llegó al servidor. Abrí esta página en la PC (o el visor del reloj) para iniciar el video.');
  } else if (!publisher && viewer) {
    hints.push(
      'Este visor está conectado, pero Android no llegó al servidor. En CamX revisá IP/URL, puerto y token; permití Node.js en el Firewall de Windows; si no están en la misma red, iniciá el túnel y escaneá el QR remoto.',
    );
  } else {
    hints.push('Ni Android ni el visor están conectados al servidor. Verificá que CamX esté iniciado en el teléfono y que la PC sea alcanzable.');
  }

  if (events.some((event) => /token inválido/i.test(event.message))) {
    hints.push('Hubo intentos rechazados por token inválido: volvé a escanear el QR de la PC o copiá el token actual en CamX.');
  }
  if (events.some((event) => /ruta \S+ incorrecta/i.test(event.message))) {
    hints.push('Llegaron conexiones a una ruta incorrecta (/ws). En CamX usá solo la URL base de la PC, sin /ws ni barras extra.');
  }
  if (events.some((event) => /rol inválido/i.test(event.message))) {
    hints.push('Hubo conexiones con rol inválido: actualizá CamX en el teléfono/reloj a la última versión.');
  }

  const iceServers = Array.isArray(diag.network?.iceServers) ? diag.network.iceServers : [];
  if (iceServers.length === 0) {
    hints.push('No hay STUN/TURN configurados: el video solo funciona en la misma red local sin aislamiento de clientes. En redes de trabajo suele hacer falta TURN o túnel.');
  }
  if (!diag.network?.activePublicUrl) {
    hints.push('No hay URL pública ni túnel activo: el teléfono debe estar en la misma red que la PC (o por VPN).');
  }
  if (!publisher) {
    hints.push('Red de trabajo: el Wi-Fi corporativo suele aislar dispositivos y bloquear UDP. Probá con datos móviles en el teléfono o iniciá el túnel cloudflared + STUN/TURN.');
  }

  const peer = pickPeerDiagForHints();
  if (peer) {
    const failed = peer.connectionState === 'failed' || peer.iceConnectionState === 'failed';
    const checking = peer.connectionState === 'connecting' || peer.iceConnectionState === 'checking';
    if ((peer.iceErrors ?? 0) > 0) {
      hints.push(
        `La PC registró ${peer.iceErrors} error(es) ICE (${peer.lastIceError}). Si apuntan a STUN/TURN, esa URL no responde: revisá Internet, UDP saliente o las credenciales de TURN.`,
      );
    }
    if ((peer.remoteCandidates ?? 0) === 0 && (failed || checking)) {
      hints.push(
        'La PC no recibió candidatos ICE de Android: el teléfono no pudo generarlos o la señalización se cortó. Revisá también “Copiar diagnóstico” en Android.',
      );
    }
    if ((peer.localCandidates ?? 0) === 0 && (failed || checking)) {
      hints.push(
        'El navegador no generó candidatos ICE locales: revisá que WebRTC/UDP no esté bloqueado por el navegador o el antivirus.',
      );
    } else if ((peer.localSrflx ?? 0) === 0 && (peer.localRelay ?? 0) === 0 && (failed || checking)) {
      hints.push(
        'La PC solo obtuvo candidatos locales (host), sin srflx ni relay: no hay STUN/TURN operativo desde el navegador; en redes con NAT o aislamiento no va a conectar.',
      );
    }
    if (failed && (peer.localRelay ?? 0) === 0 && (peer.remoteRelay ?? 0) === 0) {
      hints.push(
        'ICE falló sin candidatos relay. Configurá un TURN (turn:…:3478 o turns:…:443) en la PC y guardá: suele ser necesario en redes del trabajo y con la PC conectada al hotspot del teléfono (Android normalmente no anuncia candidato host en la interfaz del hotspot).',
      );
    }
  }
  return hints;
}

function renderPeerDiagRows(addRow) {
  const current = app.peerDiag;
  const last = app.lastPeerDiag;
  const shown = current ?? last;
  const suffix = current || !last ? '' : ' (última sesión)';

  addRow(`WebRTC (PC)${suffix}`, formatPeerStates(shown));
  addRow(`Candidatos ICE locales (PC)${suffix}`, formatPeerCandidateList(shown, 'local'));
  let remoteText = formatPeerCandidateList(shown, 'remote');
  if (shown) {
    if (shown.pendingRemote > 0) remoteText += ` · ${shown.pendingRemote} pendiente(s) de aplicar`;
    if (shown.rejectedRemote > 0) {
      remoteText += ` · ${shown.rejectedRemote} rechazado(s)${
        shown.lastRejectedError ? `: ${shown.lastRejectedError}` : ''
      }`;
    }
  }
  addRow(`Candidatos ICE remotos (Android)${suffix}`, remoteText);
  addRow(`Par ICE seleccionado${suffix}`, shown?.selectedPair ?? 'ninguno');
  const iceErrorText = shown
    ? shown.iceErrors > 0
      ? `${shown.iceErrors} · último: ${shown.lastIceError ?? '—'}`
      : 'ninguno'
    : 'sin datos';
  addRow(`Errores ICE (PC)${suffix}`, iceErrorText);

  if (current && last) {
    addRow(
      'Sesión WebRTC anterior (PC)',
      `${formatPeerStates(last)} · locales ${formatPeerCandidateCounts(last, 'local')} · remotos ${formatPeerCandidateCounts(
        last,
        'remote',
      )}${last.iceErrors > 0 ? ` · errores ICE ${last.iceErrors}: ${last.lastIceError ?? '—'}` : ''}`,
    );
  }
}

function appendPeerDiagReport(lines, title, diag) {
  lines.push(`${title}:`);
  lines.push(`  Estados: ${formatPeerStates(diag)}`);
  lines.push(`  Candidatos locales (PC): ${formatPeerCandidateList(diag, 'local')}`);
  lines.push(`  Candidatos remotos (Android): ${formatPeerCandidateList(diag, 'remote')}`);
  if ((diag.pendingRemote ?? 0) > 0 || (diag.rejectedRemote ?? 0) > 0) {
    lines.push(
      `  Candidatos remotos pendientes: ${diag.pendingRemote ?? 0} · rechazados: ${diag.rejectedRemote ?? 0}${
        diag.lastRejectedError ? ` (${diag.lastRejectedError})` : ''
      }`,
    );
  }
  lines.push(`  Par ICE seleccionado: ${diag.selectedPair ?? 'ninguno'}`);
  lines.push(
    `  Errores ICE (PC): ${diag.iceErrors ?? 0}${
      diag.lastIceError ? ` · último: ${diag.lastIceError}` : ''
    }`,
  );
}

function renderDiagChecks() {
  const checks = app.diagChecks;
  els.diagChecks.replaceChildren();
  if (!Array.isArray(checks) || checks.length === 0) {
    els.diagChecks.hidden = true;
    return;
  }
  for (const check of checks) {
    const li = document.createElement('li');
    li.className = check.ok ? 'is-ok' : check.skipped ? 'is-skipped' : 'is-fail';
    const marker = document.createElement('span');
    marker.className = 'diag-check-marker';
    marker.textContent = check.ok ? '✓' : check.skipped ? '–' : '✕';
    const body = document.createElement('div');
    const title = document.createElement('strong');
    title.textContent = `${check.label}: `;
    const detail = document.createElement('span');
    detail.textContent = check.detail ?? '';
    if (check.elapsedMs != null) detail.textContent += ` (${check.elapsedMs} ms)`;
    body.append(title, detail);
    if (check.note) {
      const note = document.createElement('div');
      note.className = 'muted small';
      note.textContent = check.note;
      body.append(note);
    }
    li.append(marker, body);
    els.diagChecks.append(li);
  }
  els.diagChecks.hidden = false;
}

function renderDiagnostics() {
  const diag = app.diagnostics;
  if (!diag) return;

  const server = diag.server ?? {};
  const network = diag.network ?? {};
  const clients = diag.clients ?? {};
  const lastDisconnect = diag.lastDisconnect ?? {};
  const publisher = Boolean(clients.publisher?.connected);
  const viewer = Boolean(clients.viewer?.connected);

  els.diagBadge.dataset.state = publisher && viewer ? 'ok' : publisher || viewer ? 'warning' : 'error';
  els.diagBadge.textContent = publisher && viewer ? 'Todo conectado' : publisher || viewer ? 'Conexión parcial' : 'Sin conexión';
  els.diagSummary.textContent = `Servidor escuchando en el puerto ${server.port ?? '—'} · activo ${formatDuration(Number(server.uptimeMs) || 0)} · Node ${server.node ?? '—'} · ${server.platform ?? '—'}`;

  els.diagList.replaceChildren();
  const addRow = (label, value) => {
    const row = document.createElement('div');
    row.className = 'config-row';
    const dt = document.createElement('dt');
    dt.textContent = label;
    const dd = document.createElement('dd');
    dd.textContent = value;
    row.append(dt, dd);
    els.diagList.append(row);
  };

  addRow('Servidor', `${server.host ?? '—'}:${server.port ?? '—'}`);
  const interfaces = Array.isArray(server.interfaces) ? server.interfaces : [];
  addRow(
    'Red local (IP)',
    interfaces.length > 0
      ? interfaces.map((iface) => `${iface.address} (${iface.name})`).join(' · ')
      : 'Sin IPv4 local detectada',
  );
  addRow('Android (teléfono)', describeDiagClient(clients.publisher, lastDisconnect.publisher));
  addRow('Visor (PC / reloj)', describeDiagClient(clients.viewer, lastDisconnect.viewer));
  addRow(
    'Túnel / URL pública',
    network.activePublicUrl
      ? network.activePublicUrl
      : network.tunnel?.error
        ? `Sin URL · error: ${network.tunnel.error}`
        : 'Sin URL pública (solo red local)',
  );
  const iceServers = Array.isArray(network.iceServers) ? network.iceServers : [];
  const iceUrls = iceServers.flatMap((entry) => (Array.isArray(entry.urls) ? entry.urls : [entry.urls])).filter(Boolean);
  addRow(
    'STUN / TURN',
    iceUrls.length > 0
      ? `${iceUrls.join(', ')}${network.hasTurnUrl ? (network.hasTurnCredential ? ' (TURN con credenciales)' : ' (TURN sin credenciales)') : ''}`
      : 'Sin STUN/TURN (solo red local)',
  );
  renderPeerDiagRows(addRow);

  els.diagHints.replaceChildren();
  for (const hint of collectDiagHints(diag)) {
    const li = document.createElement('li');
    li.textContent = hint;
    els.diagHints.append(li);
  }

  els.diagEvents.replaceChildren();
  const events = Array.isArray(diag.events) ? diag.events : [];
  for (const event of events.slice(0, 16)) {
    const li = document.createElement('li');
    if (event.level === 'error') li.className = 'is-error';
    else if (event.level === 'warn') li.className = 'is-warning';
    const time = document.createElement('time');
    time.textContent = formatDiagTime(event.at);
    const span = document.createElement('span');
    span.textContent = event.message;
    li.append(time, span);
    els.diagEvents.append(li);
  }

  renderDiagChecks();
}

function buildDiagReport() {
  const diag = app.diagnostics;
  if (!diag) {
    return 'CamX · Diagnóstico de conexión\nSin datos del servidor. Abrí esta página desde localhost o agregá ?token=... a la URL.';
  }
  const server = diag.server ?? {};
  const network = diag.network ?? {};
  const clients = diag.clients ?? {};
  const lastDisconnect = diag.lastDisconnect ?? {};
  const iceServers = Array.isArray(network.iceServers) ? network.iceServers : [];
  const iceUrls = iceServers.flatMap((entry) => (Array.isArray(entry.urls) ? entry.urls : [entry.urls])).filter(Boolean);
  const interfaces = Array.isArray(server.interfaces) ? server.interfaces : [];

  const lines = [];
  lines.push('CamX · Diagnóstico de conexión (PC)');
  lines.push(`Generado: ${new Date().toLocaleString('es-AR')}`);
  lines.push(
    `Servidor: ${server.host ?? '—'}:${server.port ?? '—'} · activo ${formatDuration(Number(server.uptimeMs) || 0)} · Node ${server.node ?? '—'} · ${server.platform ?? '—'}`,
  );
  lines.push(`IPs locales: ${(server.addresses ?? []).join(', ') || 'ninguna'}`);
  lines.push(
    `Interfaces: ${
      interfaces.length > 0
        ? interfaces.map((iface) => `${iface.name}=${iface.address}/${iface.netmask ?? '?'}`).join(', ')
        : 'ninguna'
    }`,
  );
  lines.push(`URL pública activa: ${network.activePublicUrl || 'ninguna'}`);
  lines.push(`URL pública manual: ${network.manualPublicUrl || 'ninguna'}`);
  lines.push(
    `Túnel: ${network.tunnel?.state ?? 'desconocido'}${network.tunnel?.url ? ` ${network.tunnel.url}` : ''}${
      network.tunnel?.error ? ` · ${network.tunnel.error}` : ''
    }`,
  );
  lines.push(
    `ICE: ${iceUrls.join(', ') || 'sin STUN/TURN'} · useStun=${Boolean(network.useStun)} · TURN=${Boolean(network.hasTurnUrl)}`,
  );
  if (app.peerDiag) {
    appendPeerDiagReport(lines, 'WebRTC (cliente PC, sesión actual)', app.peerDiag);
  }
  if (app.lastPeerDiag) {
    appendPeerDiagReport(lines, 'WebRTC (cliente PC, sesión anterior)', app.lastPeerDiag);
  }
  if (!app.peerDiag && !app.lastPeerDiag) {
    lines.push('WebRTC (cliente PC): sin sesión iniciada');
  }
  lines.push(`Android (teléfono): ${describeDiagClient(clients.publisher, lastDisconnect.publisher)}`);
  lines.push(`Visor (PC/reloj): ${describeDiagClient(clients.viewer, lastDisconnect.viewer)}`);

  if (Array.isArray(app.diagChecks) && app.diagChecks.length > 0) {
    lines.push('Pruebas de red:');
    for (const check of app.diagChecks) {
      const state = check.ok ? 'OK' : check.skipped ? 'OMITIDO' : 'FALLO';
      lines.push(
        `  [${state}] ${check.label}: ${check.detail ?? ''}${check.elapsedMs != null ? ` (${check.elapsedMs} ms)` : ''}`,
      );
    }
  }

  const hints = collectDiagHints(diag);
  if (hints.length > 0) {
    lines.push('Sugerencias:');
    for (const hint of hints) lines.push(`  - ${hint}`);
  }

  const events = Array.isArray(diag.events) ? diag.events : [];
  if (events.length > 0) {
    lines.push('Eventos recientes:');
    for (const event of events.slice(0, 20)) {
      lines.push(`  ${formatDiagTime(event.at)} [${event.level}] ${event.message}`);
    }
  }
  return lines.join('\n');
}

async function loadDiagnostics({ quiet = false } = {}) {
  const tokenParam = getUrlTokenParam();
  const suffix = tokenParam ? `?token=${encodeURIComponent(tokenParam)}` : '';
  try {
    const res = await fetch(`/api/diagnostics${suffix}`, { cache: 'no-store' });
    let data = null;
    try {
      data = await res.json();
    } catch {
      data = null;
    }
    if (!res.ok) {
      const reason =
        res.status === 401
          ? 'La página está abierta desde el túnel y sin token: agregá ?token=... a la URL o abrila desde localhost.'
          : data?.error || `HTTP ${res.status}`;
      throw new Error(reason);
    }
    if (!data || !data.server) throw new Error('Respuesta de diagnóstico inválida');
    app.diagnostics = data;
    if (app.pc) await refreshPeerStats(app.pc);
    setDiagError('');
    renderDiagnostics();
  } catch (error) {
    if (!quiet) {
      setDiagError(`No se pudo obtener el diagnóstico: ${error.message}`);
    }
    if (!app.diagnostics) {
      els.diagBadge.dataset.state = 'error';
      els.diagBadge.textContent = 'Sin datos';
      els.diagSummary.textContent = 'No se pudo consultar el diagnóstico del servidor.';
    }
  }
}

async function probeBrowserIce(timeoutMs = 4500) {
  const label = 'ICE del navegador (STUN/TURN)';
  if (typeof RTCPeerConnection !== 'function') {
    return { id: 'browser-ice', label, ok: false, detail: 'RTCPeerConnection no está disponible en este navegador' };
  }
  const iceServers = Array.isArray(app.iceServers) ? app.iceServers : [];
  const hasTurn = iceServers.some((server) =>
    (Array.isArray(server.urls) ? server.urls : [server.urls]).some((url) => /^turns?:/i.test(String(url))),
  );
  const started = performance.now();
  const counts = { host: 0, srflx: 0, prflx: 0, relay: 0, other: 0 };
  const errors = [];
  let candidateErrorCount = 0;
  const pc = new RTCPeerConnection({ iceServers, bundlePolicy: 'max-bundle' });
  try {
    pc.createDataChannel('camx-ice-probe');
    pc.onicecandidate = (event) => {
      if (!event.candidate) return;
      const parsed = parseIceCandidate(event.candidate.candidate);
      const key = Object.prototype.hasOwnProperty.call(CANDIDATE_TYPE_KEYS, parsed.type) ? parsed.type : 'other';
      counts[key] += 1;
    };
    pc.onicecandidateerror = (event) => {
      candidateErrorCount += 1;
      if (errors.length < 4) errors.push(describeIceCandidateError(event));
    };
    const offer = await pc.createOffer();
    await pc.setLocalDescription(offer);

    await new Promise((resolve) => {
      if (pc.iceGatheringState === 'complete') {
        resolve();
        return;
      }
      let done = false;
      let timer = null;
      const finish = () => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        pc.removeEventListener('icegatheringstatechange', onState);
        pc.removeEventListener('icecandidate', onCandidate);
        resolve();
      };
      const onState = () => {
        if (pc.iceGatheringState === 'complete') finish();
      };
      const onCandidate = (event) => {
        if (!event.candidate) finish();
      };
      timer = setTimeout(finish, timeoutMs);
      pc.addEventListener('icegatheringstatechange', onState);
      pc.addEventListener('icecandidate', onCandidate);
    });

    const elapsedMs = Math.round(performance.now() - started);
    const total = counts.host + counts.srflx + counts.prflx + counts.relay + counts.other;
    const summary = `host ${counts.host}, srflx ${counts.srflx}, relay ${counts.relay}`;
    const notes = [];
    let ok = total > 0;
    if (!hasTurn && counts.relay === 0 && counts.srflx === 0) {
      if (iceServers.length === 0) {
        notes.push(
          'Sin STUN/TURN configurado: solo hay candidatos locales y no sirve entre redes distintas ni con aislamiento de clientes.',
        );
        ok = counts.host > 0;
      } else {
        notes.push('STUN no respondió (UDP bloqueado, sin Internet o URL de STUN inalcanzable).');
        ok = false;
      }
    }
    if (hasTurn && counts.relay === 0) {
      ok = false;
      notes.push(
        'TURN configurado pero no entregó candidatos relay: revisá URL, usuario, credencial y que permita UDP/TCP 3478 o TLS 443.',
      );
    } else if (counts.relay > 0) {
      notes.push('TURN entregó candidato relay: el video puede pasar por TURN aunque el P2P esté bloqueado.');
    }
    if (candidateErrorCount > 0) {
      notes.push(`${candidateErrorCount} error(es) ICE: ${errors.join(' | ')}`);
    }
    return {
      id: 'browser-ice',
      label,
      ok,
      detail: total > 0 ? `Candidatos: ${summary}` : 'No se generó ningún candidato ICE',
      elapsedMs,
      ...(notes.length > 0 ? { note: notes.join(' ') } : {}),
    };
  } catch (error) {
    return { id: 'browser-ice', label, ok: false, detail: `No se pudo probar ICE: ${error.message}` };
  } finally {
    try {
      pc.close();
    } catch {
      // Ya estaba cerrada.
    }
  }
}

async function runDiagCheck() {
  setDiagError('');
  const previousLabel = els.btnDiagCheck.textContent;
  els.btnDiagCheck.disabled = true;
  els.btnDiagCheck.textContent = 'Probando…';
  try {
    const res = await fetch('/api/diagnostics/check', { method: 'POST' });
    let data = null;
    try {
      data = await res.json();
    } catch {
      data = null;
    }
    if (!res.ok) throw new Error(data?.error || `HTTP ${res.status}`);
    app.diagChecks = Array.isArray(data?.checks) ? [...data.checks] : [];
    app.diagChecks.push(await probeBrowserIce());
    renderDiagChecks();
    const okCount = app.diagChecks.filter((check) => check.ok).length;
    addLog(`Prueba de red: ${okCount}/${app.diagChecks.length} controles OK`, true);
    void loadDiagnostics({ quiet: true });
  } catch (error) {
    setDiagError(`No se pudo ejecutar la prueba de red: ${error.message}`);
  } finally {
    els.btnDiagCheck.disabled = false;
    els.btnDiagCheck.textContent = previousLabel;
  }
}

// ---------------------------------------------------------------------------
// UI e inicialización
// ---------------------------------------------------------------------------

function flashButtonLabel(button, tempText, originalText = 'Copiar') {
  button.textContent = tempText;
  clearTimeout(app.copyTimers.get(button));
  app.copyTimers.set(
    button,
    setTimeout(() => {
      button.textContent = originalText;
    }, 1500),
  );
}

async function copyText(text, button, labelName) {
  if (!text) return;
  const originalLabel = button.textContent;
  try {
    await navigator.clipboard.writeText(text);
    flashButtonLabel(button, 'Copiado', originalLabel);
  } catch {
    try {
      const area = document.createElement('textarea');
      area.value = text;
      area.setAttribute('readonly', '');
      area.style.position = 'fixed';
      area.style.opacity = '0';
      document.body.append(area);
      area.select();
      const ok = document.execCommand('copy');
      area.remove();
      if (ok) flashButtonLabel(button, 'Copiado', originalLabel);
      else addLog(`No se pudo copiar ${labelName}; seleccionalo manualmente.`, true);
    } catch {
      addLog(`No se pudo copiar ${labelName}; seleccionalo manualmente.`, true);
    }
  }
}

function wireUi() {
  const revealVideo = () => {
    if (!els.video.srcObject || els.video.videoWidth === 0) return;
    if (!els.videoStage.classList.contains('is-live')) {
      setVideoLive(true);
      addLog('Video en directo recibido de Android', true);
    }
  };
  els.video.addEventListener('loadeddata', revealVideo);
  els.video.addEventListener('playing', revealVideo);
  els.video.addEventListener('resize', revealVideo);

  els.btnStart.addEventListener('click', () => sendCommand('record.start'));
  els.btnPause.addEventListener('click', () => sendCommand('record.pause'));
  els.btnResume.addEventListener('click', () => sendCommand('record.resume'));
  els.btnStop.addEventListener('click', () => sendCommand('record.stop'));
  els.btnPhoto.addEventListener('click', () => sendCommand('camera.photo'));

  els.zoomSlider.addEventListener('pointerdown', () => {
    app.zoomDragging = true;
  });
  const endDrag = () => {
    if (!app.zoomDragging) return;
    app.zoomDragging = false;
    setRemoteZoom(Number(els.zoomSlider.value), true);
  };
  els.zoomSlider.addEventListener('pointerup', endDrag);
  els.zoomSlider.addEventListener('change', () => {
    app.zoomDragging = false;
    setRemoteZoom(Number(els.zoomSlider.value), true);
  });
  els.zoomSlider.addEventListener('input', () => {
    setRemoteZoom(Number(els.zoomSlider.value), false);
  });
  els.btnZoomOut.addEventListener('click', () => {
    const step = app.zoom.ratio <= 2 ? 0.25 : 0.5;
    setRemoteZoom(app.zoom.ratio - step, true);
  });
  els.btnZoomIn.addEventListener('click', () => {
    const step = app.zoom.ratio < 2 ? 0.25 : 0.5;
    setRemoteZoom(app.zoom.ratio + step, true);
  });

  els.btnQrLocal.addEventListener('click', () => {
    app.qrMode = 'local';
    renderQr();
  });
  els.btnQrRemote.addEventListener('click', () => {
    app.qrMode = 'remote';
    renderQr();
  });

  els.btnSaveNetConfig.addEventListener('click', () => void saveNetworkConfig());
  els.btnTunnelToggle.addEventListener('click', () => void toggleTunnel());

  els.btnDiagRefresh.addEventListener('click', () => void loadDiagnostics());
  els.btnDiagCheck.addEventListener('click', () => void runDiagCheck());
  els.btnDiagCopy.addEventListener('click', () => {
    void copyText(buildDiagReport(), els.btnDiagCopy, 'el diagnóstico');
  });

  els.btnReconnect.addEventListener('click', async () => {
    app.reconnect = true;
    app.wsAttempt = 0;
    clearTimeout(app.wsTimer);
    app.wsTimer = null;
    try {
      app.session = await loadSession();
      renderSession(true);
    } catch (error) {
      app.session = null;
      addLog(`No se pudo consultar /api/session: ${error.message}`, true);
    }
    connectSignaling();
  });

  els.btnCopyToken.addEventListener('click', () => {
    void copyText(app.session?.token, els.btnCopyToken, 'el token');
  });
  els.btnCopyUrl.addEventListener('click', () => {
    void copyText(app.session?.publicUrl, els.btnCopyUrl, 'la URL remota');
  });

  window.addEventListener('beforeunload', () => {
    app.reconnect = false;
    clearTimeout(app.wsTimer);
    const ws = app.ws;
    app.ws = null;
    if (ws) {
      ws.onclose = null;
      ws.onmessage = null;
      try {
        ws.close();
      } catch {
        // Sin problema.
      }
    }
    teardownPeer(null);
  });
}

async function init() {
  wireUi();
  renderRecording();
  renderZoom();
  renderPhoto();

  if (location.protocol !== 'http:' && location.protocol !== 'https:') {
    setStatus(
      'error',
      'Abrí esta página desde el servidor de CamX',
      'Ejecutá npm start dentro de pc/ y entrá a http://localhost:8080',
    );
    return;
  }

  try {
    app.session = await loadSession();
    renderSession(true);
  } catch (error) {
    app.session = null;
    setStatus('error', 'No se pudo consultar /api/session', 'Reintentando…');
    addLog(`Error consultando la sesión: ${error.message}`, true);
  }

  connectSignaling();
  void loadDiagnostics({ quiet: true });
  setInterval(() => {
    if (!document.hidden) void loadDiagnostics({ quiet: true });
  }, 5000);
  setInterval(() => updateTimer(), 100);
}

void init();
