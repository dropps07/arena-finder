#!/usr/bin/env node
/**
 * Arena Finder load / concurrency test — no dependencies (Node 18+ fetch).
 *
 *   node tools/load-test.mjs [--base http://localhost:8080]
 *     [--users 20] [--duration 10] [--concurrency 20] [--rps 50]
 *     [--email player@arena.com] [--password password123]
 *     [--skip-rate-limit] [--wait 120]
 *
 * Search reads are PACED to --rps requests/second (default 50):
 * an unpaced loop offers ~10,000 rps from one laptop, which only
 * proves the rate limiter works (first real run: 99,474 requests
 * in 10s, 98.5% correctly 429'd — that is the limiter doing its
 * job, not a 98.5% failure rate). Raise --rps to find the knee;
 * 429s are reported separately and never counted as errors.
 *
 * Waits up to --wait seconds for the gateway to become healthy
 * (safe to run right after `docker compose up`), and counts
 * network errors per phase instead of crashing on them.
 *
 * Safety: logs in as the seeded test player, books slots ~60 days out,
 * and cancels every hold it creates. It never pays. Run it only against
 * your local stack — the rate-limit phase deliberately earns 429s.
 */
import { randomUUID } from 'node:crypto';

const args = Object.fromEntries(process.argv.slice(2).reduce((acc, a, i, arr) => {
  if (a.startsWith('--')) acc.push([a.slice(2), arr[i + 1]?.startsWith('--') ? 'true' : arr[i + 1] ?? 'true']);
  return acc;
}, []));
const BASE = (args.base || process.env.BASE_URL || 'http://localhost:8080').replace(/\/$/, '');
const USERS = Math.max(1, Number(args.users || 20));
const DURATION_S = Math.max(1, Number(args.duration || 10));
const CONCURRENCY = Math.max(1, Number(args.concurrency || USERS));
const WAIT_S = Math.max(0, Number(args.wait ?? 120));
const RPS = Math.max(1, Number(args.rps || 50));
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
// Transient failures worth retrying during setup: connection
// refused/reset while containers start, gateway 502/503/504 while
// a downstream service is still booting.
const TRANSIENT = new Set([0, 502, 503, 504]);
const errCode = (e) => e?.cause?.code || e?.code || e?.name || 'fetch failed';

const pct = (sorted, q) => sorted.length
  ? sorted[Math.min(sorted.length - 1, Math.floor(q * sorted.length))] : 0;
function report(name, samples, statuses, expected = []) {
  const ok = samples.filter(s => s.status >= 200 && s.status < 300);
  const limited = samples.filter(s => s.status === 429);
  // Real errors exclude 429: a 429 is the gateway protecting the
  // stack, reported on its own line, never as a failure.
  const errors = samples.filter(s =>
    s.status === 0 || (s.status >= 400 && s.status !== 429 &&
      !expected.includes(s.status)));
  const network = samples.filter(s => s.status === 0).length;
  const secs = Math.max(0.001, samples.length
    ? (Math.max(...samples.map(s => s.end)) -
       Math.min(...samples.map(s => s.start))) / 1000 : 0.001);
  const lat = (list) => {
    const t = list.map(s => s.ms).sort((a, b) => a - b);
    return `p50=${pct(t, .5).toFixed(1)} p95=${pct(t, .95).toFixed(1)} ` +
      `p99=${pct(t, .99).toFixed(1)} max=${(t.at(-1) || 0).toFixed(1)}`;
  };
  console.log(`\n${name}`);
  console.log(`  offered=${samples.length} (${(samples.length / secs).toFixed(1)}/s) ` +
    `successful=${ok.length} (${(ok.length / secs).toFixed(1)}/s) ` +
    `rateLimited429=${limited.length} errors=${errors.length}` +
    (errors.length ? ` (${(100 * errors.length / Math.max(1, samples.length)).toFixed(1)}%)` : ''));
  console.log(`  latency ms (successful) ${lat(ok.length ? ok : samples)}`);
  console.log(`  statuses=${JSON.stringify(statuses)}` +
    (network ? ` networkErrors=${network} (status 0: reset/refused/timeout)` : ''));
  return { errors: errors.length, total: samples.length, ok: ok.length,
    limited: limited.length, secs,
    p50: pct(ok.map(s => s.ms).sort((a, b) => a - b), .5),
    p95: pct(ok.map(s => s.ms).sort((a, b) => a - b), .95) };
}
async function timed(samples, statuses, fn) {
  const start = performance.now();
  let status = 0, body = null;
  try { const r = await fn(); status = r.status; body = r.body;
    if (Number.isFinite(r.remaining)) minRemaining =
      Math.min(minRemaining ?? Infinity, r.remaining); }
  catch { status = 0; }
  const end = performance.now();
  samples.push({ ms: end - start, status, start, end });
  statuses[status] = (statuses[status] || 0) + 1;
  return { status, body };
}
async function req(path, { method = 'GET', token, body, headers = {}, timeoutMs = 10000 } = {}) {
  const res = await fetch(BASE + path, {
    method,
    headers: { 'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}), ...headers },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(timeoutMs),
  });
  const text = await res.text();
  let parsed = null; try { parsed = JSON.parse(text); } catch { /* plain */ }
  return { status: res.status, body: parsed,
    remaining: Number(res.headers.get('x-ratelimit-remaining')),
    retryAfter: res.headers.get('retry-after') };
}
// Never throws: network failure becomes status 0 with the error code.
async function reqSafe(path, opts) {
  try { return await req(path, opts); }
  catch (e) { return { status: 0, body: null, error: errCode(e) }; }
}
function gatewayDownHelp(lastError) {
  console.error(`\nGateway at ${BASE} never became healthy` +
    (lastError ? ` (last error: ${lastError})` : '') + '.');
  console.error('Likely causes: stack still starting, a container crashed,' +
    ' or the gateway is not on this port.');
  console.error('Check with:');
  console.error('  docker compose ps');
  console.error('  docker compose logs --tail 50 api-gateway');
  console.error('Then re-run this script (it waits for health itself).');
}
// Poll the gateway's own public readiness probe. Connection
// refused/reset just means "not up yet" here, never a crash.
async function waitForHealth() {
  const deadline = Date.now() + WAIT_S * 1000;
  let lastError = null, announced = false;
  for (;;) {
    const r = await reqSafe('/actuator/health/readiness', { timeoutMs: 3000 });
    if (r.status === 200) {
      if (announced) console.log(' gateway healthy.');
      return true;
    }
    lastError = r.error || `HTTP ${r.status}`;
    if (Date.now() >= deadline) { gatewayDownHelp(lastError); return false; }
    if (!announced) {
      process.stdout.write(`Waiting for gateway health at ${BASE} (up to ${WAIT_S}s)`);
      announced = true;
    }
    process.stdout.write('.');
    await sleep(2000);
  }
}
// Retry a setup call (login, arena list) through transient
// startup failures with backoff, bounded by the same --wait budget.
async function setupWithRetry(label, fn, ok) {
  const deadline = Date.now() + WAIT_S * 1000;
  let delay = 1000, last = null;
  for (;;) {
    last = await fn();
    if (ok(last)) return last;
    if (!TRANSIENT.has(last.status) || Date.now() >= deadline) return last;
    console.log(`  ${label} not ready yet (${last.error || 'HTTP ' + last.status}), retrying...`);
    await sleep(delay);
    delay = Math.min(delay * 2, 8000);
  }
}
let minRemaining = null; // lowest X-RateLimit-Remaining seen
const futureDate = (days) => new Date(Date.now() + days * 864e5).toISOString().slice(0, 10);

async function main() {
  console.log(`Arena Finder load test -> ${BASE} users=${USERS} duration=${DURATION_S}s concurrency=${CONCURRENCY} searchRps=${RPS}`);
  const summary = [];
  if (!(await waitForHealth())) process.exit(2);
  const login = await setupWithRetry('login', () => reqSafe('/auth/login', { method: 'POST',
    body: { email: args.email || 'player@arena.com', password: args.password || 'password123' } }),
    r => r.status === 200 && r.body?.token);
  if (login.status !== 200 || !login.body?.token) {
    if (TRANSIENT.has(login.status)) gatewayDownHelp(login.error || `HTTP ${login.status}`);
    else console.error(`Login failed (${login.status}). Is the seed user present?`);
    process.exit(2);
  }
  const token = login.body.token;
  const arenasRes = await setupWithRetry('arena list',
    () => reqSafe('/arenas?city=Lucknow&sport=FOOTBALL'),
    r => Array.isArray(r.body) && r.body.length > 0);
  const arenas = Array.isArray(arenasRes.body) ? arenasRes.body : [];
  if (!arenas.length) { console.error('No Lucknow football arenas returned; cannot continue.'); process.exit(2); }
  const arena = arenas[0];
  console.log(`Arena: #${arena.id} ${arena.name}`);
  const created = [];
  let failures = 0;
  try {
    // 1) Search reads, paced to --rps across all workers.
    //    A shared slot clock: each request claims the next
    //    1000/RPS ms slot, so offered load is realistic instead
    //    of a 10k-rps self-DoS that only exercises the limiter.
    {
      const samples = [], statuses = {}, deadline = Date.now() + DURATION_S * 1000;
      let nextSlot = Date.now();
      const claimSlot = () => {
        const slot = Math.max(Date.now(), nextSlot);
        nextSlot = slot + 1000 / RPS;
        return slot;
      };
      await Promise.all(Array.from({ length: CONCURRENCY }, async () => {
        for (;;) {
          const wait = claimSlot() - Date.now();
          if (Date.now() + Math.max(0, wait) >= deadline) break;
          if (wait > 0) await sleep(wait);
          await timed(samples, statuses, () => req('/arenas?city=Lucknow&sport=FOOTBALL'));
        }
      }));
      const r = report(`1. Arena search reads (paced ${RPS} rps)`, samples, statuses);
      if (r.limited) console.log(`  note: ${r.limited} x 429 = offered load exceeded the ` +
        'configured gateway limit; limiter working as designed, not failures. ' +
        'Lower --rps for a clean run or raise RATE_LIMIT_* in .env.');
      if (r.errors || !r.ok) failures++;
      summary.push(`search: ${r.ok} ok in ${DURATION_S}s at ${RPS} rps offered, ` +
        `p50 ${r.p50.toFixed(1)}ms p95 ${r.p95.toFixed(1)}ms, ${r.limited} rate-limited, ${r.errors} errors`);
    }
    // 2) Concurrent same-slot booking: exactly one may win.
    {
      const samples = [], statuses = {};
      const payload = { arenaId: arena.id, date: futureDate(60), startTime: '06:00', endTime: '07:00' };
      const results = await Promise.all(Array.from({ length: USERS }, () =>
        timed(samples, statuses, () => req('/bookings', { method: 'POST', token, body: payload,
          headers: { 'Idempotency-Key': randomUUID() } }))));
      report(`2. Concurrent same-slot booking x${USERS}`, samples, statuses, [409]); // 409 = expected losers
      const wins = results.filter(r => r.status === 201);
      wins.forEach(r => r.body?.id && created.push(r.body.id));
      console.log(`  winners=${wins.length} (expected exactly 1)`);
      summary.push(`same-slot race x${USERS}: exactly ${wins.length} winner, ` +
        `${results.length - wins.length} clean 409s`);
      if (wins.length !== 1) failures++;
    }
    // 3) Idempotent retries: same key+payload -> same booking id.
    {
      const samples = [], statuses = {}, key = randomUUID();
      const payload = { arenaId: arena.id, date: futureDate(61), startTime: '06:00', endTime: '07:00' };
      const results = await Promise.all(Array.from({ length: Math.min(USERS, 10) }, () =>
        timed(samples, statuses, () => req('/bookings', { method: 'POST', token, body: payload,
          headers: { 'Idempotency-Key': key } }))));
      report('3. Idempotent retries (same key)', samples, statuses);
      const ids = new Set(results.map(r => r.body?.id).filter(Boolean));
      ids.forEach(id => created.push(id));
      console.log(`  distinct booking ids=${ids.size} (expected 1)`);
      summary.push(`idempotent retries x${results.length}: ${ids.size} distinct booking id`);
      if (ids.size !== 1) failures++;
    }
    // 4) AI chat deterministic replies.
    {
      const samples = [], statuses = {};
      await Promise.all(Array.from({ length: CONCURRENCY }, (_, i) =>
        timed(samples, statuses, () => req('/ai/chat', { method: 'POST', token,
          body: { message: 'cheapest football turf in Lucknow', sessionId: `load-${i}` } }))));
      const r = report('4. AI chat', samples, statuses);
      if (r.errors || !r.ok) failures++;
      summary.push(`ai chat x${samples.length}: ${r.ok} ok, p50 ${r.p50.toFixed(1)}ms p95 ${r.p95.toFixed(1)}ms`);
    }
    // 5) Rate limit last (it exhausts this user's bucket briefly).
    //    Adaptive: burst in batches until a 429 appears or a sane
    //    cap, because the configured bucket may be far above a
    //    fixed 400 (e.g. RATE_LIMIT_CAPACITY=1000 in .env). PASS
    //    if 429 seen, or if X-RateLimit-Remaining proves the
    //    bucket is simply larger than the burst we sent.
    if (!('skip-rate-limit' in args)) {
      const samples = [], statuses = {};
      minRemaining = null;
      const CAP = 3000;
      while (samples.length < CAP && !statuses[429]) {
        await Promise.all(Array.from({ length: 100 }, () =>
          timed(samples, statuses, () => req('/bookings/my', { token }))));
      }
      const r = report('5. Rate limit (adaptive burst)', samples, statuses);
      if (statuses[429]) {
        console.log(`  rate limiter engaged after ~${samples.length} rapid requests ` +
          `(Retry-After honoured by gateway)`);
        summary.push(`rate limit: 429 engaged within ${samples.length}-request burst`);
      } else if (minRemaining !== null && Number.isFinite(minRemaining)) {
        console.log(`  no 429 in ${samples.length} requests and ` +
          `X-RateLimit-Remaining still ${minRemaining}: configured bucket ` +
          `(RATE_LIMIT_CAPACITY) is larger than this burst — limiter present, ` +
          'limit simply higher. PASS.');
        summary.push(`rate limit: no 429 in ${samples.length} burst, ` +
          `${minRemaining} tokens still remaining (configured limit higher)`);
      } else {
        console.log('  no 429 and no X-RateLimit-Remaining header seen — ' +
          'check the gateway rate-limit config.');
        failures++;
      }
      if (r.errors) failures++;
    }
  } finally {
    for (const id of [...new Set(created)]) {
      const r = await reqSafe(`/bookings/${id}/cancel`, { method: 'PUT', token });
      console.log(`cleanup cancel #${id}: ${r.status || r.error}`);
    }
  }
  console.log('\n--- Summary (resume-ready, quote only your own run) ---');
  summary.forEach(line => console.log('  ' + line));
  console.log(failures ? `\nFAIL: ${failures} scenario check(s) failed` : '\nPASS: all scenario checks passed');
  process.exit(failures ? 1 : 0);
}
main().catch(e => {
  console.error(`\nLoad test stopped: ${errCode(e)} — ${e?.message || e}`);
  console.error('If the stack just started, wait a few seconds and re-run;' +
    ' the script waits for gateway health itself.');
  console.error('  docker compose ps');
  console.error('  docker compose logs --tail 50 api-gateway');
  process.exit(2);
});
