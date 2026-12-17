// POC-AUTH-CROSS-01 测试桩（TEST STUB ONLY）
// 依据 contracts/connection-grant-v1.md R1.2.2：§2 字段全集 / §3 JWS-compact 候选轨(EdDSA 候选,未定版)
// §4 验证顺序 / §5 Challenge 防重放 / §11 Grant Request+设备证明 / §11.3 规范化 / §12 设备注册 /
// §13 三 scope epoch / §14 服务端 Challenge 状态机+幂等。
// BE-GRANT-01 仍 BLOCKED：本桩不等于后端完成，不虚构端点，私钥仅进程内生成、永不落盘。
import crypto from 'node:crypto';

export const AUDIENCES = ['windows-service', 'macos-packet-tunnel-provider'];
export const ISSUER_STUB = 'flylink-portal-stub-TESTONLY'; // 定版值 VERIFY，桩专用
export const TTL_CAP_SEC = 300;      // 设计目标分钟级，定版 VERIFY
export const SKEW_SEC = 60;          // §7 设计目标 ≤60s，定版 VERIFY
export const CHALLENGE_TTL_SEC = 180;

export const b64u = (buf) => Buffer.from(buf).toString('base64url');
export const b64uDec = (s) => Buffer.from(s, 'base64url');
export const sha256hex = (s) => crypto.createHash('sha256').update(s).digest('hex');
export const uuid = () => crypto.randomUUID();
export const nonce43 = () => b64u(crypto.randomBytes(32)); // 32B -> 43 chars no padding

const ID_RE = /^[A-Za-z0-9._-]{1,128}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const HASH_RE = /^[0-9a-f]{64}$/;
const NONCE_RE = /^[A-Za-z0-9_-]{43}$/;

// ---------- §11.3 设备证明规范化（确定性二进制，禁 JSON 拼接） ----------
export const PROOF_FIELDS = ['request_version','account_reference','platform','audience','device_id',
  'device_key_id','session_id','challenge_id','challenge_nonce','config_hash','config_version',
  'client_nonce','idempotency_key','requested_at'];
export const REG_FIELDS = ['registration_version','account_reference','platform','device_id',
  'device_key_id','device_public_key','key_algorithm','registration_nonce','requested_at'];

export function canonicalBytes(domain, fields, obj) {
  const parts = [Buffer.from(domain, 'utf8')];
  const push = (name, valueBytes) => {
    const n = Buffer.from(name, 'utf8');
    const lh = Buffer.alloc(4); lh.writeUInt32BE(n.length);
    const lv = Buffer.alloc(4); lv.writeUInt32BE(valueBytes.length);
    parts.push(lh, n, lv, valueBytes);
  };
  push('key_algorithm', Buffer.from('ES256', 'utf8')); // 算法标识首字段，防跨算法挪用
  for (const f of fields) {
    const v = obj[f];
    if (v === undefined || v === null || v === '') throw new Error(`missing-field:${f}`);
    if (f === 'requested_at') {
      if (!Number.isInteger(v)) throw new Error('requested_at-not-integer');
      const b = Buffer.alloc(8); b.writeBigInt64BE(BigInt(v)); push(f, b);
    } else {
      if (typeof v !== 'string' || /[^\x00-\x7F]/.test(v)) throw new Error(`non-ascii:${f}`);
      push(f, Buffer.from(v, 'utf8'));
    }
  }
  return Buffer.concat(parts);
}

const P256_N = BigInt('0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551');
export function deviceKeypair() {
  return crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' });
}
export function pubKeyB64u(pub) { // 未压缩点 0x04||X||Y 65B
  const j = pub.export({ format: 'jwk' });
  return b64u(Buffer.concat([Buffer.from([4]), b64uDec(j.x), b64uDec(j.y)]));
}
export function pubFromB64u(s) {
  const raw = b64uDec(s);
  if (raw.length !== 65 || raw[0] !== 4) throw new Error('bad-public-key');
  return crypto.createPublicKey({ format: 'jwk', key: { kty: 'EC', crv: 'P-256',
    x: b64u(raw.subarray(1, 33)), y: b64u(raw.subarray(33, 65)) } });
}
export function signProof(priv, domain, fields, obj) {
  const sig = crypto.sign('sha256', canonicalBytes(domain, fields, obj),
    { key: priv, dsaEncoding: 'ieee-p1363' }); // raw r||s 64B
  // §11.3 低 s 规范化（签名方义务）：s > n/2 时取 n-s，验签方拒绝高 s
  const s = BigInt('0x' + sig.subarray(32).toString('hex'));
  if (s > P256_N / 2n) {
    const low = (P256_N - s).toString(16).padStart(64, '0');
    return b64u(Buffer.concat([sig.subarray(0, 32), Buffer.from(low, 'hex')]));
  }
  return b64u(sig);
}
export function verifyProof(pub, domain, fields, obj, sigB64u) {
  try {
    const sig = b64uDec(sigB64u);
    if (sig.length !== 64) return false;
    const s = BigInt('0x' + sig.subarray(32).toString('hex'));
    if (s > P256_N / 2n) return false; // §11.3 低 s，防延展性
    return crypto.verify('sha256', canonicalBytes(domain, fields, obj),
      { key: pub, dsaEncoding: 'ieee-p1363' }, sig);
  } catch { return false; }
}

// ---------- Grant JWS-compact 候选载体（§3 未定版；signature 为第三段） ----------
export const GRANT_FIELDS = ['schema_version','signature_format','issuer','subject','audience',
  'grant_id','session_id','challenge_id','device_id','device_key_id','config_hash','config_version',
  'entitlement_version','issued_at','not_before','expires_at','challenge_nonce',
  'global_revocation_epoch','account_revocation_epoch','device_revocation_epoch','key_id'];

export function signGrant(priv, kid, payload) {
  const header = b64u(JSON.stringify({ alg: 'EdDSA', kid, typ: 'FLGRANT' }));
  const body = b64u(JSON.stringify(payload));
  const sig = crypto.sign(null, Buffer.from(`${header}.${body}`), priv);
  return `${header}.${body}.${b64u(sig)}`;
}

// 严格解析：大小上限 / 重复键 / 未知字段 / 类型（§4 第 1 步）
export function strictParseGrant(token) {
  if (typeof token !== 'string' || token.length > 8192) throw new Error('oversize');
  const seg = token.split('.');
  if (seg.length !== 3) throw new Error('bad-segments');
  const headerRaw = b64uDec(seg[0]).toString('utf8');
  const payloadRaw = b64uDec(seg[1]).toString('utf8');
  for (const raw of [headerRaw, payloadRaw]) { // 顶层重复键检测
    const keys = [...raw.matchAll(/"([^"\\]+)"\s*:/g)].map(m => m[1]);
    if (new Set(keys).size !== keys.length) throw new Error('duplicate-key');
  }
  const header = JSON.parse(headerRaw), payload = JSON.parse(payloadRaw);
  for (const k of Object.keys(payload)) if (!GRANT_FIELDS.includes(k)) throw new Error(`unknown-field:${k}`);
  for (const k of GRANT_FIELDS) if (!(k in payload)) throw new Error(`missing-field:${k}`);
  return { header, payload, signingInput: `${seg[0]}.${seg[1]}`, sig: b64uDec(seg[2]) };
}

// ---------- 验证方（Windows Service / macOS Provider 等价逻辑） ----------
export class Verifier {
  constructor({ audience, trustedKeys, deviceId, deviceKeyId, configHash, configVersion }) {
    this.audience = audience; this.trustedKeys = trustedKeys; // kid -> KeyObject（公钥集）
    this.deviceId = deviceId; this.deviceKeyId = deviceKeyId;
    this.configHash = configHash; this.configVersion = configVersion;
    this.ctx = null; this.consumedGrants = new Set();
    this.seenGlobal = 0; this.seenAccount = new Map(); this.seenDevice = new Map();
  }
  newChallenge(nowSec) { // §5/§11.4：验证方生成三 ID
    this.ctx = { session_id: uuid(), challenge_id: uuid(), challenge_nonce: nonce43(),
      expires_at: nowSec + CHALLENGE_TTL_SEC, consumed: false };
    return { ...this.ctx };
  }
  // §4 顺序；任一失败即拒。同步临界区完成原子消费（check-and-mark 无 await 间隙）
  verifyAndConsume(token, nowSec) {
    const reject = (cat) => ({ ok: false, category: cat });
    let g;
    try { g = strictParseGrant(token); } catch (e) { return reject(`invalid:${e.message}`); }
    const p = g.payload;
    if (p.schema_version !== '1' || p.signature_format !== 'jws-compact') return reject('invalid:version-or-format');
    if (p.issuer !== ISSUER_STUB) return reject('invalid:issuer');
    if (p.audience !== this.audience) return reject('invalid:audience'); // 串用拒绝
    if (g.header.alg !== 'EdDSA') return reject('invalid:alg');            // 拒 none/降级
    const pub = this.trustedKeys[g.header.kid];
    if (!pub || p.key_id !== g.header.kid) return reject('invalid:key_id');
    if (!crypto.verify(null, Buffer.from(g.signingInput), pub, g.sig)) return reject('invalid:signature');
    // 时间窗（§7）
    if (![p.issued_at, p.not_before, p.expires_at].every(Number.isInteger)) return reject('invalid:time-type');
    if (!(p.issued_at <= p.not_before && p.not_before <= p.expires_at)) return reject('invalid:time-order');
    if (p.expires_at - p.issued_at > TTL_CAP_SEC) return reject('invalid:ttl-over-cap');
    if (nowSec + SKEW_SEC < p.not_before) return reject('not-yet-valid');
    if (nowSec - SKEW_SEC > p.expires_at) return reject('expired');
    if (p.issued_at > nowSec + SKEW_SEC) return reject('invalid:future-issued');
    // Challenge 三者绑定（§5）
    const c = this.ctx;
    if (!c || c.consumed) return reject('challenge:consumed-or-none');
    if (nowSec > c.expires_at) return reject('challenge:expired');
    if (p.session_id !== c.session_id || p.challenge_id !== c.challenge_id ||
        p.challenge_nonce !== c.challenge_nonce) return reject('challenge:mismatch');
    // 设备强绑定成对（§2/§12，缺失已在严格解析拒绝，不降级）
    if (p.device_id !== this.deviceId || p.device_key_id !== this.deviceKeyId) return reject('device:mismatch');
    if (p.config_hash !== this.configHash || p.config_version !== this.configVersion) return reject('config:mismatch');
    if (!ID_RE.test(p.grant_id) || !UUID_RE.test(p.session_id) || !UUID_RE.test(p.challenge_id) ||
        !HASH_RE.test(p.config_hash) || !NONCE_RE.test(p.challenge_nonce)) return reject('invalid:field-shape');
    // 三 scope epoch（§13）：任一低于已见最高即拒；全部验过才更新（防伪造高 epoch 污染）
    const seenA = this.seenAccount.get(p.subject) ?? 0, seenD = this.seenDevice.get(p.device_id) ?? 0;
    if (p.global_revocation_epoch < this.seenGlobal) return reject('revoked:global-epoch-rollback');
    if (p.account_revocation_epoch < seenA) return reject('revoked:account-epoch-rollback');
    if (p.device_revocation_epoch < seenD) return reject('revoked:device-epoch-rollback');
    // 原子消费：同步 check-and-mark
    if (this.consumedGrants.has(p.grant_id)) return reject('challenge:grant-replay');
    c.consumed = true; this.consumedGrants.add(p.grant_id);
    this.seenGlobal = Math.max(this.seenGlobal, p.global_revocation_epoch);
    this.seenAccount.set(p.subject, Math.max(seenA, p.account_revocation_epoch));
    this.seenDevice.set(p.device_id, Math.max(seenD, p.device_revocation_epoch));
    return { ok: true, grant_id: p.grant_id };
  }
}

// ---------- 服务端签发桩（§12.2 七项 + §14 状态机/幂等；内存+可序列化模拟持久化） ----------
export class GrantServerStub {
  constructor() {
    const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519');
    this.kid = 'stub-key-1'; this.priv = privateKey; this.pub = publicKey;
    this.devices = new Map();       // device_id -> {account, device_key_id, pubB64u, platform, revoked}
    this.challenges = new Map();    // challenge_id -> record（§14 状态机）
    this.idempotency = new Map();   // account|device|key -> {fingerprint, grantToken, grant_id}
    this.clientNonces = new Set();  // device|client_nonce
    this.epochs = { global: 1, account: new Map(), device: new Map() };
    this.entitlementVersion = 1; this.grantSeq = 0; this.audit = [];
  }
  registerDevice(reg, proofSig) { // §12.1 九字段注册证明
    if (!verifyProof(pubFromB64u(reg.device_public_key), 'FlyLinkDeviceRegistration/v1', REG_FIELDS, reg, proofSig))
      return { ok: false, category: 'registration-proof-failed' };
    const ex = this.devices.get(reg.device_id);
    if (ex && ex.account !== reg.account_reference) return { ok: false, category: 'device-id-taken' };
    this.devices.set(reg.device_id, { account: reg.account_reference, device_key_id: reg.device_key_id,
      pubB64u: reg.device_public_key, platform: reg.platform, revoked: false });
    return { ok: true };
  }
  unbindDevice(deviceId) { // §13 设备 scope 递增
    const d = this.devices.get(deviceId); if (d) d.revoked = true;
    this.epochs.device.set(deviceId, (this.epochs.device.get(deviceId) ?? 1) + 1);
  }
  bumpEpoch(scope, key) {
    if (scope === 'global') this.epochs.global++;
    else this.epochs[scope].set(key, (this.epochs[scope].get(key) ?? 1) + 1);
  }
  issue(req, nowSec) {
    const deny = (cat) => { this.audit.push({ challenge_id: req.challenge_id, result: cat }); return { ok: false, category: cat }; };
    for (const k of Object.keys(req)) // 未知字段拒绝（含旧名 challenge / 自报公钥）
      if (![...PROOF_FIELDS, 'device_proof_signature'].includes(k)) return deny(`unknown-field:${k}`);
    for (const f of PROOF_FIELDS) if (req[f] === undefined || req[f] === null || req[f] === '') return deny(`missing-field:${f}`);
    // 幂等先判（§14.2）：指纹不含签名与 requested_at
    const fpObj = { ...req }; delete fpObj.device_proof_signature; delete fpObj.requested_at;
    const fingerprint = sha256hex(JSON.stringify(fpObj, Object.keys(fpObj).sort()));
    const idemKey = `${req.account_reference}|${req.device_id}|${req.idempotency_key}`;
    const prior = this.idempotency.get(idemKey);
    if (prior) {
      if (prior.fingerprint !== fingerprint) return deny('idempotency-conflict');
      return { ok: true, grant: prior.grantToken, grant_id: prior.grant_id, idempotentReplay: true };
    }
    // §12.2 七项（桩内等价：会话项以 account_reference 一致性代替，真实会话属 BE）
    const dev = this.devices.get(req.device_id);
    if (!dev || dev.revoked) return deny('device-not-registered-or-unbound');
    if (dev.account !== req.account_reference || dev.device_key_id !== req.device_key_id) return deny('device-pair-mismatch');
    const expectAud = req.platform === 'windows' ? 'windows-service'
      : req.platform === 'macos' ? 'macos-packet-tunnel-provider' : null;
    if (!expectAud || req.audience !== expectAud) return deny('platform-audience-mismatch');
    if (!verifyProof(pubFromB64u(dev.pubB64u), 'FlyLinkDeviceProof/v1', PROOF_FIELDS, req, req.device_proof_signature))
      return deny('device-proof-failed');
    if (Math.abs(nowSec - req.requested_at) > 300) return deny('requested-at-skew');
    const cnKey = `${req.device_id}|${req.client_nonce}`;
    if (this.clientNonces.has(cnKey)) return deny('client-nonce-replay');
    // §14 状态机：首次登记 ISSUED，绑定不一致拒绝；原子预留+消费同步完成（CAS 等价临界区）
    let rec = this.challenges.get(req.challenge_id);
    if (!rec) {
      rec = { state: 'ISSUED', account: req.account_reference, device_id: req.device_id,
        audience: req.audience, config_hash: req.config_hash, session_id: req.session_id,
        nonceHash: sha256hex(req.challenge_nonce), expires_at: nowSec + CHALLENGE_TTL_SEC, grant_id: null };
      this.challenges.set(req.challenge_id, rec);
    }
    if (rec.account !== req.account_reference || rec.device_id !== req.device_id ||
        rec.audience !== req.audience || rec.config_hash !== req.config_hash ||
        rec.session_id !== req.session_id || rec.nonceHash !== sha256hex(req.challenge_nonce))
      return deny('challenge-binding-mismatch');
    if (rec.state === 'CONSUMED' || rec.state === 'RESERVED') return deny('challenge-already-consumed');
    if (rec.state === 'EXPIRED' || nowSec > rec.expires_at) { rec.state = 'EXPIRED'; return deny('challenge-expired'); }
    rec.state = 'RESERVED'; // CAS 成功点（同步，无并发窗口）
    const grant_id = `grant-${++this.grantSeq}-${crypto.randomBytes(6).toString('hex')}`;
    const payload = {
      schema_version: '1', signature_format: 'jws-compact', issuer: ISSUER_STUB,
      subject: req.account_reference, audience: req.audience, grant_id,
      session_id: req.session_id, challenge_id: req.challenge_id,
      device_id: req.device_id, device_key_id: req.device_key_id,
      config_hash: req.config_hash, config_version: req.config_version,
      entitlement_version: this.entitlementVersion,
      issued_at: nowSec, not_before: nowSec, expires_at: nowSec + TTL_CAP_SEC,
      challenge_nonce: req.challenge_nonce,
      global_revocation_epoch: this.epochs.global,
      account_revocation_epoch: this.epochs.account.get(req.account_reference) ?? 1,
      device_revocation_epoch: this.epochs.device.get(req.device_id) ?? 1,
      key_id: this.kid,
    };
    const token = signGrant(this.priv, this.kid, payload);
    rec.state = 'CONSUMED'; rec.grant_id = grant_id;
    this.clientNonces.add(cnKey);
    this.idempotency.set(idemKey, { fingerprint, grantToken: token, grant_id });
    this.audit.push({ challenge_id: req.challenge_id, result: 'issued', grant_id });
    return { ok: true, grant: token, grant_id };
  }
  serialize() { // 模拟持久化跨重启（§14：CONSUMED 不复活）
    return JSON.stringify({ challenges: [...this.challenges], idempotency: [...this.idempotency],
      clientNonces: [...this.clientNonces], devices: [...this.devices], grantSeq: this.grantSeq,
      epochs: { global: this.epochs.global, account: [...this.epochs.account], device: [...this.epochs.device] } });
  }
  restore(json) {
    const s = JSON.parse(json);
    this.challenges = new Map(s.challenges); this.idempotency = new Map(s.idempotency);
    this.clientNonces = new Set(s.clientNonces); this.devices = new Map(s.devices);
    this.grantSeq = s.grantSeq;
    this.epochs = { global: s.epochs.global, account: new Map(s.epochs.account), device: new Map(s.epochs.device) };
  }
}
