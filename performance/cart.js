import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import { randomBytes } from 'k6/crypto';
import exec from 'k6/execution';

const gateway = __ENV.CART_GATEWAY || 'http://127.0.0.1:8888';
const users = new SharedArray('isolated cart users', () => JSON.parse(__ENV.CART_USERS_JSON || '[]'));
if (!/^https?:\/\/[^/]+$/.test(gateway) || !users.length) {
  throw new Error('Provide an isolated gateway origin and test users via CART_USERS_JSON');
}

const contested = __ENV.CART_PROFILE === 'same-user';
const scale = Number(__ENV.CART_LOAD_SCALE || 1);
export const options = {
  discardResponseBodies: true,
  scenarios: contested ? {
    contested: { executor: 'constant-vus', vus: Number(__ENV.CART_VUS || 10), duration: '30s', exec: 'adjust' }
  } : {
    read: { executor: 'constant-arrival-rate', rate: 500 * scale, timeUnit: '1s',
      duration: scale === 1 ? '30m' : '10m', preAllocatedVUs: 120 * scale, exec: 'list' },
    write: { executor: 'constant-arrival-rate', rate: 100 * scale, timeUnit: '1s',
      duration: scale === 1 ? '30m' : '10m', preAllocatedVUs: 40 * scale, exec: 'set' }
  },
  thresholds: contested ? {
    'checks{operation:adjust}': ['rate==1']
  } : {
    'http_req_duration{operation:list}': ['p(99)<150'],
    'http_req_duration{operation:set}': ['p(99)<200'],
    checks: ['rate>0.999']
  }
};

function request(method, path, input, operation) {
  const identity = users[contested ? 0 : (exec.vu.idInTest - 1) % users.length];
  return http.request(method, gateway + path.replace('{skuId}', String(identity.skuId)),
    input == null ? null : JSON.stringify(input),
    { headers: { Authorization: 'Bearer ' + identity.accessToken, 'Content-Type': 'application/json' },
      tags: { operation }, timeout: operation === 'list' ? '500ms' : '2s' });
}

export function list() {
  check(request('GET', '/api/v1/cart/items', null, 'list'), { 'cart listed': response => response.status === 200 });
}

export function set() {
  check(request('PUT', '/api/v1/cart/items/{skuId}', { quantity: 2 + exec.vu.iterationInScenario % 2 }, 'set'),
    { 'cart set': response => response.status === 200 });
}

function requestId() {
  const random = Array.from(new Uint8Array(randomBytes(10)), byte => byte.toString(16).padStart(2, '0')).join('');
  const millis = Date.now().toString(16).padStart(12, '0');
  const variant = ((parseInt(random[3], 16) & 3) | 8).toString(16);
  return [millis.slice(0, 8), millis.slice(8), '7' + random.slice(0, 3),
    variant + random.slice(4, 7), random.slice(7, 19)].join('-');
}

export function adjust() {
  const operation = 'adjust';
  const response = request('POST', '/api/v1/cart/items/{skuId}/adjustments',
    { delta: exec.vu.iterationInScenario % 2 ? -1 : 1, requestId: requestId() }, operation);
  check(response, { 'accepted, bounded or limited': value => [200, 409, 429].includes(value.status) }, { operation });
}
