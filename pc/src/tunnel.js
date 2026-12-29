import { spawn } from 'node:child_process';
import fs from 'node:fs';

const TRYCLOUDFLARE_RE = /https:\/\/[a-z0-9-]+\.trycloudflare\.com/i;
const ANSI_RE = /\u001b\[[0-9;]*m/g;

export function resolveCloudflaredBinary() {
  if (process.env.CAMX_CLOUDFLARED_PATH && fs.existsSync(process.env.CAMX_CLOUDFLARED_PATH)) {
    return process.env.CAMX_CLOUDFLARED_PATH;
  }
  const candidates = [
    'C:\\Program Files (x86)\\cloudflared\\cloudflared.exe',
    'C:\\Program Files\\cloudflared\\cloudflared.exe',
  ];
  const localAppData = process.env.LOCALAPPDATA;
  if (localAppData) {
    candidates.push(`${localAppData}\\Microsoft\\WinGet\\Links\\cloudflared.exe`);
  }
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) return candidate;
  }
  return 'cloudflared';
}

function cleanOutput(text) {
  return String(text ?? '').replace(ANSI_RE, '').replace(/\r/g, '');
}

function summarizeOutput(recentOutput) {
  const lines = cleanOutput(recentOutput)
    .split('\n')
    .map((line) => line.trim())
    .filter((line) => line && !TRYCLOUDFLARE_RE.test(line));
  const tail = lines.slice(-3).join(' | ');
  return tail.length > 320 ? `…${tail.slice(-320)}` : tail;
}

/**
 * Controla un tunel rapido opcional de Cloudflare (cloudflared) apuntando al
 * servidor local de CamX. Permite conectar Android y Windows cuando estan en
 * redes distintas sin abrir puertos ni requerir permisos de administrador.
 */
export function createTunnelController({
  getPort,
  onChange,
  log = () => {},
  spawnImpl = spawn,
  timeoutMs = 20_000,
  protocol = process.env.CAMX_CLOUDFLARED_PROTOCOL || 'http2',
}) {
  let child = null;
  let state = 'stopped'; // 'stopped' | 'starting' | 'running' | 'error'
  let url = '';
  let error = '';
  let abortActive = null;

  function notify() {
    onChange?.(getStatus());
  }

  function getStatus() {
    return { state, url, error };
  }

  function start() {
    if (child) {
      return Promise.resolve(getStatus());
    }
    const port = getPort();
    const binary = resolveCloudflaredBinary();
    state = 'starting';
    url = '';
    error = '';
    notify();

    return new Promise((resolve) => {
      let settled = false;
      let ended = false;
      let outputBuffer = '';
      let recentOutput = '';
      let timeout = null;

      const finish = () => {
        if (settled) return;
        settled = true;
        if (timeout) {
          clearTimeout(timeout);
          timeout = null;
        }
        if (abortActive === abort) abortActive = null;
        resolve(getStatus());
      };

      const abort = () => {
        ended = true;
        if (timeout) {
          clearTimeout(timeout);
          timeout = null;
        }
        finish();
      };
      abortActive = abort;

      const fail = (message) => {
        if (ended) return;
        ended = true;
        state = 'error';
        url = '';
        error = message;
        const proc = child;
        child = null;
        if (proc) {
          try {
            proc.kill();
          } catch {
            // El proceso ya pudo haber terminado.
          }
        }
        notify();
        finish();
      };

      let proc;
      try {
        proc = spawnImpl(
          binary,
          ['tunnel', '--no-autoupdate', '--protocol', protocol, '--url', `http://127.0.0.1:${port}`],
          {
            stdio: ['ignore', 'pipe', 'pipe'],
            windowsHide: true,
          },
        );
      } catch (err) {
        ended = true;
        state = 'error';
        error =
          err?.code === 'ENOENT'
            ? 'No se encontro cloudflared. Instalalo con: winget install Cloudflare.cloudflared'
            : `No se pudo iniciar cloudflared: ${err?.message ?? err}`;
        notify();
        finish();
        return;
      }

      child = proc;

      const handleChunk = (chunk) => {
        if (child !== proc) return;
        const text = cleanOutput(chunk.toString('utf8'));
        recentOutput = (recentOutput + text).slice(-4000);
        // cloudflared puede partir la URL en varios chunks: se busca sobre el acumulado.
        outputBuffer = (outputBuffer + text).slice(-8000);
        const match = outputBuffer.match(TRYCLOUDFLARE_RE);
        if (match && !url) {
          url = match[0];
          state = 'running';
          error = '';
          log(`Tunel publico activo: ${url}`);
          notify();
          finish();
        }
      };

      proc.stdout?.on('data', handleChunk);
      proc.stderr?.on('data', handleChunk);

      proc.on('error', (err) => {
        if (child !== proc) return;
        child = null;
        const message =
          err?.code === 'ENOENT'
            ? 'No se encontro cloudflared. Instalalo con: winget install Cloudflare.cloudflared'
            : `Error en cloudflared: ${err?.message ?? err}`;
        fail(message);
      });

      proc.on('exit', (code) => {
        if (child !== proc) return;
        child = null;
        if (ended) return;
        if (state === 'running') {
          ended = true;
          state = code === 0 ? 'stopped' : 'error';
          error = code === 0 ? '' : `cloudflared finalizo (codigo ${code ?? 'desconocido'}).`;
          url = '';
          log('Tunel publico detenido');
          notify();
          finish();
          return;
        }
        const detail = summarizeOutput(recentOutput);
        const base = `cloudflared finalizo (codigo ${code ?? 'desconocido'})`;
        fail(detail ? `${base}: ${detail}` : `${base}.`);
      });

      timeout = setTimeout(() => {
        if (ended || state !== 'starting') return;
        const detail = summarizeOutput(recentOutput);
        log(`cloudflared no entrego URL en ${Math.round(timeoutMs / 1000)} s${detail ? `: ${detail}` : ''}`);
        fail(
          `cloudflared no entrego una URL en ${Math.round(timeoutMs / 1000)} s` +
            (detail
              ? ` (${detail}). Revisa la salida a Internet/VPN de la PC.`
              : '. Revisa que cloudflared tenga salida a Internet (la VPN podria estar bloqueandolo).'),
        );
      }, timeoutMs);
    });
  }

  function stop() {
    const proc = child;
    child = null;
    url = '';
    error = '';
    state = 'stopped';
    abortActive?.();
    if (proc) {
      try {
        proc.kill('SIGTERM');
      } catch {
        // Ya finalizado.
      }
    }
    notify();
    return getStatus();
  }

  return { start, stop, getStatus };
}
