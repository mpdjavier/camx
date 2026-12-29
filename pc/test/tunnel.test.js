import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { createTunnelController } from '../src/tunnel.js';

class FakeProc extends EventEmitter {
  constructor() {
    super();
    this.stdout = new EventEmitter();
    this.stderr = new EventEmitter();
    this.killed = false;
  }

  kill() {
    this.killed = true;
  }
}

test('detecta la URL de cloudflared aunque llegue partida en varios chunks', async () => {
  const proc = new FakeProc();
  const calls = [];
  const controller = createTunnelController({
    getPort: () => 8080,
    spawnImpl: (bin, args, options) => {
      calls.push({ bin, args, options });
      return proc;
    },
    timeoutMs: 1000,
  });

  const pending = controller.start();
  assert.equal(controller.getStatus().state, 'starting');

  proc.stderr.emit('data', Buffer.from('INF +----------------+\nINF | https://split-'));
  proc.stderr.emit('data', Buffer.from('tunnel-name.trycloudflare.com |\n'));

  const status = await pending;
  assert.equal(status.state, 'running');
  assert.equal(status.url, 'https://split-tunnel-name.trycloudflare.com');
  assert.equal(status.error, '');
  assert.equal(calls.length, 1);
  const { args } = calls[0];
  assert.equal(args[args.indexOf('--url') + 1], 'http://127.0.0.1:8080');
  assert.equal(args[args.indexOf('--protocol') + 1], 'http2');
  assert.equal(controller.getStatus().state, 'running');
});

test('si cloudflared no entrega URL a tiempo queda en error con el detalle y lo mata', async () => {
  const proc = new FakeProc();
  const controller = createTunnelController({
    getPort: () => 8080,
    spawnImpl: () => proc,
    timeoutMs: 25,
  });

  const pending = controller.start();
  proc.stderr.emit('data', Buffer.from('ERR failed to request quick Tunnel\n'));

  const status = await pending;
  assert.equal(status.state, 'error');
  assert.match(status.error, /no entrego una URL/);
  assert.match(status.error, /failed to request quick Tunnel/);
  assert.equal(proc.killed, true);
  assert.equal(controller.getStatus().state, 'error');
});

test('si cloudflared termina con error antes de la URL informa codigo y salida', async () => {
  const proc = new FakeProc();
  const controller = createTunnelController({
    getPort: () => 8080,
    spawnImpl: () => proc,
    timeoutMs: 1000,
  });

  const pending = controller.start();
  proc.stderr.emit('data', Buffer.from('ERR proxy error 502\n'));
  proc.emit('exit', 1);

  const status = await pending;
  assert.equal(status.state, 'error');
  assert.match(status.error, /codigo 1/);
  assert.match(status.error, /proxy error 502/);
  assert.equal(controller.getStatus().state, 'error');
});

test('si el tunel cae despues de estar activo pasa a error y limpia la URL', async () => {
  const proc = new FakeProc();
  const controller = createTunnelController({
    getPort: () => 8080,
    spawnImpl: () => proc,
    timeoutMs: 1000,
  });

  const pending = controller.start();
  proc.stderr.emit('data', Buffer.from('https://active-tunnel.trycloudflare.com\n'));
  await pending;
  assert.equal(controller.getStatus().state, 'running');

  proc.emit('exit', 1);
  const status = controller.getStatus();
  assert.equal(status.state, 'error');
  assert.equal(status.url, '');
  assert.match(status.error, /codigo 1/);
});

test('error ENOENT de spawn muestra indicacion de instalacion', async () => {
  const proc = new FakeProc();
  const controller = createTunnelController({
    getPort: () => 8080,
    spawnImpl: () => proc,
    timeoutMs: 1000,
  });

  const pending = controller.start();
  const error = new Error('spawn cloudflared ENOENT');
  error.code = 'ENOENT';
  proc.emit('error', error);

  const status = await pending;
  assert.equal(status.state, 'error');
  assert.match(status.error, /No se encontro cloudflared/);
});

test('detener mientras inicia resuelve la espera y mata el proceso', async () => {
  const proc = new FakeProc();
  const controller = createTunnelController({
    getPort: () => 8080,
    spawnImpl: () => proc,
    timeoutMs: 5000,
  });

  const pending = controller.start();
  const stopped = controller.stop();
  const status = await pending;

  assert.equal(stopped.state, 'stopped');
  assert.equal(status.state, 'stopped');
  assert.equal(proc.killed, true);
  assert.equal(controller.getStatus().state, 'stopped');
});
