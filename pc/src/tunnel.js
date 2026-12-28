import { spawn } from 'node:child_process';
import fs from 'node:fs';

const TRYCLOUDFLARE_RE = /https:\/\/[a-z0-9-]+\.trycloudflare\.com/i;

function resolveCloudflaredBinary() {
  if (process.env.CAMX_CLOUDFLARED_PATH && fs.existsSync(process.env.CAMX_CLOUDFLARED_PATH)) {
    return process.env.CAMX_CLOUDFLARED_PATH;
  }
  const candidates = [
    'C:\\Program Files (x86)\\cloudflared\\cloudflared.exe',
    'C:\\Program Files\\cloudflared\\cloudflared.exe',
  ];
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) return candidate;
  }
  return 'cloudflared';
}

/**
 * Controla un tunel rapido opcional de Cloudflare (cloudflared) apuntando al
 * servidor local de CamX. Permite conectar Android y Windows cuando estan en
 * redes distintas sin abrir puertos ni requerir permisos de administrador.
 */
export function createTunnelController({ getPort, onChange, log = () => {} }) {
  let child = null;
  let state = 'stopped'; // 'stopped' | 'starting' | 'running' | 'error'
  let url = '';
  let error = '';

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
      const finish = () => {
        if (!settled) {
          settled = true;
          clearTimeout(timeout);
          resolve(getStatus());
        }
      };

      let proc;
      try {
        proc = spawn(binary, ['tunnel', '--no-autoupdate', '--url', `http://127.0.0.1:${port}`], {
          stdio: ['ignore', 'pipe', 'pipe'],
          windowsHide: true,
        });
      } catch (err) {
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
        const text = chunk.toString('utf8');
        const match = text.match(TRYCLOUDFLARE_RE);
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
        if (child === proc) child = null;
        state = 'error';
        error =
          err?.code === 'ENOENT'
            ? 'No se encontro cloudflared. Instalalo con: winget install Cloudflare.cloudflared'
            : `Error en cloudflared: ${err?.message ?? err}`;
        url = '';
        notify();
        finish();
      });

      proc.on('exit', (code) => {
        if (child === proc) child = null;
        const wasRunning = state === 'running' || state === 'starting';
        if (wasRunning) {
          state = code === 0 ? 'stopped' : 'error';
          if (code !== 0 && !error) {
            error = `cloudflared finalizo (codigo ${code ?? 'desconocido'}).`;
          }
          url = '';
          log('Tunel publico detenido');
          notify();
        }
        finish();
      });

      const timeout = setTimeout(() => {
        if (!settled && state === 'starting') {
          finish();
        }
      }, 15_000);
      timeout.unref?.();
    });
  }

  function stop() {
    const proc = child;
    child = null;
    url = '';
    error = '';
    state = 'stopped';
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
