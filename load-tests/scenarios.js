import { check, sleep } from 'k6';
import crypto from 'k6/crypto';
import exec from 'k6/execution';
import grpc from 'k6/net/grpc';
import http from 'k6/http';
import { Counter, Gauge, Rate, Trend } from 'k6/metrics';
export { lifecycle } from './lifecycle.js';

const mode = __ENV.MODE;
const healthEnabled = mode !== 'grpc';
const grpcEnabled = mode !== 'health';
const activations = Number(__ENV.ACTIVATIONS);
const perCall = Number(__ENV.PER_CALL);
const duration = Number(__ENV.DURATION_SECONDS);
const lifecycleRate = Number(__ENV.LIFECYCLE_RATE || 0);
const methodNames = ['CheckEventPermission', 'CheckMediaPermission', 'CheckActionPermission'];
const requestedMethod = __ENV.RPC || 'all';
const methods = requestedMethod === 'all' ? methodNames : [requestedMethod];
const stub = 'http://plugin-stub:8080';
const secretKey = 'local-load-testing-key-do-not-use-outside-this-stack';

const client = new grpc.Client();
if (grpcEnabled) client.load(['../proto'], 'routes/v1/routes.proto');
let connected = false;

const requestCount = new Counter('permission_requests');
const correct = new Rate('permission_correct');
const probeStarts = new Counter('probe_starts');
const probeFinished = new Counter('probe_finished');
const probeNon200 = new Counter('probe_non_200');
const probeAborted = new Counter('probe_aborted');
const coverage = new Gauge('probe_repeat_coverage');
const maxGap = new Trend('probe_max_gap_ms', true);
const observerOk = new Rate('probe_observer_ok');

const scenarios = {};
const thresholds = {};
if (grpcEnabled) {
  scenarios.permissions = {
    executor: 'constant-arrival-rate',
    rate: Number(__ENV.RPS),
    timeUnit: '1s',
    duration: duration + 's',
    preAllocatedVUs: Number(__ENV.VUS),
    exec: 'permissions',
  };
  const droppedMetric = lifecycleRate > 0 ? 'dropped_iterations{scenario:permissions}' : 'dropped_iterations';
  thresholds[droppedMetric] = ['count==0'];
  for (const method of methods) {
    thresholds[`permission_requests{rpc:${method}}`] = ['count>0'];
    thresholds[`permission_correct{rpc:${method}}`] = ['rate==1'];
    thresholds[`grpc_req_duration{rpc:${method}}`] = [`p(99)<${__ENV.GRPC_P99_MS}`];
  }
}

if (healthEnabled) {
  scenarios.health_observer = {
    executor: 'constant-vus',
    vus: 1,
    duration: duration + 's',
    exec: 'observeHealth',
  };
  thresholds.probe_observer_ok = ['rate==1'];
  thresholds.probe_repeat_coverage = ['value==1'];
  thresholds.probe_max_gap_ms = [`max<${__ENV.PROBE_MAX_GAP_MS}`];
  thresholds.probe_non_200 = ['count==0'];
  thresholds.probe_aborted = ['count==0'];
}

if (lifecycleRate > 0) {
  scenarios.plugin_lifecycle = {
    executor: 'constant-arrival-rate',
    rate: lifecycleRate,
    timeUnit: '1s',
    duration: duration + 's',
    preAllocatedVUs: Number(__ENV.LIFECYCLE_VUS),
    gracefulStop: '50s',
    exec: 'lifecycle',
  };
  thresholds['dropped_iterations{scenario:plugin_lifecycle}'] = ['count==0'];
  thresholds.lifecycle_completed = ['count>0'];
  thresholds.lifecycle_success = ['rate==1'];
  thresholds['lifecycle_transition_ms{transition:activate}'] = ['max<20000'];
  thresholds['lifecycle_transition_ms{transition:deactivate}'] = ['max<20000'];
}

export const options = { scenarios, thresholds, summaryTrendStats: ['avg', 'min', 'p(50)', 'p(95)', 'p(99)', 'max'] };

export function setup() {
  if (!healthEnabled) return;
  const response = http.post(stub + '/reset', null, { timeout: '5s' });
  if (response.status !== 204) throw new Error('Cannot reset healthcheck counters: ' + response.status);
}

export function permissions() {
  if (!connected) {
    client.connect('manager:9000', { plaintext: true });
    connected = true;
  }
  const iteration = exec.scenario.iterationInTest;
  const method = methods[iteration % methods.length];
  const sample = Math.floor(iteration / methods.length);
  const number = 1 + (sample % activations);
  const group = Math.floor((number - 1) / perCall);
  const callId = 'load-call-' + group;
  const allowed = sample % 10 !== 9;
  const request = { callId };
  if (method === 'CheckActionPermission') {
    const hash = crypto.md5('load-' + number, 'hex');
    const id = [hash.slice(0, 8), hash.slice(8, 12), hash.slice(12, 16), hash.slice(16, 20), hash.slice(20)].join('-');
    request.activationId = id;
    request.activationSecret = crypto.hmac('sha256', secretKey, id + '\0' + callId, 'base64rawurl');
    request.action = allowed ? 'load.action' : 'load.denied';
  } else if (method === 'CheckEventPermission') {
    request.eventType = allowed ? 'EVENT_TYPE_PARTICIPANT_JOINED' : 'EVENT_TYPE_PARTICIPANT_LEFT';
  } else {
    request.mediaType = allowed ? 'MEDIA_TYPE_AUDIO' : 'MEDIA_TYPE_VIDEO';
  }

  const tags = { rpc: method };
  requestCount.add(1, tags);
  let response;
  try {
    response = client.invoke('routes.v1.RoutesService/' + method, request, { timeout: '5s', tags });
  } catch (error) {
    correct.add(false, tags);
    throw error;
  }
  const expectedPlugins = allowed ? Math.min(perCall, activations - group * perCall) : 0;
  const ok = check(response, {
    'expected permission result': (result) => {
      if (result.status !== grpc.StatusOK || !result.message) return false;
      const message = result.message;
      if (method === 'CheckActionPermission') return Boolean(message.allowed) === allowed;
      if (Boolean(message.canSend) !== allowed) return false;
      const plugins = method === 'CheckEventPermission' ? message.pluginIds : message.plugins;
      const ids = (plugins || []).map((plugin) => typeof plugin === 'string' ? plugin : plugin.pluginId);
      const expected = new Set(Array.from({ length: expectedPlugins }, (_, i) => 'load-plugin-' + (group * perCall + i + 1)));
      return ids.length === expectedPlugins && new Set(ids).size === expectedPlugins && ids.every((id) => expected.has(id));
    },
  }, tags);
  correct.add(ok, tags);
}

export function observeHealth() {
  observerOk.add(http.get(stub + '/stats', { timeout: '5s' }).status === 200);
  sleep(5);
}

export function teardown() {
  if (!healthEnabled) return;
  const response = http.get(stub + '/stats', { timeout: '5s' });
  observerOk.add(response.status === 200);
  if (response.status !== 200) return;

  const probes = response.json().filter((probe) => probe.id >= 1 && probe.id <= activations);
  let repeated = 0;
  let started = 0;
  let finished = 0;
  let non200 = 0;
  let aborted = 0;
  for (const probe of probes) {
    if (probe.started >= 2) {
      repeated++;
      maxGap.add(probe.maxGapMs);
    }
    started += probe.started;
    finished += probe.finished;
    non200 += probe.non200;
    aborted += probe.aborted;
  }
  coverage.add(repeated / activations);
  probeStarts.add(started);
  probeFinished.add(finished);
  probeNon200.add(non200);
  probeAborted.add(aborted);
  console.log(`Probed activations: ${probes.length}/${activations}, probed at least twice: ${repeated}/${activations}`);
}
