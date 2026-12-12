// Phase 0 smoke: proves the constant-arrival-rate executor, a fixed request timeout and drop accounting (PROJECT_PLAN 9.1, 9.3).
import http from 'k6/http';
import { check } from 'k6';

export const options = {
  scenarios: {
    smoke: {
      executor: 'constant-arrival-rate',
      rate: 20,
      timeUnit: '1s',
      duration: '15s',
      preAllocatedVUs: 10,
      maxVUs: 20,
    },
  },
  thresholds: {
    dropped_iterations: ['count==0'],
    http_req_failed: ['rate==0'],
  },
};

const TARGET = __ENV.TARGET || 'http://localhost:18080';

export default function () {
  // Longer than every application deadline candidate (5s) plus margin, identical for all comparison groups.
  const res = http.get(`${TARGET}/supplier/v1/stays/supplier-stay-42/offers?checkIn=2026-12-20&checkOut=2026-12-22&guests=2`,
    { timeout: '6s', tags: { route: 'supplier-offers' } });
  check(res, { 'status 200': (r) => r.status === 200, 'contract status': (r) => r.json('status') === 'AVAILABLE' });
}
