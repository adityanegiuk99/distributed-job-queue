import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate } from 'k6/metrics';

const base = __ENV.BASE_URL || 'http://localhost:8080';
const key = __ENV.API_KEY || 'local-dev-api-key';
const run = __ENV.RUN_ID || `${Date.now()}`;
const headers = { 'Content-Type': 'application/json', 'X-API-Key': key };
const accepted = new Rate('accepted_jobs');

export const options = {
  scenarios: {
    submit: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || 5),
      duration: __ENV.DURATION || '30s',
    },
  },
  thresholds: { checks: ['rate==1'], accepted_jobs: ['rate==1'] },
};

export default function () {
  const idempotencyKey = `k6-${run}-${__VU}-${__ITER}`;
  const body = JSON.stringify({
    type: 'SIMULATED_EMAIL',
    payload: { recipient: 'load@example.com', subject: 'Load test' },
    idempotencyKey,
  });
  const created = http.post(`${base}/jobs`, body, { headers, tags: { name: 'POST /jobs' } });
  const ok = check(created, { 'created job': r => r.status === 201 && !!r.json('id') });
  accepted.add(ok);
  if (!ok) return;
  const id = created.json('id');
  const repeat = http.post(`${base}/jobs`, body, { headers, tags: { name: 'POST /jobs duplicate' } });
  check(repeat, { 'duplicate returns same ID': r => r.status === 201 && r.json('id') === id });
  const found = http.get(`${base}/jobs/${id}`, { headers, tags: { name: 'GET /jobs/:id' } });
  check(found, { 'job is readable': r => r.status === 200 });
  sleep(Number(__ENV.PAUSE_SECONDS || 0.1));
}
