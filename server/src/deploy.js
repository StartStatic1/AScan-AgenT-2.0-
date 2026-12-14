'use strict';
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const zlib = require('node:zlib');
const { execFile, spawn } = require('node:child_process');

/**
 * Auto-deploy AScan (GitHub Actions -> POST /deploy), zero dependencies,
 * mesmo padrão provado no BotanDrive.
 *
 * Pacote (tar.gz, máx. 50 MB):
 *   manifest.json        {versionCode, versionName, commit, sha256, files}
 *                        sha256 = SHA-256 do app/AScan-Agent.apk;
 *                        files  = {caminho: sha256} de TODOS os arquivos.
 *   server/src|public|test/... + server/package.json   (código novo)
 *   app/AScan-Agent.apk  APK novo (mesma assinatura do instalado)
 *   app/update.json      {version, min_version, apk_url, sha256, message}
 *
 * Fluxo: Bearer próprio (timing-safe) -> staging seguro (traversal/links
 * recusados) -> hashes conferidos -> `node --test` no servidor em staging
 * (falhou = nada muda) -> backup do código + APK atuais -> troca src/
 * public/test/package.json preservando data/ (licenças, combos, proxies),
 * ecosystem.config.cjs e tokens -> publica APK/update.json em
 * data/resources -> atualiza settings (latest/min/mensagem) -> responde
 * 200 e reinicia o pm2 sozinho.
 *
 * Token: env DEPLOY_TOKEN ou data/deploy-token (gerado uma vez, 0600),
 * mostrado só no painel admin autenticado p/ colar no secret
 * ASCAN_DEPLOY_TOKEN do GitHub. Rollback: data/rollback.sh.
 */

const MAX_PACKAGE_BYTES = 50 * 1024 * 1024;
const MAX_EXTRACTED_BYTES = 200 * 1024 * 1024;
const MAX_FILES = 5000;
const ALLOWED_FILE = /^(manifest\.json|server\/(src|public|test)\/.+|server\/package\.json|app\/AScan-Agent\.apk|app\/update\.json)$/;

const sha256File = (file) => {
  const hash = crypto.createHash('sha256');
  const fd = fs.openSync(file, 'r');
  try {
    const buf = Buffer.alloc(1024 * 1024);
    let read;
    while ((read = fs.readSync(fd, buf, 0, buf.length, null)) > 0) {
      hash.update(buf.subarray(0, read));
    }
  } finally { fs.closeSync(fd); }
  return hash.digest('hex');
};

function timingSafeEqual(a, b) {
  const ba = Buffer.from(String(a || ''));
  const bb = Buffer.from(String(b || ''));
  return ba.length === bb.length && ba.length > 0 && crypto.timingSafeEqual(ba, bb);
}

/** Env token wins; else DATA_DIR/deploy-token generated once (0600). */
function loadDeployToken(dataDir, envToken) {
  if (envToken) return String(envToken);
  const file = path.join(dataDir, 'deploy-token');
  try {
    const existing = fs.readFileSync(file, 'utf8').trim();
    if (existing.length >= 24) return existing;
  } catch { /* generate below */ }
  const token = crypto.randomBytes(32).toString('base64url');
  fs.mkdirSync(dataDir, { recursive: true });
  fs.writeFileSync(file, `${token}\n`, { mode: 0o600 });
  try { fs.chmodSync(file, 0o600); } catch { /* best effort */ }
  return token;
}

/** Reject absolute paths, `..`, backslashes, NUL and empty segments. */
function safeRelPath(name) {
  let clean = String(name || '');
  while (clean.startsWith('./')) clean = clean.slice(2);
  if (clean === '' || clean === '.') return ''; // tar -C dir . root entry
  if (!clean || clean.startsWith('/') || clean.includes('\\') ||
      clean.includes('\0') || /^[a-zA-Z]:/.test(clean)) return null;
  const parts = clean.split('/');
  if (parts.some((p) => p === '..' || p === '')) {
    // A trailing slash (directory entry) leaves one empty tail segment.
    if (!(parts[parts.length - 1] === '' &&
          parts.slice(0, -1).every((p) => p && p !== '..'))) return null;
  }
  return parts.filter(Boolean).join('/');
}

const tarString = (buf, off, len) =>
  buf.subarray(off, off + len).toString('utf8').split('\0')[0];
function tarNumber(buf, off, len) {
  // GNU base-256 for large sizes, else octal ASCII.
  if (buf[off] & 0x80) {
    let value = buf[off] & 0x7f;
    for (let i = off + 1; i < off + len; i += 1) value = value * 256 + buf[i];
    return value;
  }
  const text = tarString(buf, off, len).trim();
  return text ? Number.parseInt(text, 8) : 0;
}

/**
 * Extract a .tar.gz buffer into destDir with no external deps.
 * Only regular files/directories under the allowed roots survive; links,
 * devices, fifos and traversal entries abort the whole package.
 * Returns the list of extracted relative file paths.
 */
function extractTarGz(buffer, destDir) {
  const tar = zlib.gunzipSync(buffer, { maxOutputLength: MAX_EXTRACTED_BYTES + 1024 * 1024 });
  const files = [];
  let total = 0;
  let paxPath = null;
  let gnuLongName = null;
  for (let off = 0; off + 512 <= tar.length;) {
    const header = tar.subarray(off, off + 512);
    if (header.every((b) => b === 0)) break; // end-of-archive blocks
    const size = tarNumber(header, 124, 12);
    if (!Number.isSafeInteger(size) || size < 0) throw new Error('bad_tar_entry');
    const type = String.fromCharCode(header[156] || 48);
    const dataStart = off + 512;
    const data = tar.subarray(dataStart, dataStart + size);
    if (data.length < size) throw new Error('truncated_tar');
    off = dataStart + Math.ceil(size / 512) * 512;

    if (type === 'x' || type === 'g') { // pax extended header
      if (type === 'x') {
        const text = data.toString('utf8');
        const match = /(?:^|\n)\d+ path=([^\n]*)/.exec(text) ||
          /path=([^\n]*)/.exec(text);
        paxPath = match ? match[1] : null;
      }
      continue;
    }
    if (type === 'L') { gnuLongName = data.toString('utf8').split('\0')[0]; continue; }
    if (type === 'K') throw new Error('links_not_allowed');

    const prefix = tarString(header, 345, 155);
    const rawName = paxPath || gnuLongName ||
      (prefix ? `${prefix}/${tarString(header, 0, 100)}` : tarString(header, 0, 100));
    paxPath = null;
    gnuLongName = null;
    const rel = safeRelPath(rawName);
    if (rel === '' && type === '5') continue; // "./" root directory entry
    if (!rel) throw new Error(`unsafe_path:${rawName.slice(0, 80)}`);
    if (type === '5') { // directory
      if (!/^(server|app)(\/.*)?$/.test(rel)) throw new Error(`path_not_allowed:${rel}`);
      fs.mkdirSync(path.join(destDir, rel), { recursive: true });
      continue;
    }
    if (type !== '0' && type !== '\0' && type !== '') {
      throw new Error(`entry_type_not_allowed:${type}:${rel}`);
    }
    if (!ALLOWED_FILE.test(rel)) throw new Error(`path_not_allowed:${rel}`);
    total += size;
    if (total > MAX_EXTRACTED_BYTES) throw new Error('extracted_too_large');
    if (files.length >= MAX_FILES) throw new Error('too_many_files');
    const dest = path.join(destDir, rel);
    // Belt and braces: the resolved path must stay inside staging.
    if (!dest.startsWith(path.resolve(destDir) + path.sep)) {
      throw new Error(`unsafe_path:${rel}`);
    }
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    fs.writeFileSync(dest, data);
    files.push(rel);
  }
  return files;
}

function validatePackage(stagingDir, files) {
  const need = ['manifest.json', 'app/AScan-Agent.apk', 'app/update.json'];
  const hasServer = files.some((f) => f.startsWith('server/'));
  if (hasServer) need.push('server/src/app.js', 'server/src/server.js', 'server/package.json');
  for (const rel of need) {
    if (!files.includes(rel)) throw new Error(`missing:${rel}`);
  }
  let manifest;
  let update;
  try {
    manifest = JSON.parse(fs.readFileSync(path.join(stagingDir, 'manifest.json'), 'utf8'));
    update = JSON.parse(fs.readFileSync(path.join(stagingDir, 'app/update.json'), 'utf8'));
  } catch { throw new Error('bad_json'); }
  const versionCode = Number(manifest.versionCode);
  if (!Number.isInteger(versionCode) || versionCode <= 0) throw new Error('bad_version_code');
  const versionName = String(manifest.versionName || '').trim();
  if (!/^\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?$/.test(versionName)) throw new Error('bad_version_name');
  if (String(update.version || '') !== versionName) throw new Error('version_mismatch');
  if (!/^\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?$/.test(String(update.min_version || ''))) {
    throw new Error('bad_min_version');
  }
  if (String(update.apk_url || '') !== '/api/app/resources/apk') throw new Error('bad_apk_url');
  const commit = String(manifest.commit || '').trim();
  if (!/^[A-Za-z0-9._-]{4,64}$/.test(commit)) throw new Error('bad_commit');
  const apkSha = sha256File(path.join(stagingDir, 'app/AScan-Agent.apk'));
  if (!/^[a-f0-9]{64}$/i.test(String(manifest.sha256 || '')) ||
      manifest.sha256.toLowerCase() !== apkSha ||
      String(update.sha256 || '').toLowerCase() !== apkSha) {
    throw new Error('apk_hash_mismatch');
  }
  if (!manifest.files || typeof manifest.files !== 'object') throw new Error('hashes_required');
  for (const [rel, expected] of Object.entries(manifest.files)) {
    const safe = safeRelPath(rel);
    if (!safe || !files.includes(safe)) throw new Error(`hash_unknown_file:${rel}`);
    if (sha256File(path.join(stagingDir, safe)) !== String(expected).toLowerCase()) {
      throw new Error(`hash_mismatch:${safe}`);
    }
  }
  for (const rel of files) {
    if (rel !== 'manifest.json' && !(rel in manifest.files)) {
      throw new Error(`hash_missing:${rel}`);
    }
  }
  return { manifest, update, versionCode, versionName, commit, apkSha, hasServer };
}

function runStagingTests(stagingDir) {
  return new Promise((resolve) => {
    if (!fs.existsSync(path.join(stagingDir, 'server', 'test'))) {
      return resolve({ ok: true, tail: 'sem testes no pacote' });
    }
    const env = { ...process.env };
    // Staging tests must never touch production data, tokens or settings.
    // MIN_VERSION/LATEST_VERSION do PM2 vazando pros testes já barraram um
    // deploy (ativação de teste recusada como versão antiga).
    for (const k of ['DATA_DIR', 'RESOURCES_DIR', 'DEPLOY_TOKEN', 'ADMIN_TOKEN',
      'NODE_TEST_CONTEXT', 'MIN_VERSION', 'LATEST_VERSION', 'UPDATE_MESSAGE',
      'TRUST_PROXY', 'ACTIVE_WINDOW_SEC', 'BRUTE_MAX_FAILURES', 'BRUTE_WINDOW_MS',
      'BRUTE_LOCK_MS', 'PORT', 'HOST', 'DEPLOY_RESTART']) delete env[k];
    env.ASCAN_DEPLOY_STAGING_TEST = '1';
    execFile(process.execPath, ['--test'], {
      cwd: path.join(stagingDir, 'server'),
      env,
      timeout: 240_000,
      maxBuffer: 16 * 1024 * 1024,
    }, (error, stdout, stderr) => {
      const tail = `${stdout || ''}\n${stderr || ''}`.trim().split('\n').slice(-30).join('\n');
      resolve({ ok: !error, tail });
    });
  });
}

const shellQuote = (value) => `'${String(value).replace(/'/g, `'\\''`)}'`;

function rollbackScript({ backupDir, installRoot, resourcesDir, pm2Name, restart }) {
  return `#!/usr/bin/env bash
# AScan rollback: restaura o backup anterior ao último auto-deploy.
# Licenças (db.json), combos, proxies e token NÃO são tocados.
set -euo pipefail
BACKUP=${shellQuote(backupDir)}
ROOT=${shellQuote(installRoot)}
RES=${shellQuote(resourcesDir)}
echo "Restaurando backup: $BACKUP"
for d in src public test; do
  if [ -d "$BACKUP/server/$d" ]; then
    rm -rf "$ROOT/.$d-rollback" "$ROOT/.$d-old"
    cp -a "$BACKUP/server/$d" "$ROOT/.$d-rollback"
    [ -d "$ROOT/$d" ] && mv "$ROOT/$d" "$ROOT/.$d-old"
    mv "$ROOT/.$d-rollback" "$ROOT/$d"
    rm -rf "$ROOT/.$d-old"
  fi
done
[ -f "$BACKUP/server/package.json" ] && cp -a "$BACKUP/server/package.json" "$ROOT/package.json"
[ -f "$BACKUP/app/AScan-Agent.apk" ] && cp -a "$BACKUP/app/AScan-Agent.apk" "$RES/AScan-Agent.apk"
[ -f "$BACKUP/app/update.json" ] && cp -a "$BACKUP/app/update.json" "$RES/update.json"
${restart ? `pm2 restart ${shellQuote(pm2Name)} || true` : 'echo "(restart desligado neste ambiente)"'}
echo "Rollback pronto. Confira: curl -s https://ascan.streamflixvip.online/healthz; echo"
echo "Se a versao anunciada ficar errada, ajuste no painel (Versao minima forçada)."
`;
}

/** Copy src -> sibling staging dir, then rename-swap over dest. */
function swapDir(srcDir, destDir, tag) {
  const parent = path.dirname(destDir);
  fs.mkdirSync(parent, { recursive: true });
  const incoming = path.join(parent, `.${path.basename(destDir)}-new-${tag}`);
  const outgoing = path.join(parent, `.${path.basename(destDir)}-old-${tag}`);
  fs.rmSync(incoming, { recursive: true, force: true });
  fs.rmSync(outgoing, { recursive: true, force: true });
  fs.cpSync(srcDir, incoming, { recursive: true });
  const hadDest = fs.existsSync(destDir);
  if (hadDest) fs.renameSync(destDir, outgoing);
  try {
    fs.renameSync(incoming, destDir);
  } catch (error) {
    if (hadDest) fs.renameSync(outgoing, destDir);
    throw error;
  }
  fs.rmSync(outgoing, { recursive: true, force: true });
}

function copyFileAtomic(src, dest) {
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  const tmp = `${dest}.tmp-${process.pid}-${crypto.randomBytes(3).toString('hex')}`;
  fs.copyFileSync(src, tmp);
  fs.renameSync(tmp, dest);
}

function pruneBackups(backupsDir, keep = 5) {
  try {
    const entries = fs.readdirSync(backupsDir)
      .filter((name) => /^\d{8}-\d{6}/.test(name)).sort();
    for (const name of entries.slice(0, Math.max(0, entries.length - keep))) {
      fs.rmSync(path.join(backupsDir, name), { recursive: true, force: true });
    }
  } catch { /* pruning never blocks a deploy */ }
}

/**
 * Create the deploy handler. Options (test-friendly): token, installRoot
 * (dir holding src/ public/ data/ ecosystem.config.cjs), resourcesDir,
 * restart (false disables pm2), pm2Name, maxPackageBytes, runTests,
 * onSettings({minVersion, latestVersion, updateMessage}), onEvent.
 */
function createDeployer({ dataDir, token, installRoot, resourcesDir,
  restart = true, pm2Name = 'ascan-licencas',
  maxPackageBytes = MAX_PACKAGE_BYTES, runTests = runStagingTests,
  onSettings = () => {}, onEvent = () => {} } = {}) {
  const deployToken = token || loadDeployToken(dataDir, process.env.DEPLOY_TOKEN);
  const root = installRoot || path.resolve(__dirname, '..');
  const resDir = resourcesDir || path.join(dataDir, 'resources');
  const restartEnabled = restart !== false && process.env.DEPLOY_RESTART !== '0';
  let inFlight = false;

  const lastDeploy = () => {
    try {
      return JSON.parse(fs.readFileSync(path.join(dataDir, 'deploy-last.json'), 'utf8'));
    } catch { return null; }
  };

  async function handle(req, res, json) {
    if (!timingSafeEqual(req.headers.authorization, `Bearer ${deployToken}`)) {
      onEvent('deploy_auth_failed', '');
      req.resume();
      return json(res, 401, { ok: false, error: 'unauthorized' });
    }
    if (inFlight) {
      req.resume();
      return json(res, 409, { ok: false, error: 'deploy_in_progress' });
    }
    const declared = Number(req.headers['content-length'] || 0);
    if (declared > maxPackageBytes) {
      req.resume();
      return json(res, 413, { ok: false, error: 'package_too_large', maxPackageBytes });
    }
    inFlight = true;
    const stamp = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14)
      .replace(/(\d{8})(\d{6})/, '$1-$2');
    const tag = `${stamp}-${crypto.randomBytes(3).toString('hex')}`;
    const workDir = path.join(dataDir, `.deploy-work-${tag}`);
    try {
      const chunks = [];
      let received = 0;
      let tooBig = false;
      const tarHash = crypto.createHash('sha256');
      await new Promise((resolve, reject) => {
        req.on('data', (chunk) => {
          received += chunk.length;
          if (received > maxPackageBytes) { tooBig = true; return; }
          tarHash.update(chunk);
          chunks.push(chunk);
        });
        req.on('end', resolve);
        req.on('error', reject);
      });
      if (tooBig) return json(res, 413, { ok: false, error: 'package_too_large', maxPackageBytes });
      if (received === 0) return json(res, 400, { ok: false, error: 'empty_package' });
      const expectedTarSha = String(req.headers['x-content-sha256'] || '').toLowerCase();
      if (expectedTarSha && expectedTarSha !== tarHash.digest('hex')) {
        onEvent('deploy_rejected', 'tarball_hash_mismatch');
        return json(res, 400, { ok: false, error: 'tarball_hash_mismatch' });
      }

      const stagingDir = path.join(workDir, 'staging');
      fs.mkdirSync(stagingDir, { recursive: true });
      let files;
      let info;
      try {
        files = extractTarGz(Buffer.concat(chunks), stagingDir);
        info = validatePackage(stagingDir, files);
      } catch (error) {
        onEvent('deploy_rejected', String(error.message).slice(0, 120));
        return json(res, 400, { ok: false, error: 'invalid_package', detail: error.message });
      }

      // Tests in staging: failure = nothing changes.
      if (info.hasServer) {
        const tests = await runTests(stagingDir);
        if (!tests.ok) {
          onEvent('deploy_tests_failed', `${info.versionName} ${info.commit.slice(0, 12)}`);
          return json(res, 422, {
            ok: false, error: 'tests_failed', versionName: info.versionName,
            commit: info.commit, output: tests.tail,
          });
        }
      }

      // Backup current server code + published APK/update (never licenses).
      const backupsDir = path.join(dataDir, 'deploy-backups');
      const backupDir = path.join(backupsDir, `${tag}-${info.commit.slice(0, 12)}`);
      fs.mkdirSync(path.join(backupDir, 'server'), { recursive: true });
      fs.mkdirSync(path.join(backupDir, 'app'), { recursive: true });
      for (const d of ['src', 'public', 'test']) {
        const cur = path.join(root, d);
        if (fs.existsSync(cur)) fs.cpSync(cur, path.join(backupDir, 'server', d), { recursive: true });
      }
      if (fs.existsSync(path.join(root, 'package.json'))) {
        fs.copyFileSync(path.join(root, 'package.json'), path.join(backupDir, 'server', 'package.json'));
      }
      for (const f of ['AScan-Agent.apk', 'update.json']) {
        const cur = path.join(resDir, f);
        if (fs.existsSync(cur)) fs.copyFileSync(cur, path.join(backupDir, 'app', f));
      }
      const script = rollbackScript({
        backupDir, installRoot: root, resourcesDir: resDir,
        pm2Name, restart: restartEnabled,
      });
      fs.writeFileSync(path.join(backupDir, 'rollback.sh'), script, { mode: 0o755 });
      fs.writeFileSync(path.join(backupDir, 'meta.json'), JSON.stringify({
        backedUpAt: new Date().toISOString(),
        beforeVersionName: info.versionName, commit: info.commit,
      }, null, 2));

      // Swap code (data/, ecosystem.config.cjs and tokens untouched),
      // publish APK + update.json, announce the version in settings.
      try {
        if (info.hasServer) {
          for (const d of ['src', 'public', 'test']) {
            const incoming = path.join(stagingDir, 'server', d);
            if (fs.existsSync(incoming)) swapDir(incoming, path.join(root, d), tag);
          }
          copyFileAtomic(path.join(stagingDir, 'server', 'package.json'),
            path.join(root, 'package.json'));
        }
        copyFileAtomic(path.join(stagingDir, 'app', 'AScan-Agent.apk'),
          path.join(resDir, 'AScan-Agent.apk'));
        copyFileAtomic(path.join(stagingDir, 'app', 'update.json'),
          path.join(resDir, 'update.json'));
        onSettings({
          minVersion: String(info.update.min_version),
          latestVersion: info.versionName,
          updateMessage: String(info.update.message || '').slice(0, 300),
        });
      } catch (error) {
        try {
          for (const d of ['src', 'public', 'test']) {
            const bak = path.join(backupDir, 'server', d);
            if (fs.existsSync(bak)) swapDir(bak, path.join(root, d), `${tag}-rb`);
          }
          for (const f of ['AScan-Agent.apk', 'update.json']) {
            const bak = path.join(backupDir, 'app', f);
            if (fs.existsSync(bak)) copyFileAtomic(bak, path.join(resDir, f));
          }
        } catch { /* original error is the one to report */ }
        onEvent('deploy_swap_failed', String(error.message).slice(0, 120));
        return json(res, 500, { ok: false, error: 'swap_failed', detail: error.message, backupDir });
      }

      const record = {
        ok: true,
        versionCode: info.versionCode,
        versionName: info.versionName,
        commit: info.commit,
        apkSha256: info.apkSha,
        serverUpdated: info.hasServer,
        deployedAt: new Date().toISOString(),
        backupDir,
        restarting: restartEnabled,
      };
      fs.writeFileSync(path.join(dataDir, 'deploy-last.json'),
        JSON.stringify(record, null, 2));
      fs.writeFileSync(path.join(dataDir, 'rollback.sh'), script, { mode: 0o755 });
      pruneBackups(backupsDir);
      onEvent('deploy_ok', `${info.versionName} ${info.commit.slice(0, 12)}`);

      json(res, 200, record);
      if (restartEnabled) {
        const timer = setTimeout(() => {
          try {
            const child = spawn('pm2', ['restart', pm2Name], {
              detached: true, stdio: 'ignore',
            });
            child.unref();
          } catch { /* fall through to exit below */ }
          setTimeout(() => process.exit(0), 1500).unref();
        }, 400);
        timer.unref();
      }
      return undefined;
    } catch (error) {
      console.error('deploy failed', error);
      if (!res.headersSent) return json(res, 500, { ok: false, error: 'deploy_failed' });
      return undefined;
    } finally {
      inFlight = false;
      fs.rmSync(workDir, { recursive: true, force: true });
    }
  }

  return { handle, token: deployToken, lastDeploy, installRoot: root };
}

module.exports = {
  createDeployer, loadDeployToken, extractTarGz, validatePackage,
  MAX_PACKAGE_BYTES,
};
