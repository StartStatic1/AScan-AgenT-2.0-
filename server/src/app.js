'use strict';
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { Store } = require('./store');
const { createDeployer } = require('./deploy');

// ---------------------------------------------------------------------------
// AScan AgenT — servidor de licenças + painel (blindagem).
// Node puro, sem dependências. Regras centrais:
//  - código de ativação guardado só como hash SHA-256 (texto puro só aparece
//    uma vez, na resposta de criação);
//  - aparelho amarrado ao código (padrão 1); trocar de aparelho = liberar
//    no painel;
//  - validade (7/30/90/365 dias ou vitalício) começa na 1ª ativação;
//  - combos/proxies/update só com licença ativa (o APK em si é público
//    em /baixar: sem código de ativação o app não libera nada);
//  - versão abaixo da mínima é recusada (atualização forçada);
//  - telemetria do heartbeat guarda só o HOST do servidor alvo, nunca
//    credenciais/URL completa.
// ---------------------------------------------------------------------------

const VALIDITY_DAYS = [7, 30, 90, 365];
const CODE_ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789'; // sem 0/O/1/I/L
const MAX_EVENTS = 2000;
const RESOURCE_FILES = {
  combos: { file: 'combos.txt', type: 'text/plain; charset=utf-8' },
  proxies: { file: 'proxies.txt', type: 'text/plain; charset=utf-8' },
  update: { file: 'update.json', type: 'application/json; charset=utf-8' },
  apk: { file: 'AScan-Agent.apk', type: 'application/vnd.android.package-archive' },
};

const sha256 = (s) => crypto.createHash('sha256').update(String(s)).digest('hex');
const nowIso = (ms) => new Date(ms).toISOString();

function normalizeCode(code) {
  return String(code || '').toUpperCase().replace(/[^A-Z0-9]/g, '');
}

function generateCode() {
  const bytes = crypto.randomBytes(16);
  let raw = '';
  for (const b of bytes) raw += CODE_ALPHABET[b % CODE_ALPHABET.length];
  const groups = raw.match(/.{4}/g).join('-');
  return `ASCAN-${groups}`;
}

// "2.0.31-native" -> [2,0,31]; compara só a parte numérica.
function versionParts(v) {
  const m = String(v || '').match(/\d+(?:\.\d+)*/);
  return m ? m[0].split('.').map(Number) : [0];
}
function compareVersions(a, b) {
  const pa = versionParts(a);
  const pb = versionParts(b);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0);
    if (d !== 0) return d < 0 ? -1 : 1;
  }
  return 0;
}

// Extrai SÓ o host (com porta, se houver) de qualquer coisa que o app mande:
// "http://user:pass@host:8080/path?x=1" -> "host:8080". Credencial nunca é
// guardada. Retorna null se não parecer um host válido.
function sanitizeTargetHost(input) {
  if (typeof input !== 'string' || !input.trim()) return null;
  let s = input.trim().slice(0, 512);
  s = s.replace(/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//, ''); // esquema
  if (s.includes('@')) s = s.slice(s.lastIndexOf('@') + 1); // userinfo
  s = s.split(/[/?#]/)[0]; // path/query/fragmento
  s = s.toLowerCase();
  if (!/^[a-z0-9.-]+(:\d{1,5})?$/.test(s)) return null;
  if (s.startsWith('.') || s.startsWith('-') || s.includes('..')) return null;
  return s.slice(0, 253);
}

function clampInt(v, max) {
  const n = Math.floor(Number(v));
  if (!Number.isFinite(n) || n < 0) return 0;
  return Math.min(n, max);
}

function cleanText(v, max) {
  return typeof v === 'string' ? v.trim().slice(0, max) : '';
}

function createApp(options = {}) {
  const config = {
    adminToken: options.adminToken || process.env.ADMIN_TOKEN || '',
    dataDir: options.dataDir || process.env.DATA_DIR || path.join(__dirname, '..', 'data'),
    resourcesDir:
      options.resourcesDir || process.env.RESOURCES_DIR || path.join(__dirname, '..', 'data', 'resources'),
    trustProxy: options.trustProxy ?? process.env.TRUST_PROXY === '1',
    activeWindowSec: options.activeWindowSec ?? Number(process.env.ACTIVE_WINDOW_SEC || 90),
    bruteMaxFailures: options.bruteMaxFailures ?? Number(process.env.BRUTE_MAX_FAILURES || 5),
    bruteWindowMs: options.bruteWindowMs ?? Number(process.env.BRUTE_WINDOW_MS || 15 * 60 * 1000),
    bruteLockMs: options.bruteLockMs ?? Number(process.env.BRUTE_LOCK_MS || 15 * 60 * 1000),
    now: options.now || (() => Date.now()),
  };
  if (!config.adminToken || config.adminToken.length < 16) {
    throw new Error('ADMIN_TOKEN ausente ou curto demais (mínimo 16 caracteres). Defina no ambiente.');
  }

  const store = new Store(path.join(config.dataDir, 'db.json'), {
    licenses: [],
    events: [],
    settings: {
      minVersion: process.env.MIN_VERSION || '0.0.0',
      latestVersion: process.env.LATEST_VERSION || '',
      updateMessage: process.env.UPDATE_MESSAGE || '',
    },
  });
  const state = store.state;

  // Auto-deploy (POST /deploy): token próprio, nunca o do painel. O deploy
  // troca o código + APK e anuncia a versão nas settings via onSettings,
  // sem tocar em licenças/combos/proxies. Ver src/deploy.js.
  const deployer = createDeployer({
    dataDir: config.dataDir,
    resourcesDir: config.resourcesDir,
    ...(options.deploy || {}),
    onSettings: ({ minVersion, latestVersion, updateMessage }) => {
      if (minVersion) state.settings.minVersion = minVersion;
      if (latestVersion) state.settings.latestVersion = latestVersion;
      state.settings.updateMessage = updateMessage || '';
      logEvent('deploy_settings', 'info',
        `Auto-deploy anunciou versão ${latestVersion} (mínima ${minVersion})`, {});
      store.save();
    },
    onEvent: (type, detail) => {
      if (type === 'deploy_ok') {
        logEvent('deploy_ok', 'info', `Auto-deploy concluído: ${detail}`, {});
        store.save();
      } else if (type !== 'deploy_auth_failed') {
        logEvent(type, 'alert', `Auto-deploy recusado/falhou: ${detail}`, {});
        store.save();
      }
    },
  });

  // Anti força-bruta em memória: chave -> { failures: [ts], lockedUntil }
  const brute = new Map();

  function bruteCheck(key) {
    const entry = brute.get(key);
    if (entry && entry.lockedUntil > config.now()) {
      return Math.ceil((entry.lockedUntil - config.now()) / 1000);
    }
    return 0;
  }
  function bruteFail(key) {
    const t = config.now();
    const entry = brute.get(key) || { failures: [], lockedUntil: 0 };
    entry.failures = entry.failures.filter((ts) => t - ts < config.bruteWindowMs);
    entry.failures.push(t);
    let locked = false;
    if (entry.failures.length >= config.bruteMaxFailures) {
      entry.lockedUntil = t + config.bruteLockMs;
      entry.failures = [];
      locked = true;
    }
    brute.set(key, entry);
    return locked;
  }
  function bruteReset(key) {
    brute.delete(key);
  }

  function logEvent(type, severity, detail, ctx = {}) {
    state.events.push({
      id: crypto.randomUUID(),
      at: nowIso(config.now()),
      type,
      severity, // 'info' | 'alert'
      detail: String(detail || '').slice(0, 300),
      licenseId: ctx.licenseId || null,
      annotation: ctx.annotation || null,
      ip: ctx.ip || null,
      deviceName: ctx.deviceName || null,
    });
    if (state.events.length > MAX_EVENTS) {
      state.events.splice(0, state.events.length - MAX_EVENTS);
    }
  }

  function clientIp(req) {
    let ip = req.socket.remoteAddress || '';
    if (config.trustProxy && req.headers['x-forwarded-for']) {
      ip = String(req.headers['x-forwarded-for']).split(',')[0].trim();
    }
    return ip.replace(/^::ffff:/, '');
  }

  function licenseStatus(lic) {
    if (lic.revoked) return 'revoked';
    if (lic.expiresAt && config.now() > Date.parse(lic.expiresAt)) return 'expired';
    if (!lic.activatedAt) return 'pending';
    return 'active';
  }

  function publicLicense(lic) {
    const status = licenseStatus(lic);
    return {
      id: lic.id,
      annotation: lic.annotation,
      codeHint: lic.codeHint,
      validityDays: lic.validityDays, // null = vitalício
      maxDevices: lic.maxDevices,
      status,
      createdAt: lic.createdAt,
      activatedAt: lic.activatedAt,
      expiresAt: lic.expiresAt,
      daysLeft:
        lic.expiresAt && status !== 'revoked'
          ? Math.max(0, Math.ceil((Date.parse(lic.expiresAt) - config.now()) / 86400000))
          : null,
      devices: lic.devices.map((d) => ({
        deviceKey: d.deviceIdHash.slice(0, 12),
        deviceName: d.deviceName,
        appVersion: d.appVersion,
        firstSeenAt: d.firstSeenAt,
        lastSeenAt: d.lastSeenAt,
        lastIp: d.lastIp,
        scanCount: d.scanCount,
        telemetry: d.telemetry,
      })),
    };
  }

  function findBySession(token) {
    if (!token) return null;
    const hash = sha256(token);
    for (const lic of state.licenses) {
      const device = lic.devices.find((d) => d.sessionTokenHash === hash);
      if (device) return { lic, device };
    }
    return null;
  }

  function bearer(req) {
    const h = req.headers.authorization || '';
    return h.startsWith('Bearer ') ? h.slice(7).trim() : '';
  }

  function isAdmin(req) {
    const given = bearer(req) || req.headers['x-admin-token'] || '';
    if (!given) return false;
    return crypto.timingSafeEqual(
      Buffer.from(sha256(given)),
      Buffer.from(sha256(config.adminToken)),
    );
  }

  // Confere sessão do app + licença utilizável. Retorna {lic, device} ou
  // {error: [status, codigo, mensagem]}.
  function requireSession(req, body, ip) {
    const found = findBySession(bearer(req));
    if (!found) return { error: [401, 'invalid_session', 'Sessão inválida. Ative o código novamente.'] };
    const { lic, device } = found;
    if (body && body.deviceId && sha256(body.deviceId) !== device.deviceIdHash) {
      logEvent('device_mismatch', 'alert', 'Sessão usada com aparelho diferente do ativado', {
        licenseId: lic.id, annotation: lic.annotation, ip, deviceName: device.deviceName,
      });
      store.save();
      return { error: [403, 'device_mismatch', 'Aparelho diferente do ativado.'] };
    }
    const status = licenseStatus(lic);
    if (status === 'revoked') {
      logEvent('revoked_access', 'alert', 'Aparelho tentou usar licença revogada', {
        licenseId: lic.id, annotation: lic.annotation, ip, deviceName: device.deviceName,
      });
      store.save();
      return { error: [403, 'license_revoked', 'Licença revogada. Fale com o suporte.'] };
    }
    if (status === 'expired') {
      logEvent('expired_access', 'info', 'Aparelho tentou usar licença vencida', {
        licenseId: lic.id, annotation: lic.annotation, ip, deviceName: device.deviceName,
      });
      store.save();
      return { error: [403, 'license_expired', 'Licença vencida. Renove para continuar.'] };
    }
    const appVersion = cleanText((body && body.appVersion) || req.headers['x-app-version'], 40);
    if (appVersion && compareVersions(appVersion, state.settings.minVersion) < 0) {
      return { error: [426, 'upgrade_required', 'Atualize o app para continuar.'] };
    }
    return { lic, device };
  }

  function touchDevice(device, req, body) {
    const ip = clientIp(req);
    device.lastSeenAt = nowIso(config.now());
    device.lastIp = ip;
    const name = cleanText(body && body.deviceName, 80);
    if (name) device.deviceName = name;
    const version = cleanText(body && body.appVersion, 40);
    if (version) device.appVersion = version;
    return ip;
  }

  function applyTelemetry(lic, device, body, ip) {
    const t = (body && body.telemetry) || body || {};
    const prev = device.telemetry || {};
    const scanning = Boolean(t.scanning);
    device.telemetry = {
      scanning,
      targetHost: sanitizeTargetHost(t.targetHost) ?? (scanning ? prev.targetHost || null : null),
      tested: clampInt(t.tested, 10_000_000),
      hits: clampInt(t.hits, 1_000_000),
      scanSeconds: clampInt(t.scanSeconds, 7 * 24 * 3600),
      updatedAt: nowIso(config.now()),
    };
    if (scanning && !prev.scanning) {
      device.scanCount = (device.scanCount || 0) + 1;
      logEvent('scan_started', 'info',
        `Escaneamento iniciado${device.telemetry.targetHost ? ` em ${device.telemetry.targetHost}` : ''}`,
        { licenseId: lic.id, annotation: lic.annotation, ip, deviceName: device.deviceName });
    } else if (!scanning && prev.scanning) {
      logEvent('scan_stopped', 'info',
        `Escaneamento parado: ${device.telemetry.tested} testados, ${device.telemetry.hits} hits, ${device.telemetry.scanSeconds}s`,
        { licenseId: lic.id, annotation: lic.annotation, ip, deviceName: device.deviceName });
    }
  }

  // ---- respostas -----------------------------------------------------------
  function sendJson(res, status, obj) {
    const body = JSON.stringify(obj);
    res.writeHead(status, {
      'content-type': 'application/json; charset=utf-8',
      'cache-control': 'no-store',
      'x-content-type-options': 'nosniff',
    });
    res.end(body);
  }
  const fail = (res, status, code, message) => {
    // 426 (abaixo da minima): inclui min/latest/mensagem pro app antigo
    // montar a tela de atualizacao obrigatoria e conseguir baixar o APK
    // novo (sem isso o updateInfo vinha vazio e o botao nao fazia nada).
    if (status === 426) {
      return sendJson(res, status, {
        ok: false, error: code, message,
        minVersion: state.settings.minVersion,
        latestVersion: state.settings.latestVersion,
        updateMessage: state.settings.updateMessage || message,
        forceUpdate: true,
      });
    }
    return sendJson(res, status, { ok: false, error: code, message });
  };

  function readBody(req) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      let size = 0;
      req.on('data', (c) => {
        size += c.length;
        if (size > 64 * 1024) {
          reject(Object.assign(new Error('body too large'), { status: 413 }));
          req.destroy();
          return;
        }
        chunks.push(c);
      });
      req.on('end', () => {
        if (!chunks.length) return resolve({});
        try {
          resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
        } catch {
          reject(Object.assign(new Error('invalid json'), { status: 400 }));
        }
      });
      req.on('error', reject);
    });
  }

  // ---- rotas do app --------------------------------------------------------
  function handleActivate(req, res, body) {
    const ip = clientIp(req);
    const lockKey = `activate:${ip}`;
    const lockedFor = bruteCheck(lockKey);
    if (lockedFor > 0) {
      return fail(res, 429, 'too_many_attempts', `Muitas tentativas. Tente de novo em ${lockedFor}s.`);
    }
    const code = normalizeCode(body.code);
    const deviceId = cleanText(body.deviceId, 128);
    const deviceName = cleanText(body.deviceName, 80) || 'Aparelho sem nome';
    const appVersion = cleanText(body.appVersion, 40);
    if (code.length < 12 || !deviceId) {
      return fail(res, 400, 'invalid_request', 'Informe o código e o aparelho.');
    }
    if (appVersion && compareVersions(appVersion, state.settings.minVersion) < 0) {
      logEvent('version_blocked', 'alert', `Ativação recusada: versão ${appVersion} abaixo da mínima ${state.settings.minVersion}`, { ip, deviceName });
      store.save();
      return fail(res, 426, 'upgrade_required', 'Atualize o app para ativar.');
    }
    const lic = state.licenses.find((l) => l.codeHash === sha256(code));
    if (!lic) {
      const locked = bruteFail(lockKey);
      logEvent('activate_failed', locked ? 'alert' : 'info',
        locked ? 'IP bloqueado por tentativas erradas de ativação' : 'Código de ativação inválido',
        { ip, deviceName });
      store.save();
      return fail(res, 401, 'invalid_code', 'Código inválido. Confira e tente de novo.');
    }
    const status = licenseStatus(lic);
    if (status === 'revoked') {
      logEvent('revoked_access', 'alert', 'Tentativa de ativar código revogado', {
        licenseId: lic.id, annotation: lic.annotation, ip, deviceName,
      });
      store.save();
      return fail(res, 403, 'license_revoked', 'Este código foi revogado. Fale com o suporte.');
    }
    if (status === 'expired') {
      return fail(res, 403, 'license_expired', 'Este código venceu. Renove para continuar.');
    }
    const deviceIdHash = sha256(deviceId);
    let device = lic.devices.find((d) => d.deviceIdHash === deviceIdHash);
    if (!device) {
      if (lic.devices.length >= lic.maxDevices) {
        logEvent('device_limit', 'alert',
          `Código já ativo em ${lic.devices.length} aparelho(s); novo aparelho recusado`,
          { licenseId: lic.id, annotation: lic.annotation, ip, deviceName });
        store.save();
        return fail(res, 409, 'device_limit',
          'Este código já está ativo em outro aparelho. Peça a liberação para trocar de aparelho.');
      }
      device = {
        deviceIdHash,
        deviceName,
        appVersion,
        firstSeenAt: nowIso(config.now()),
        lastSeenAt: nowIso(config.now()),
        lastIp: ip,
        sessionTokenHash: '',
        scanCount: 0,
        telemetry: null,
      };
      lic.devices.push(device);
    }
    if (!lic.activatedAt) {
      lic.activatedAt = nowIso(config.now());
      lic.expiresAt = lic.validityDays
        ? nowIso(config.now() + lic.validityDays * 86400000)
        : null;
    }
    const sessionToken = crypto.randomBytes(32).toString('hex');
    device.sessionTokenHash = sha256(sessionToken);
    device.deviceName = deviceName;
    device.appVersion = appVersion || device.appVersion;
    device.lastSeenAt = nowIso(config.now());
    device.lastIp = ip;
    bruteReset(lockKey);
    logEvent('activated', 'info', `Ativado em ${deviceName}`, {
      licenseId: lic.id, annotation: lic.annotation, ip, deviceName,
    });
    store.save();
    return sendJson(res, 200, {
      ok: true,
      sessionToken,
      license: {
        annotation: lic.annotation,
        validityDays: lic.validityDays,
        maxDevices: lic.maxDevices,
        activatedAt: lic.activatedAt,
        expiresAt: lic.expiresAt,
      },
      minVersion: state.settings.minVersion,
      serverTime: nowIso(config.now()),
    });
  }

  function handleRevalidate(req, res, body, isHeartbeat) {
    const ip = clientIp(req);
    const result = requireSession(req, body, ip);
    if (result.error) return fail(res, ...result.error);
    const { lic, device } = result;
    touchDevice(device, req, body);
    if (isHeartbeat) applyTelemetry(lic, device, body, ip);
    store.save();
    const pub = publicLicense(lic);
    return sendJson(res, 200, {
      ok: true,
      status: pub.status,
      annotation: lic.annotation,
      expiresAt: lic.expiresAt,
      daysLeft: pub.daysLeft,
      minVersion: state.settings.minVersion,
      latestVersion: state.settings.latestVersion,
      serverTime: nowIso(config.now()),
    });
  }

  // Índice de seções do combos.txt (cache por mtime+tamanho): listar os
  // combos NÃO pode baixar o arquivo inteiro (~45 MB) no celular.
  let comboIndexCache = null;
  function comboSections() {
    const file = path.join(config.resourcesDir, 'combos.txt');
    const stat = fs.statSync(file);
    const key = `${stat.mtimeMs}:${stat.size}`;
    if (comboIndexCache && comboIndexCache.key === key) return comboIndexCache.sections;
    const text = fs.readFileSync(file, 'utf8');
    const sections = [];
    let current = { name: 'Combos online', lines: 0, bytes: 0, start: 0 };
    let offset = 0;
    for (const line of text.split('\n')) {
      const m = line.trim().match(/^#\s*=+\s*(.+?)\s*=+\s*$/);
      if (m) {
        current.bytes = offset - current.start;
        sections.push(current);
        current = { name: m[1].trim(), lines: 0, bytes: 0, start: offset + line.length + 1 };
      } else if (line.trim() && !line.trim().startsWith('#')) {
        current.lines++;
      }
      offset += line.length + 1;
    }
    current.bytes = text.length - current.start;
    sections.push(current);
    const usable = sections.filter((x) => x.lines > 0);
    comboIndexCache = { key, sections: usable, text };
    return usable;
  }

  function handleResource(req, res, name, url) {
    const ip = clientIp(req);
    const spec = RESOURCE_FILES[name];
    if (!spec) return fail(res, 404, 'not_found', 'Recurso não encontrado.');
    const result = requireSession(req, {}, ip);
    if (result.error) return fail(res, ...result.error);
    if (name === 'combos') {
      let sections;
      try { sections = comboSections(); } catch {
        return fail(res, 404, 'resource_missing', 'Recurso ainda não publicado no servidor.');
      }
      touchDevice(result.device, req, {});
      store.save();
      if (url && url.pathname.endsWith('/combos/list')) {
        return sendJson(res, 200, {
          ok: true,
          combos: sections.map(({ name: n, lines, bytes }) => ({ name: n, lines, bytes })),
        });
      }
      const wanted = url ? url.searchParams.get('name') : null;
      if (wanted) {
        const sec = sections.find((x) => x.name === wanted);
        if (!sec) return fail(res, 404, 'combo_not_found', 'Combo não encontrado.');
        logEvent('resource_download', 'info', `Combo baixado: ${sec.name}`, {
          licenseId: result.lic.id, annotation: result.lic.annotation, ip,
          deviceName: result.device.deviceName,
        });
        store.save();
        res.writeHead(200, {
          'content-type': spec.type,
          'cache-control': 'no-store',
          'x-content-type-options': 'nosniff',
        });
        return res.end(comboIndexCache.text.slice(sec.start, sec.start + sec.bytes));
      }
      // Sem ?name=: arquivo inteiro (compatibilidade com app antigo).
    }
    const file = path.join(config.resourcesDir, spec.file);
    let content;
    try {
      content = fs.readFileSync(file);
    } catch {
      return fail(res, 404, 'resource_missing', 'Recurso ainda não publicado no servidor.');
    }
    touchDevice(result.device, req, {});
    logEvent('resource_download', 'info', `Recurso baixado: ${name}`, {
      licenseId: result.lic.id, annotation: result.lic.annotation, ip,
      deviceName: result.device.deviceName,
    });
    store.save();
    res.writeHead(200, {
      'content-type': spec.type,
      'cache-control': 'no-store',
      'x-content-type-options': 'nosniff',
    });
    return res.end(content);
  }

  // ---- rotas admin ---------------------------------------------------------
  function handleOverview(req, res) {
    const cutoff = config.now() - config.activeWindowSec * 1000;
    const licenses = state.licenses.map(publicLicense);
    const activeNow = [];
    for (const lic of licenses) {
      if (lic.status !== 'active') continue;
      for (const d of lic.devices) {
        if (Date.parse(d.lastSeenAt) >= cutoff) {
          activeNow.push({
            licenseId: lic.id,
            annotation: lic.annotation,
            codeHint: lic.codeHint,
            expiresAt: lic.expiresAt,
            deviceName: d.deviceName,
            appVersion: d.appVersion,
            ip: d.lastIp,
            lastSeenAt: d.lastSeenAt,
            scanCount: d.scanCount,
            telemetry: d.telemetry,
          });
        }
      }
    }
    const events = [...state.events].reverse().slice(0, 200);
    return sendJson(res, 200, {
      ok: true,
      serverTime: nowIso(config.now()),
      activeWindowSec: config.activeWindowSec,
      settings: state.settings,
      lastDeploy: deployer.lastDeploy(),
      stats: {
        totalLicenses: licenses.length,
        activeLicenses: licenses.filter((l) => l.status === 'active').length,
        pendingLicenses: licenses.filter((l) => l.status === 'pending').length,
        revokedLicenses: licenses.filter((l) => l.status === 'revoked').length,
        expiredLicenses: licenses.filter((l) => l.status === 'expired').length,
        activeNow: activeNow.length,
        scanningNow: activeNow.filter((a) => a.telemetry && a.telemetry.scanning).length,
      },
      activeNow,
      licenses,
      alerts: events.filter((e) => e.severity === 'alert').slice(0, 50),
      events,
    });
  }

  function handleCreateLicense(req, res, body) {
    const annotation = cleanText(body.annotation, 120);
    if (!annotation) return fail(res, 400, 'invalid_request', 'Informe a anotação (nome da pessoa).');
    let validityDays = body.validityDays;
    if (validityDays === 'lifetime' || validityDays === null || validityDays === 0) {
      validityDays = null;
    } else {
      validityDays = Number(validityDays);
      if (!VALIDITY_DAYS.includes(validityDays)) {
        return fail(res, 400, 'invalid_validity', 'Validade deve ser 7, 30, 90, 365 dias ou vitalício.');
      }
    }
    const maxDevices = body.maxDevices === undefined ? 1 : clampInt(body.maxDevices, 10);
    if (maxDevices < 1) return fail(res, 400, 'invalid_request', 'Aparelhos deve ser pelo menos 1.');
    const code = generateCode();
    const lic = {
      id: crypto.randomUUID(),
      annotation,
      codeHash: sha256(normalizeCode(code)),
      codeHint: normalizeCode(code).slice(-4),
      validityDays,
      maxDevices,
      revoked: false,
      createdAt: nowIso(config.now()),
      activatedAt: null,
      expiresAt: null,
      devices: [],
    };
    state.licenses.push(lic);
    logEvent('license_created', 'info',
      `Código criado (${validityDays ? `${validityDays} dias` : 'vitalício'}, ${maxDevices} aparelho(s))`,
      { licenseId: lic.id, annotation, ip: clientIp(req) });
    store.save();
    // Texto puro do código sai SÓ aqui, uma única vez.
    return sendJson(res, 201, { ok: true, code, license: publicLicense(lic) });
  }

  function handleLicenseAction(req, res, id, action, body) {
    const lic = state.licenses.find((l) => l.id === id);
    if (!lic) return fail(res, 404, 'not_found', 'Licença não encontrada.');
    const ip = clientIp(req);
    const ctx = { licenseId: lic.id, annotation: lic.annotation, ip };
    if (action === 'revoke') {
      lic.revoked = true;
      logEvent('license_revoked', 'info', 'Licença revogada no painel', ctx);
    } else if (action === 'unrevoke') {
      lic.revoked = false;
      logEvent('license_unrevoked', 'info', 'Licença liberada (desrevogada) no painel', ctx);
    } else if (action === 'release-devices') {
      const key = cleanText(body.deviceKey, 64);
      const before = lic.devices.length;
      lic.devices = key
        ? lic.devices.filter((d) => !d.deviceIdHash.startsWith(key))
        : [];
      logEvent('devices_released', 'info',
        `Aparelho(s) liberado(s) para troca: ${before - lic.devices.length}`, ctx);
    } else if (action === 'delete') {
      state.licenses = state.licenses.filter((l) => l.id !== id);
      logEvent('license_deleted', 'info', 'Licença apagada no painel', ctx);
      store.save();
      return sendJson(res, 200, { ok: true, deleted: true });
    } else {
      return fail(res, 404, 'not_found', 'Ação desconhecida.');
    }
    store.save();
    return sendJson(res, 200, { ok: true, license: publicLicense(lic) });
  }

  function handleSettings(req, res, body) {
    const minVersion = cleanText(body.minVersion, 40);
    const latestVersion = cleanText(body.latestVersion, 40);
    const updateMessage = cleanText(body.updateMessage, 300);
    if (minVersion) state.settings.minVersion = minVersion;
    if (latestVersion) state.settings.latestVersion = latestVersion;
    state.settings.updateMessage = updateMessage;
    logEvent('settings_updated', 'info',
      `Versão mínima: ${state.settings.minVersion}; última: ${state.settings.latestVersion || '-'}`,
      { ip: clientIp(req) });
    store.save();
    return sendJson(res, 200, { ok: true, settings: state.settings });
  }

  // ---- servidor ------------------------------------------------------------
  const panelFile = path.join(__dirname, '..', 'public', 'admin.html');
  const publicFile = path.join(__dirname, '..', 'public', 'index.html'); // ascan-monetag-meta-v1

  const server = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url, 'http://localhost');
      const pathname = url.pathname;
      const method = req.method;

      if (method === 'GET' && pathname === '/healthz') {
        return sendJson(res, 200, { ok: true });
      }
      if (method === 'POST' && pathname === '/deploy') {
        const ip = clientIp(req);
        const lockKey = `deploy:${ip}`;
        const lockedFor = bruteCheck(lockKey);
        if (lockedFor > 0) {
          req.resume();
          return fail(res, 429, 'too_many_attempts', `Muitas tentativas. Tente de novo em ${lockedFor}s.`);
        }
        const before = deployer.token;
        const authOk = (req.headers.authorization || '') === `Bearer ${before}`;
        if (!authOk) {
          const locked = bruteFail(lockKey);
          logEvent('deploy_auth_failed', locked ? 'alert' : 'info',
            locked ? 'IP bloqueado por tentativas erradas de deploy' : 'Token de deploy inválido',
            { ip });
          store.save();
        } else {
          bruteReset(lockKey);
        }
        return deployer.handle(req, res, sendJson);
      }
      if ((method === 'GET' || method === 'HEAD') && (pathname === '/' || pathname === '/admin')) {
        // Raiz = pagina publica (verificacao Monetag); painel so em /admin.
        const html = fs.readFileSync(pathname === '/' ? publicFile : panelFile);
        res.writeHead(200, {
          'content-type': 'text/html; charset=utf-8',
          'cache-control': 'no-store',
          'x-content-type-options': 'nosniff',
          'x-frame-options': 'DENY',
          'referrer-policy': 'no-referrer',
        });
        return res.end(method === 'HEAD' ? undefined : html);
      }
      if ((method === 'GET' || method === 'HEAD') && (pathname === '/ads/banner' || pathname === '/ads/social')) {
        // Banner Adsterra 320x50 exibido no app (todos os ativados).
        // A tag fica no servidor: troca sem precisar de APK novo.
        const html = fs.readFileSync(path.join(__dirname, '..', 'public', pathname === '/ads/social' ? 'ad-social.html' : 'ad-banner.html'));
        res.writeHead(200, {
          'content-type': 'text/html; charset=utf-8',
          'cache-control': 'no-store',
        });
        return res.end(method === 'HEAD' ? undefined : html);
      }
      if ((method === 'GET' || method === 'HEAD') && (pathname === '/baixar' || pathname === '/download')) {
        // Download público do APK (decisão do Botan em 2026-12-15): baixar
        // é grátis, usar é que precisa do código — sem ativação o app fica
        // travado e combos/proxies/update continuam atrás da licença.
        const file = path.join(config.resourcesDir, RESOURCE_FILES.apk.file);
        let content;
        try {
          content = fs.readFileSync(file);
        } catch {
          return fail(res, 404, 'resource_missing', 'Aplicativo ainda não publicado no servidor.');
        }
        res.writeHead(200, {
          'content-type': RESOURCE_FILES.apk.type,
          'content-length': content.length,
          'content-disposition': 'attachment; filename="AScan-Agent.apk"',
          'cache-control': 'no-store',
          'x-content-type-options': 'nosniff',
        });
        return res.end(method === 'HEAD' ? undefined : content);
      }
      if (method === 'GET' && pathname === '/api/app/version') {
        const version = cleanText(url.searchParams.get('version'), 40);
        const { minVersion, latestVersion, updateMessage } = state.settings;
        return sendJson(res, 200, {
          ok: true,
          minVersion,
          latestVersion,
          message: updateMessage,
          forceUpdate: Boolean(version) && compareVersions(version, minVersion) < 0,
          updateAvailable: Boolean(version && latestVersion) && compareVersions(version, latestVersion) < 0,
        });
      }
      if (method === 'GET' && pathname.startsWith('/api/app/resources/')) {
        const resName = pathname.slice('/api/app/resources/'.length);
        return handleResource(req, res, resName === 'combos/list' ? 'combos' : resName, url);
      }
      if (method === 'POST' && pathname.startsWith('/api/app/')) {
        const body = await readBody(req);
        if (pathname === '/api/app/activate') return handleActivate(req, res, body);
        if (pathname === '/api/app/revalidate') return handleRevalidate(req, res, body, false);
        if (pathname === '/api/app/heartbeat') return handleRevalidate(req, res, body, true);
        return fail(res, 404, 'not_found', 'Rota não encontrada.');
      }
      if (pathname.startsWith('/api/admin/')) {
        const ip = clientIp(req);
        const lockKey = `admin:${ip}`;
        const lockedFor = bruteCheck(lockKey);
        if (lockedFor > 0) {
          return fail(res, 429, 'too_many_attempts', `Muitas tentativas. Tente de novo em ${lockedFor}s.`);
        }
        if (!isAdmin(req)) {
          const locked = bruteFail(lockKey);
          logEvent('admin_auth_failed', locked ? 'alert' : 'info',
            locked ? 'IP bloqueado por tentativas erradas no painel' : 'Token do painel inválido',
            { ip });
          store.save();
          return fail(res, 401, 'unauthorized', 'Token do painel inválido.');
        }
        bruteReset(lockKey);
        if (method === 'GET' && pathname === '/api/admin/overview') {
          return handleOverview(req, res);
        }
        if (method === 'GET' && pathname === '/api/admin/deploy-token') {
          // Único lugar onde o token de deploy aparece: painel autenticado,
          // pra colar no secret ASCAN_DEPLOY_TOKEN do GitHub.
          return sendJson(res, 200, {
            ok: true,
            token: deployer.token,
            endpoint: 'https://ascan.streamflixvip.online/deploy',
            secretName: 'ASCAN_DEPLOY_TOKEN',
            lastDeploy: deployer.lastDeploy(),
          });
        }
        const body = method === 'POST' || method === 'PUT' ? await readBody(req) : {};
        if (method === 'POST' && pathname === '/api/admin/licenses') {
          return handleCreateLicense(req, res, body);
        }
        if (method === 'PUT' && pathname === '/api/admin/settings') {
          return handleSettings(req, res, body);
        }
        const m = pathname.match(/^\/api\/admin\/licenses\/([^/]+)\/(revoke|unrevoke|release-devices|delete)$/);
        if (method === 'POST' && m) {
          return handleLicenseAction(req, res, decodeURIComponent(m[1]), m[2], body);
        }
        return fail(res, 404, 'not_found', 'Rota não encontrada.');
      }
      return fail(res, 404, 'not_found', 'Rota não encontrada.');
    } catch (err) {
      if (err && err.status) return fail(res, err.status, 'bad_request', 'Requisição inválida.');
      console.error(err);
      return fail(res, 500, 'internal_error', 'Erro interno.');
    }
  });

  return { server, store, config, deployer };
}

module.exports = { createApp, sanitizeTargetHost, compareVersions, normalizeCode };
