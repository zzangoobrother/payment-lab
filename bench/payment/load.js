// 고정 도착률 결제 부하. bench.py가 환경 변수를 주어 실행한다.
import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const RATE = Number(__ENV.RATE);
const WARM = Number(__ENV.WARM || 0);
const SECONDS = Number(__ENV.SECONDS);
// 매장 도착률. 없거나 0이면 매장 시나리오와 지표를 만들지 않는다
const POS_RATE = Number(__ENV.POS_RATE || 0);
// Mock 결제사의 응답 지연(ms). 토큰에 실어 보낸다
const DELAY = Number(__ENV.DELAY || 100);
// 예열과 본 구간의 주문 번호가 겹치지 않게 하는 시작 번호
const MAIN_OFFSET = 100000;
const POS_MAIN_OFFSET = 10000;

// 응답 코드와 결제 상태의 조합마다 카운터 하나. k6는 지표를 시작할 때 선언해야 한다
const CODES = ['0', '200', '201', '202', '400', '401', '404', '409', '410', '422', '429', '500', '502', '503', '504'];
const STATES = ['PROCESSING', 'UNKNOWN', 'PAID', 'FAILED', 'CANCELING', 'CANCELED', 'RECOVERING', 'NONE'];
// 채널마다 주문 접두어, 지표, 신원 헤더가 다르다
function channelOf(name, prefix, orderPrefix, keyPrefix, identity) {
  const counters = {};
  for (const code of CODES) {
    for (const state of STATES) {
      counters[`${code}_${state}`] = new Counter(`${prefix}resp_${code}_${state}`);
    }
  }
  return {
    name,
    orderPrefix,
    keyPrefix,
    identity,
    counters,
    other: new Counter(`${prefix}resp_other_NONE`),
    paid: new Trend(`${prefix}paid_ms`, true),
    // 본 구간에서 보낸 요청 수. 응답 수와 다르면 끝나지 않은 요청이 있는 것이다
    started: new Counter(`${prefix}started`),
  };
}

const online = channelOf('ONLINE', '', 'B-', 'bench-', { 'X-Client-Token': 'bench-on', 'X-Member-Id': '1' });
const store = POS_RATE > 0
  ? channelOf('POS', 'pos_', 'P-', 'bench-pos-', { 'X-Client-Token': 'bench-pos', 'X-Terminal-Id': 'T-1' })
  : null;

const arrival = (rate, seconds, start, offset, exported) => ({
  executor: 'constant-arrival-rate',
  rate,
  timeUnit: '1s',
  duration: `${seconds}s`,
  startTime: `${start}s`,
  preAllocatedVUs: Math.max(50, rate * 3),
  maxVUs: 1500,
  exec: exported,
  env: { OFFSET: String(offset) },
});

const scenarios = { main: arrival(RATE, SECONDS, WARM, MAIN_OFFSET, 'default') };
if (WARM > 0) {
  scenarios.warm = arrival(RATE, WARM, 0, 0, 'default');
}
if (POS_RATE > 0) {
  scenarios.pos_main = arrival(POS_RATE, SECONDS, WARM, POS_MAIN_OFFSET, 'pos');
  if (WARM > 0) {
    scenarios.pos_warm = arrival(POS_RATE, WARM, 0, 0, 'pos');
  }
}

export const options = {
  scenarios,
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'max'],
};

function pay(channel, main) {
  const n = Number(__ENV.OFFSET) + exec.scenario.iterationInTest;
  if (main) {
    channel.started.add(1);
  }
  const response = http.post(`${__ENV.BASE}/v1/payments`, JSON.stringify({
    orderRef: `${channel.orderPrefix}${n}`,
    channel: channel.name,
    legs: [{ method: 'CARD', amount: 10000 }],
    authToken: `mock-delay-${DELAY}`,
  }), {
    headers: {
      'Content-Type': 'application/json',
      ...channel.identity,
      'Idempotency-Key': `${channel.keyPrefix}${n}`,
    },
  });
  let body = null;
  try {
    body = response.json();
  } catch (e) {
    // 본문이 없거나 JSON이 아니면 상태 없음으로 센다
  }
  const state = body && STATES.includes(body.status) ? body.status : 'NONE';
  if (state === 'UNKNOWN') {
    console.log(`UNKNOWN_ID ${body.paymentId}`);
  }
  if (!main) {
    return;
  }
  (channel.counters[`${response.status}_${state}`] || channel.other).add(1);
  if (response.status === 201 && state === 'PAID') {
    channel.paid.add(response.timings.duration);
  }
}

export default function () {
  const main = exec.scenario.name === 'main';
  // 본 구간의 시작 시각(에포크 ms)을 bench.py에 알린다. VU를 만드는 시간 때문에 k6를 띄운 시각으로는 알 수 없다
  if (__ENV.MARK && main && exec.scenario.iterationInTest === 0) {
    console.log(`MAIN_STARTED ${Date.now()}`);
  }
  pay(online, main);
}

export function pos() {
  pay(store, exec.scenario.name === 'pos_main');
}

export function handleSummary(data) {
  return { [__ENV.SUMMARY]: JSON.stringify(data) };
}
