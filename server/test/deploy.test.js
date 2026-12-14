'use strict';
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const crypto = require('node:crypto');
const { execFileSync } = require('node:child_process');
const { createApp } = require('../src/app');

const ADMIN = 'token-de-teste-com-mais-de-16-chars';
const DEPLOY = 'deploy-token-de-teste-0123456789abcdef';
let base;
let server;
let root; // installRoot simulado (/root/ascan-server)
let dataDir;
let resourcesDir;

const sha = (buf) => crypto.createHash('sha256').update(buf).digest('hex');

function buildPackage({ versionName = '2.2.0-native', tamperApk = false } = {}) {
  const pkg = fs.mkdtempSync(path.join(os.tmpdir(), 'ascan-pkg-'));
  fs.mkdirSync(path.join(pkg, 'server/src'), { recursive: true });
  fs.mkdirSync(path.join(pkg, 'server/public'), { recursive: true });
  fs.mkdirSync(path.join(pkg, 'app'), { recursive: true });
  fs.writeFileSync(path.join(pkg, 'server/src/app.js'), '// codigo novo\n');
  fs.writeFileSync(path.join(pkg, 'server/src/server.js'), '// boot novo\n');
  fs.writeFileSync(path.join(pkg, 'server/public/admin.html'), '<h1>novo</h1>');
  fs.writeFileSync(path.join(pkg, 'server/package.json'), '{"name":"ascan-license-server"}');
  const apk = Buffer.from('apk-novo-fake');
  fs.writeFileSync(path.join(pkg, 'app/AScan-Agent.apk'), apk);
  const update = {
    version: versionName, min_version: '2.1.0-native',
    apk_url: '/api/app/resources/apk', sha256: sha(apk),
    message: 'Novidades do AScan. Atualize!',
  };
  fs.writeFileSync(path.join(pkg, 'app/update.json'), JSON.stringify(update));
  const files = {};
  for (const rel of ['server/src/app.js', 'server/src/server.js', 'server/public/admin.html',
    'server/package.json', 'app/AScan-Agent.apk', 'app/update.json']) {
    files[rel] = sha(fs.readFileSync(path.join(pkg, rel)));
  }
  if (tamperApk) fs.writeFileSync(path.join(pkg, 'app/AScan-Agent.apk'), 'apk-adulterado');
  fs.writeFileSync(path.join(pkg, 'manifest.json'), JSON.stringify({
    versionCode: 400, versionName, commit: 'abc123def456',
    sha256: sha(apk), files,
  }));
  const tar = path.join(pkg, 'deploy.tar.gz');
  execFileSync('tar', ['-czf', tar, '-C', pkg, 'manifest.json', 'server', 'app']);
  const body = fs.readFileSync(tar);
  fs.rmSync(pkg, { recursive: true, force: true });
  return body;
}

async function postDeploy(body, token) {
  const res = await fetch(`${base}/deploy`, {
    method: 'POST',
    headers: {
      'content-type': 'application/gzip',
      'x-content-sha256': sha(body),
      ...(token ? { authorization: `Bearer ${token}` } : {}),
    },
    body,
  });
  return { status: res.status, json: await res.json().catch(() => null) };
}

before(async () => {
  root = fs.mkdtempSync(path.join(os.tmpdir(), 'ascan-root-'));
  dataDir = path.join(root, 'data');
  resourcesDir = path.join(dataDir, 'resources');
  fs.mkdirSync(path.join(root, 'src'), { recursive: true });
  fs.mkdirSync(path.join(root, 'public'), { recursive: true });
  fs.mkdirSync(resourcesDir, { recursive: true });
  fs.writeFileSync(path.join(root, 'src/app.js'), '// codigo velho\n');
  fs.writeFileSync(path.join(root, 'public/admin.html'), '<h1>velho</h1>');
  fs.writeFileSync(path.join(root, 'package.json'), '{"name":"velho"}');
  fs.writeFileSync(path.join(root, 'ecosystem.config.cjs'), '// nao tocar');
  fs.writeFileSync(path.join(resourcesDir, 'combos.txt'), '# === Combo A ===\nuserA:passA\n');
  fs.writeFileSync(path.join(resourcesDir, 'proxies.txt'), 'proxy-real\n');
  fs.writeFileSync(path.join(resourcesDir, 'AScan-Agent.apk'), 'apk-velho');
  fs.writeFileSync(path.join(resourcesDir, 'update.json'), '{"version":"2.1.2-native"}');
  process.env.MIN_VERSION = '2.1.0-native';
  process.env.LATEST_VERSION = '2.1.2-native';
  ({ server } = createApp({
    adminToken: ADMIN,
    dataDir,
    resourcesDir,
    deploy: { token: DEPLOY, installRoot: root, restart: false },
  }));
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
});

after(() => {
  server.close();
  fs.rmSync(root, { recursive: true, force: true });
  delete process.env.MIN_VERSION;
  delete process.env.LATEST_VERSION;
});

test('deploy: token errado ou ausente é recusado e nada muda', async () => {
  const pkg = buildPackage();
  assert.equal((await postDeploy(pkg, null)).status, 401);
  assert.equal((await postDeploy(pkg, 'token-errado-errado-errado')).status, 401);
  assert.equal(fs.readFileSync(path.join(resourcesDir, 'AScan-Agent.apk'), 'utf8'), 'apk-velho');
});

test('deploy: hash adulterado é recusado', async () => {
  const r = await postDeploy(buildPackage({ tamperApk: true }), DEPLOY);
  assert.equal(r.status, 400);
  assert.equal(fs.readFileSync(path.join(resourcesDir, 'AScan-Agent.apk'), 'utf8'), 'apk-velho');
});

test('deploy válido: troca código e APK, anuncia versão, preserva licenças/combos/token', async () => {
  // Licença criada antes do deploy tem que sobreviver.
  const created = await fetch(`${base}/api/admin/licenses`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', authorization: `Bearer ${ADMIN}` },
    body: JSON.stringify({ annotation: 'Sobrevive Deploy', validityDays: 30 }),
  });
  assert.equal(created.status, 201);

  const r = await postDeploy(buildPackage(), DEPLOY);
  assert.equal(r.status, 200, JSON.stringify(r.json));
  assert.equal(r.json.versionName, '2.2.0-native');
  assert.equal(r.json.serverUpdated, true);

  assert.match(fs.readFileSync(path.join(root, 'src/app.js'), 'utf8'), /codigo novo/);
  assert.equal(fs.readFileSync(path.join(resourcesDir, 'AScan-Agent.apk'), 'utf8'), 'apk-novo-fake');
  const update = JSON.parse(fs.readFileSync(path.join(resourcesDir, 'update.json'), 'utf8'));
  assert.equal(update.version, '2.2.0-native');
  // Preservados:
  assert.match(fs.readFileSync(path.join(resourcesDir, 'combos.txt'), 'utf8'), /Combo A/);
  assert.equal(fs.readFileSync(path.join(resourcesDir, 'proxies.txt'), 'utf8'), 'proxy-real\n');
  assert.equal(fs.readFileSync(path.join(root, 'ecosystem.config.cjs'), 'utf8'), '// nao tocar');
  const db = JSON.parse(fs.readFileSync(path.join(dataDir, 'db.json'), 'utf8'));
  assert.equal(db.licenses.length, 1);
  assert.equal(db.settings.latestVersion, '2.2.0-native');
  assert.equal(db.settings.minVersion, '2.1.0-native');
  // Backup + rollback + registro:
  assert.ok(fs.existsSync(path.join(dataDir, 'rollback.sh')));
  assert.ok(fs.existsSync(path.join(r.json.backupDir, 'app/AScan-Agent.apk')));
  assert.equal(
    fs.readFileSync(path.join(r.json.backupDir, 'app/AScan-Agent.apk'), 'utf8'), 'apk-velho');

  const version = await (await fetch(`${base}/api/app/version?version=2.1.2-native`)).json();
  assert.equal(version.latestVersion, '2.2.0-native');
  assert.equal(version.updateAvailable, true);

  const overview = await (await fetch(`${base}/api/admin/overview`, {
    headers: { authorization: `Bearer ${ADMIN}` },
  })).json();
  assert.equal(overview.lastDeploy.versionName, '2.2.0-native');
});

test('painel: token de deploy só com login admin', async () => {
  assert.equal((await fetch(`${base}/api/admin/deploy-token`)).status, 401);
  const ok = await fetch(`${base}/api/admin/deploy-token`, {
    headers: { authorization: `Bearer ${ADMIN}` },
  });
  assert.equal(ok.status, 200);
  const data = await ok.json();
  assert.equal(data.token, DEPLOY);
  assert.equal(data.secretName, 'ASCAN_DEPLOY_TOKEN');
});
