'use strict';
// Testes rodam também no staging do auto-deploy, herdando o ambiente de
// produção do PM2 (MIN_VERSION etc.) — sem limpar, a ativação de teste
// (appVersion antiga) é recusada e o deploy inteiro é barrado.
for (const k of ['MIN_VERSION', 'LATEST_VERSION', 'UPDATE_MESSAGE', 'TRUST_PROXY',
  'ACTIVE_WINDOW_SEC', 'BRUTE_MAX_FAILURES', 'BRUTE_WINDOW_MS', 'BRUTE_LOCK_MS',
  'ADMIN_TOKEN', 'DATA_DIR', 'RESOURCES_DIR', 'DEPLOY_TOKEN']) delete process.env[k];
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { createApp, sanitizeTargetHost, compareVersions } = require('../src/app');

const ADMIN = 'token-de-teste-com-mais-de-16-chars';
let base;
let server;
let dataDir;
let clock;

async function req(method, pathname, { token, body, headers } = {}) {
  const res = await fetch(`${base}${pathname}`, {
    method,
    headers: {
      'content-type': 'application/json',
      ...(token ? { authorization: `Bearer ${token}` } : {}),
      ...headers,
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch { /* texto puro */ }
  return { status: res.status, text, json };
}

async function createLicense(overrides = {}) {
  const r = await req('POST', '/api/admin/licenses', {
    token: ADMIN,
    body: { annotation: 'Pessoa Teste', validityDays: 30, ...overrides },
  });
  assert.equal(r.status, 201, r.text);
  return r.json;
}

async function activate(code, deviceId = 'device-1', extra = {}) {
  return req('POST', '/api/app/activate', {
    body: { code, deviceId, deviceName: 'POCO Teste', appVersion: '2.0.32-native', ...extra },
  });
}

before(async () => {
  dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'ascan-server-test-'));
  const resourcesDir = path.join(dataDir, 'resources');
  fs.mkdirSync(resourcesDir, { recursive: true });
  fs.writeFileSync(path.join(resourcesDir, 'combos.txt'), '# === Combo A ===\nuserA:passA\n# === Combo B ===\nuserB:passB\ncombo-placeholder\n');
  fs.writeFileSync(path.join(resourcesDir, 'proxies.txt'), 'proxy-placeholder\n');
  fs.writeFileSync(path.join(resourcesDir, 'update.json'), '{"version":"2.0.32-native"}');
  fs.writeFileSync(path.join(resourcesDir, 'AScan-Agent.apk'), 'apk-fake');
  clock = Date.parse('2026-12-14T12:00:00Z');
  ({ server } = createApp({
    adminToken: ADMIN,
    dataDir,
    resourcesDir,
    bruteMaxFailures: 3,
    now: () => clock,
  }));
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
});

after(() => {
  server.close();
  fs.rmSync(dataDir, { recursive: true, force: true });
});

test('painel e healthz respondem; admin exige token', async () => {
  assert.equal((await req('GET', '/healthz')).status, 200);
  const panel = await req('GET', '/admin');
  assert.equal(panel.status, 200);
  assert.match(panel.text, /Painel de licenças/);
  const home = await req('GET', '/');
  assert.equal(home.status, 200);
  assert.ok(home.text.includes('<meta name="monetag" content="bf4a79d470787f629e20966a4699377f">'), 'meta Monetag na pagina publica');
  assert.doesNotMatch(home.text, /Painel de licenças/);
  assert.ok(!panel.text.includes('name="monetag"'), 'admin sem meta Monetag');
  assert.equal((await req('GET', '/api/admin/overview')).status, 401);
  assert.equal((await req('GET', '/api/admin/overview', { token: 'errado-errado-errado' })).status, 401);
  assert.equal((await req('GET', '/api/admin/overview', { token: ADMIN })).status, 200);
});

test('gerar código: validações, padrão 1 aparelho e hash-only no disco', async () => {
  const bad = await req('POST', '/api/admin/licenses', {
    token: ADMIN, body: { annotation: 'X', validityDays: 15 },
  });
  assert.equal(bad.status, 400);
  const noNote = await req('POST', '/api/admin/licenses', {
    token: ADMIN, body: { validityDays: 30 },
  });
  assert.equal(noNote.status, 400);

  const { code, license } = await createLicense();
  assert.match(code, /^ASCAN(-[A-Z0-9]{4}){4}$/);
  assert.equal(license.maxDevices, 1);
  assert.equal(license.status, 'pending');
  assert.equal(license.expiresAt, null); // validade começa na ativação

  const dbRaw = fs.readFileSync(path.join(dataDir, 'db.json'), 'utf8');
  assert.ok(!dbRaw.includes(code), 'código em texto puro não pode ir para o disco');
  assert.ok(!dbRaw.includes(code.replaceAll('-', '')), 'nem sem hífens');
});

test('ativar amarra o aparelho; segundo aparelho é recusado; liberar permite trocar', async () => {
  const { code, license } = await createLicense({ annotation: 'Troca Aparelho' });
  const ok = await activate(code, 'celular-A');
  assert.equal(ok.status, 200, ok.text);
  assert.ok(ok.json.sessionToken);
  assert.ok(ok.json.license.expiresAt > ok.json.license.activatedAt);

  // Mesmo aparelho reativa (ex.: reinstalou o app) sem gastar vaga.
  assert.equal((await activate(code, 'celular-A')).status, 200);

  const blocked = await activate(code, 'celular-B');
  assert.equal(blocked.status, 409);
  assert.equal(blocked.json.error, 'device_limit');

  const overview = await req('GET', '/api/admin/overview', { token: ADMIN });
  assert.ok(overview.json.alerts.some((a) => a.type === 'device_limit'));

  // Liberar aparelho no painel -> troca funciona, sessão antiga morre.
  const oldToken = ok.json.sessionToken;
  const rel = await req('POST', `/api/admin/licenses/${license.id}/release-devices`, {
    token: ADMIN, body: {},
  });
  assert.equal(rel.status, 200);
  assert.equal((await activate(code, 'celular-B')).status, 200);
  const stale = await req('POST', '/api/app/revalidate', {
    token: oldToken, body: { deviceId: 'celular-A' },
  });
  assert.equal(stale.status, 401);
});

test('heartbeat: telemetria sanitiza host (sem credenciais) e painel mostra ativo', async () => {
  const { code } = await createLicense({ annotation: 'Escaneador' });
  const act = await activate(code, 'celular-scan');
  const hb = await req('POST', '/api/app/heartbeat', {
    token: act.json.sessionToken,
    body: {
      deviceId: 'celular-scan',
      deviceName: 'POCO Teste',
      appVersion: '2.0.32-native',
      scanning: true,
      targetHost: 'http://usuario:senha-secreta@Servidor.Exemplo.com:8080/get.php?username=x',
      tested: 1200,
      hits: 3,
      scanSeconds: 95,
    },
  });
  assert.equal(hb.status, 200, hb.text);

  const overview = await req('GET', '/api/admin/overview', { token: ADMIN });
  const active = overview.json.activeNow.find((a) => a.annotation === 'Escaneador');
  assert.ok(active, 'deveria estar em ativos agora');
  assert.equal(active.telemetry.scanning, true);
  assert.equal(active.telemetry.targetHost, 'servidor.exemplo.com:8080');
  assert.equal(active.telemetry.tested, 1200);
  assert.equal(active.telemetry.hits, 3);
  assert.equal(active.scanCount, 1);
  assert.ok(active.ip);
  assert.equal(overview.json.stats.scanningNow >= 1, true);

  const dbRaw = fs.readFileSync(path.join(dataDir, 'db.json'), 'utf8');
  assert.ok(!dbRaw.includes('senha-secreta'), 'credencial nunca é guardada');
  assert.ok(!dbRaw.includes('usuario:'), 'userinfo nunca é guardado');

  // Parar o scan gera evento com contadores.
  await req('POST', '/api/app/heartbeat', {
    token: act.json.sessionToken,
    body: { deviceId: 'celular-scan', scanning: false, tested: 1500, hits: 4, scanSeconds: 130 },
  });
  const after2 = await req('GET', '/api/admin/overview', { token: ADMIN });
  assert.ok(after2.json.events.some((e) => e.type === 'scan_stopped'));
});

test('revogar corta revalidação/heartbeat/recursos; liberar restaura', async () => {
  const { code, license } = await createLicense({ annotation: 'Revogável' });
  const act = await activate(code, 'celular-rev');
  const token = act.json.sessionToken;

  const res1 = await req('GET', '/api/app/resources/combos', { token });
  assert.equal(res1.status, 200);
  assert.match(res1.text, /combo-placeholder/);
  const list = await req('GET', '/api/app/resources/combos/list', { token });
  assert.equal(list.status, 200);
  assert.deepEqual(list.json.combos.map((c) => c.name), ['Combo A', 'Combo B']);
  assert.ok(list.json.combos.every((c) => c.lines >= 1 && c.bytes > 0));
  const secB = await req('GET', '/api/app/resources/combos?name=' + encodeURIComponent('Combo B'), { token });
  assert.equal(secB.status, 200);
  assert.match(secB.text, /userB:passB/);
  assert.doesNotMatch(secB.text, /userA/);
  assert.equal((await req('GET', '/api/app/resources/combos/list')).status, 401);
  assert.equal((await req('GET', '/api/app/resources/combos')).status, 401);
  const apk = await req('GET', '/api/app/resources/apk', { token });
  assert.equal(apk.status, 200);
  assert.equal(apk.text, 'apk-fake');
  assert.equal((await req('GET', '/api/app/resources/apk')).status, 401);
  // Download público do APK: baixar é grátis, usar exige código.
  const pub = await req('GET', '/baixar');
  assert.equal(pub.status, 200);
  assert.equal(pub.text, 'apk-fake');
  assert.equal((await req('GET', '/download')).status, 200);
  assert.equal((await req('GET', '/api/app/resources/proxies')).status, 401);
  assert.equal((await req('GET', '/api/app/resources/../db', { token })).status, 404);

  await req('POST', `/api/admin/licenses/${license.id}/revoke`, { token: ADMIN, body: {} });
  const rev = await req('POST', '/api/app/revalidate', { token, body: { deviceId: 'celular-rev' } });
  assert.equal(rev.status, 403);
  assert.equal(rev.json.error, 'license_revoked');
  assert.equal((await req('GET', '/api/app/resources/proxies', { token })).status, 403);
  assert.equal((await activate(code, 'celular-rev')).status, 403);

  await req('POST', `/api/admin/licenses/${license.id}/unrevoke`, { token: ADMIN, body: {} });
  assert.equal((await req('POST', '/api/app/revalidate', {
    token, body: { deviceId: 'celular-rev' },
  })).status, 200);
});

test('validade: vitalício não vence; 7 dias vence e bloqueia', async () => {
  const life = await createLicense({ annotation: 'Vitalício', validityDays: 'lifetime' });
  const actLife = await activate(life.code, 'celular-life');
  assert.equal(actLife.json.license.expiresAt, null);

  const week = await createLicense({ annotation: 'Semana', validityDays: 7 });
  const actWeek = await activate(week.code, 'celular-week');
  assert.equal(actWeek.status, 200);

  clock += 8 * 86400000; // avança 8 dias
  try {
    const expired = await req('POST', '/api/app/revalidate', {
      token: actWeek.json.sessionToken, body: { deviceId: 'celular-week' },
    });
    assert.equal(expired.status, 403);
    assert.equal(expired.json.error, 'license_expired');
    assert.equal((await req('POST', '/api/app/revalidate', {
      token: actLife.json.sessionToken, body: { deviceId: 'celular-life' },
    })).status, 200);
  } finally {
    clock -= 8 * 86400000;
  }
});

test('versão mínima forçada: endpoint público + ativação/revalidação recusadas', async () => {
  const set = await req('PUT', '/api/admin/settings', {
    token: ADMIN,
    body: { minVersion: '2.0.32-native', latestVersion: '2.0.33-native', updateMessage: 'Atualize!' },
  });
  assert.equal(set.status, 200);

  const old = await req('GET', '/api/app/version?version=2.0.31-native');
  assert.equal(old.json.forceUpdate, true);
  assert.equal(old.json.minVersion, '2.0.32-native');
  const current = await req('GET', '/api/app/version?version=2.0.32-native');
  assert.equal(current.json.forceUpdate, false);
  assert.equal(current.json.updateAvailable, true);

  const { code } = await createLicense({ annotation: 'Versão Velha' });
  const blocked = await activate(code, 'celular-old', { appVersion: '2.0.31-native' });
  assert.equal(blocked.status, 426);
  assert.equal(blocked.json.error, 'upgrade_required');
  // App antigo precisa min/latest pra montar a tela obrigatoria e baixar.
  assert.equal(blocked.json.minVersion, '2.0.32-native');
  assert.equal(blocked.json.latestVersion, '2.0.33-native');
  assert.equal(blocked.json.forceUpdate, true);
  assert.equal((await activate(code, 'celular-old')).status, 200);
});

test('anti força-bruta: tentativas erradas bloqueiam o IP', async () => {
  // bruteMaxFailures=3 neste servidor de teste; sucessos anteriores zeraram
  // o contador deste IP, então 3 códigos errados seguidos devem travar.
  for (let i = 0; i < 3; i++) {
    const r = await activate('ASCAN-XXXX-XXXX-XXXX-XXXX', 'celular-brute');
    assert.equal(r.status, 401);
  }
  const locked = await activate('ASCAN-XXXX-XXXX-XXXX-XXXX', 'celular-brute');
  assert.equal(locked.status, 429);
  assert.equal(locked.json.error, 'too_many_attempts');

  const overview = await req('GET', '/api/admin/overview', { token: ADMIN });
  assert.ok(overview.json.alerts.some((a) => a.type === 'activate_failed'));
});

test('helpers: sanitizeTargetHost e compareVersions', () => {
  assert.equal(sanitizeTargetHost('http://u:p@Host.COM:80/x?y=1'), 'host.com:80');
  assert.equal(sanitizeTargetHost('host.com'), 'host.com');
  assert.equal(sanitizeTargetHost(''), null);
  assert.equal(sanitizeTargetHost('não é host!!'), null);
  assert.equal(compareVersions('2.0.31-native', '2.0.32-native'), -1);
  assert.equal(compareVersions('2.0.32', '2.0.32-native'), 0);
  assert.equal(compareVersions('2.1.0', '2.0.99'), 1);
});

test('banner Monetag servido em /ads/banner (ascan-monetag-ads-v1)', async () => {
  const r = await req('GET', '/ads/banner');
  assert.equal(r.status, 200);
  assert.match(r.text, /Parceiro do AScan/);
  assert.match(r.text, /uplcm\.com\/4\/12528644/);
  // Adsterra dormente: codigo guardado, nenhum script executavel dele.
  assert.ok(!/<script(?! type="text\/plain")[^>]*bauval/.test(r.text), 'Adsterra nao pode ser chamado');
});

test('social Monetag servida em /ads/social (ascan-monetag-ads-v1)', async () => {
  const r = await req('GET', '/ads/social');
  assert.equal(r.status, 200);
  assert.match(r.text, /nap5k\.com/);
  assert.ok(!/<script(?! type="text\/plain")[^>]*bauval/.test(r.text), 'Adsterra nao pode ser chamado');
});
