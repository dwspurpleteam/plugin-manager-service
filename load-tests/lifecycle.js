import { sleep } from 'k6';
import exec from 'k6/execution';
import http from 'k6/http';
import { Counter, Rate, Trend } from 'k6/metrics';

const base = 'http://manager:8080/v1/activations';
const stateTimeoutMs = 20_000;
const headers = { 'Content-Type': 'application/json' };
const completed = new Counter('lifecycle_completed');
const success = new Rate('lifecycle_success');
const transitionTime = new Trend('lifecycle_transition_ms', true);
const terminalFailures = new Set(['FAILED', 'SUSPENDED', 'DEGRADED']);

function awaitState(url, expected, startedAt) {
  while (Date.now() - startedAt < stateTimeoutMs) {
    const response = http.get(url, { timeout: '2s', tags: { name: 'GET activation state' } });
    if (response.status !== 200) throw new Error('State lookup returned HTTP ' + response.status);
    const state = response.json();
    if (state.state === expected) return;
    if (terminalFailures.has(state.state) || state.state === 'STOPPED') {
      throw new Error(`Expected ${expected}, got ${state.state} (${state.failureCode})`);
    }
    sleep(0.25);
  }
  throw new Error('Timed out waiting for ' + expected);
}

export function lifecycle() {
  const callId = 'lifecycle-' + exec.scenario.iterationInTest;
  const requestedBy = 'load-test';
  let ok = false;
  try {
    const activationStarted = Date.now();
    const activation = http.post(base, JSON.stringify({
      callId, requestedBy, idempotencyKey: callId,
      pluginId: 'lifecycle-plugin', pluginVersion: '1.0.0', pluginRegistryId: 'local',
    }), { headers, timeout: '2s', tags: { name: 'POST activation' } });
    if (activation.status !== 202) throw new Error('Activation returned HTTP ' + activation.status);
    const id = activation.json('activationId');
    if (!id) throw new Error('Activation response omitted activationId');
    const url = base + '/' + id;
    awaitState(url, 'ACTIVE', activationStarted);
    transitionTime.add(Date.now() - activationStarted, { transition: 'activate' });

    const deactivationStarted = Date.now();
    const deactivation = http.post(url + '/deactivate', JSON.stringify({ requestedBy }),
      { headers, timeout: '2s', tags: { name: 'POST deactivation' } });
    if (deactivation.status !== 202) throw new Error('Deactivation returned HTTP ' + deactivation.status);
    awaitState(url, 'STOPPED', deactivationStarted);
    transitionTime.add(Date.now() - deactivationStarted, { transition: 'deactivate' });
    completed.add(1);
    ok = true;
  } catch (error) {
    console.error(`${callId}: ${error.message}`);
  } finally {
    success.add(ok);
  }
}
