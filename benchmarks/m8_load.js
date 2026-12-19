import crypto from 'k6/crypto';
import exec from 'k6/execution';
import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';

const origin = __ENV.ORIGIN || 'http://127.0.0.1:18090';
if (!/^http:\/\/127\.0\.0\.1:\d+$/.test(origin)) {
  throw new Error('Use an isolated loopback deployment');
}
const workload = __ENV.WORKLOAD || 'mixed';
const bytes = Number(__ENV.PAYLOAD_BYTES || 524288);
const clients = Number(__ENV.CLIENTS || 1);
const offeredRate = Number(__ENV.OFFERED_RATE || 0);
const duration = __ENV.DURATION || '10s';
const trialSeed = Number(__ENV.TRIAL_SEED || 2026);
if (!Number.isInteger(bytes) || bytes < 8 || bytes > 4194304 || bytes % 4 !== 0
    || ![1, 10, 50, 100].includes(clients) || !Number.isInteger(offeredRate) || offeredRate < 0
    || !['metadata', 'download', 'unique', 'duplicate', 'conflict', 'mixed'].includes(workload)) {
  throw new Error('Invalid workload, payload size or client count');
}
export const options = {
  scenarios: { load: offeredRate > 0
    ? { executor: 'constant-arrival-rate', rate: offeredRate, timeUnit: '1s', preAllocatedVUs: clients,
        maxVUs: clients, duration }
    : { executor: 'constant-vus', vus: clients, duration } },
  setupTimeout: '4m',
  noConnectionReuse: __ENV.FRESH_CONNECTION === '1',
  discardResponseBodies: true,
  summaryTrendStats: ['count', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: { integrity_errors: ['count==0'], lost_updates: ['count==0'] },
};

const errors = new Counter('unexpected_responses');
const integrity = new Counter('integrity_errors');
const verified = new Counter('verified_downloads');
const lost = new Counter('lost_updates');
const conflicts = new Counter('observed_conflicts');
const limited = new Counter('rate_limited');
const unavailable = new Counter('service_unavailable');
const responses = new Counter('workload_responses');
const uploaded = new Counter('uploaded_bytes');
const downloaded = new Counter('downloaded_bytes');
const metadataMs = new Trend('metadata_ms', true);
const downloadMs = new Trend('download_ms', true);
const uploadMs = new Trend('upload_ms', true);

function payload(seed, iteration = 0) {
  const words = new Uint32Array(bytes / 4);
  let state = seed | 0;
  for (let index = 0; index < words.length; index++) {
    state ^= state << 13;
    state ^= state >>> 17;
    state ^= state << 5;
    words[index] = state;
  }
  words[0] = seed;
  words[1] = iteration;
  return words.buffer;
}

function path(id) {
  return origin + '/api/v1/objects' + (id ? '/' + id : '');
}

function params(token, name, extra = {}) {
  return { headers: { Authorization: 'Bearer ' + token }, tags: { name }, ...extra };
}

function json(url, body, name, token) {
  return http.post(url, JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: 'Bearer ' + token } : {}) },
    responseType: 'text', tags: { name },
  });
}

function requireStatus(response, status) {
  if (response.status !== status) throw new Error('Fixture request failed with HTTP ' + response.status);
  return response.json();
}

function uploadParams(token, expected) {
  const request = params(token, 'upload', { responseType: 'text' });
  request.headers['Content-Type'] = 'application/octet-stream';
  request.headers['If-Match'] = expected;
  request.responseCallback = http.expectedStatuses(201, 409, 412);
  return request;
}

export function setup() {
  const identity = { username: 'm8-' + Date.now(), password: 'm8-' + Math.random() + '-' + Date.now() };
  requireStatus(json(origin + '/api/v1/auth/register', identity, 'register'), 201);
  const token = requireStatus(json(origin + '/api/v1/auth/login', identity, 'login'), 200).accessToken;
  const content = payload(2026);
  const sha = crypto.sha256(content, 'hex');
  const id = requireStatus(json(path(), { name: 'historical' }, 'create', token), 201).id;
  const initial = http.post(path(id) + '/versions', content, uploadParams(token, '"empty"'));
  const historical = requireStatus(initial, 201);
  requireStatus(http.post(path(id) + '/versions', payload(2027), uploadParams(token, initial.headers.Etag)), 201);
  if (historical.sha256 !== sha) throw new Error('Fixture upload digest mismatch');
  if (__ENV.COLD_CACHE !== '1') {
    for (let index = 0; index < 20; index++) {
      const result = http.get(path(id), params(token, 'warmup'));
      if (result.status !== 200) throw new Error('Metadata warm-up failed');
    }
  }
  const updateIds = [];
  if (['mixed', 'unique', 'duplicate', 'conflict'].includes(workload)) {
    for (let index = 0; index < clients; index++) {
      updateIds.push(requireStatus(json(path(), { name: 'update-' + index }, 'create', token), 201).id);
    }
  }
  return { token, id, version: historical.id, sha, updateIds };
}

let head = '"empty"';
const duplicate = payload(2026);
const duplicateHash = crypto.sha256(duplicate, 'hex');

function successful(response, expected) {
  responses.add(1, { status: String(response.status) });
  if (response.status === expected) return true;
  if (response.status === 429) limited.add(1);
  else if (response.status === 503) unavailable.add(1);
  else errors.add(1);
  return false;
}

function readMetadata(fixture) {
  const response = http.get(path(fixture.id), params(fixture.token, 'metadata'));
  if (successful(response, 200)) metadataMs.add(response.timings.duration);
}

function download(fixture) {
  const url = path(fixture.id) + '/versions/' + fixture.version + '/content';
  const response = http.get(url, params(fixture.token, 'historical_download', { responseType: 'binary' }));
  if (successful(response, 200)) {
    const matches = crypto.sha256(response.body, 'hex') === fixture.sha;
    integrity.add(Number(!matches));
    if (matches) verified.add(1);
    downloaded.add(response.body.byteLength);
    downloadMs.add(response.timings.duration);
  }
}

function publish(fixture, unique, compete) {
  const iteration = exec.vu.iterationInScenario;
  const seed = offeredRate > 0 ? trialSeed : trialSeed ^ (exec.vu.idInTest << 16);
  const serial = offeredRate > 0 ? exec.scenario.iterationInTest : iteration;
  const body = unique ? payload(seed || 1, serial) : duplicate;
  const hash = unique ? crypto.sha256(body, 'hex') : duplicateHash;
  const id = fixture.updateIds[exec.vu.idInTest - 1];
  const url = path(id) + '/versions';
  const request = uploadParams(fixture.token, head);
  const outcomes = compete ? http.batch([
    ['POST', url, body, request],
    ['POST', url, body, request],
  ]) : [http.post(url, body, request)];
  const winners = outcomes.filter(response => response.status === 201);
  const rejected = outcomes.filter(response => [409, 412].includes(response.status)).length;
  conflicts.add(rejected);
  if (compete) lost.add(Number(winners.length > 1 || (rejected === 1 && winners.length !== 1)));
  outcomes.filter(response => ![409, 412].includes(response.status)).forEach(response => successful(response, 201));
  if (winners.length === 1) {
    const response = winners[0];
    head = response.headers.Etag;
    if (compete && rejected === 1) {
      const current = http.get(path(id), params(fixture.token, 'verify_head'));
      if (successful(current, 200)) lost.add(Number(current.headers.Etag !== head));
    }
    integrity.add(Number(response.json('sha256') !== hash));
    uploaded.add(bytes);
    uploadMs.add(response.timings.duration);
  } else if (rejected > 0) {
    const current = http.get(path(id), params(fixture.token, 'resync'));
    if (successful(current, 200)) head = current.headers.Etag;
  }
}

export default function (fixture) {
  integrity.add(0);
  lost.add(0);
  switch (workload) {
    case 'metadata': readMetadata(fixture); break;
    case 'download': download(fixture); break;
    case 'unique': publish(fixture, true, false); break;
    case 'duplicate': publish(fixture, false, false); break;
    case 'conflict': publish(fixture, false, true); break;
    case 'mixed': {
      const step = (offeredRate > 0 ? exec.scenario.iterationInTest : exec.vu.iterationInScenario) % 10;
      if (step === 0) publish(fixture, false, false);
      else if (step < 4) download(fixture);
      else readMetadata(fixture);
      break;
    }
  }
}

export function handleSummary(data) {
  return {
    stdout: JSON.stringify({ ...data.metrics, test_run_duration_ms: data.state.testRunDurationMs }) + '\n',
    ...(__ENV.SUMMARY ? { [__ENV.SUMMARY]: JSON.stringify(data, null, 2) } : {}),
  };
}
