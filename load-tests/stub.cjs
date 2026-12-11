const http = require('node:http');
const { performance } = require('node:perf_hooks');

const delay = Number(process.env.PROBE_DELAY_MS ?? 20);
const status = Number(process.env.PROBE_STATUS ?? 200);

if (!Number.isInteger(delay) || delay < 0 || !Number.isInteger(status) || status < 200 || status > 599) {
  throw new Error('Invalid PROBE_DELAY_MS or PROBE_STATUS');
}

let stats = new Map();
const active = new Map();

async function control(request, response) {
  let message;
  try {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    message = JSON.parse(Buffer.concat(chunks).toString());
  } catch {
    response.writeHead(400).end();
    return;
  }
  const { activationId, callId, pluginId, activationSecret, operation } = message ?? {};
  if (!activationId || !callId || !activationSecret || pluginId !== 'lifecycle-plugin') {
    response.writeHead(400).end();
    return;
  }
  if (operation === 'deactivate') {
    const activation = active.get(activationId);
    if (!activation || activation.callId !== callId || activation.secret !== activationSecret) {
      response.writeHead(409).end();
      return;
    }
    active.delete(activationId);
  } else {
    active.set(activationId, { callId, secret: activationSecret });
  }
  response.writeHead(204).end();
}

http.createServer((request, response) => {
  if (request.method === 'POST' && request.url === '/control') {
    void control(request, response);
    return;
  }
  if (request.method === 'GET' && request.url === '/lifecycle-health') {
    setTimeout(() => response.writeHead(200).end(), delay);
    return;
  }
  if (request.method === 'POST' && request.url === '/reset') {
    stats = new Map();
    response.writeHead(204).end();
    return;
  }
  if (request.method === 'GET' && request.url === '/stats') {
    response.writeHead(200, { 'Content-Type': 'application/json' });
    response.end(JSON.stringify([...stats.values()]));
    return;
  }

  const match = /^\/health\/(\d+)$/.exec(request.url);
  if (request.method !== 'GET' || !match) {
    response.writeHead(404).end();
    return;
  }

  const started = performance.now();
  const id = Number(match[1]);
  const probe = stats.get(id) ?? { id, started: 0, finished: 0, non200: 0, aborted: 0, maxGapMs: 0 };
  if (probe.started > 0) {
    probe.maxGapMs = Math.max(probe.maxGapMs, started - probe.lastStart);
  }
  probe.started++;
  probe.lastStart = started;
  stats.set(id, probe);

  const timer = setTimeout(() => response.writeHead(status).end(), delay);
  response.once('finish', () => {
    probe.finished++;
    if (status !== 200) probe.non200++;
  });
  response.once('close', () => {
    clearTimeout(timer);
    if (!response.writableFinished) probe.aborted++;
  });
}).listen(8080, '0.0.0.0');
