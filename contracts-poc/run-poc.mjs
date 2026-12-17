// Phase2 跨平台合同侧 POC 运行器：POC-AUTH-CROSS-01(测试桩) / POC-SEC-STORE-01(Harness) /
// POC-NET-PROTECT-01(合同Harness)。Linux 本机；不改生产/Android/Portal；BE-GRANT-01 仍 BLOCKED。
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import * as G from './grant-core.mjs';
import { SecureStore } from './secure-store.mjs';
import { SimulatedProtector, classifyOutbound, dial } from './net-protect.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.join(here, '..');
let pass = 0, fail = 0; const lines = [];
function check(name, cond, detail = '') {
  lines.push(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  -- ' + detail : ''}`);
  cond ? pass++ : fail++;
}
const NOW = 1_800_000_000; // 固定时钟，确定性
const CONFIG = 'node=jp-1;mode=global;dns=fake-ip';
const configHash = G.sha256hex(CONFIG), configVersion = 'cfg-v1';

// ===== 建桩：服务端 + 两台设备（win/mac）注册（§12.1 九字段） =====
const server = new G.GrantServerStub();
function makeDevice(platform, deviceId) {
  const kp = G.deviceKeypair();
  const reg = { registration_version: '1', account_reference: 'acct-pseudo-1', platform,
    device_id: deviceId, device_key_id: deviceId + '-key1',
    device_public_key: G.pubKeyB64u(kp.publicKey), key_algorithm: 'ES256',
    registration_nonce: G.nonce43(), requested_at: NOW };
  const sig = G.signProof(kp.privateKey, 'FlyLinkDeviceRegistration/v1', G.REG_FIELDS, reg);
  return { kp, reg, sig, deviceId, deviceKeyId: reg.device_key_id, platform };
}
const winDev = makeDevice('windows', 'dev-win-1');
const macDev = makeDevice('macos', 'dev-mac-1');
check('AUTH 注册证明九字段验签通过(win)', server.registerDevice(winDev.reg, winDev.sig).ok);
check('AUTH 注册证明九字段验签通过(mac)', server.registerDevice(macDev.reg, macDev.sig).ok);
{ // 注册证明篡改任一字段拒绝
  const bad = { ...winDev.reg, device_id: 'dev-win-9' };
  check('AUTH 注册证明篡改 device_id 拒绝', !server.registerDevice(bad, winDev.sig).ok);
  const cross = G.signProof(winDev.kp.privateKey, 'FlyLinkDeviceProof/v1', G.REG_FIELDS, winDev.reg);
  check('AUTH 域分隔符混用(申请域签注册)拒绝', !server.registerDevice(winDev.reg, cross).ok);
}

function makeVerifier(audience, dev) {
  return new G.Verifier({ audience, trustedKeys: { [server.kid]: server.pub },
    deviceId: dev.deviceId, deviceKeyId: dev.deviceKeyId, configHash, configVersion });
}
function buildRequest(dev, ctx, overrides = {}) {
  const req = { request_version: '1', account_reference: 'acct-pseudo-1', platform: dev.platform,
    audience: dev.platform === 'windows' ? 'windows-service' : 'macos-packet-tunnel-provider',
    device_id: dev.deviceId, device_key_id: dev.deviceKeyId,
    session_id: ctx.session_id, challenge_id: ctx.challenge_id, challenge_nonce: ctx.challenge_nonce,
    config_hash: configHash, config_version: configVersion,
    client_nonce: G.nonce43(), idempotency_key: G.uuid(), requested_at: NOW, ...overrides };
  req.device_proof_signature = G.signProof(dev.kp.privateKey, 'FlyLinkDeviceProof/v1', G.PROOF_FIELDS, req);
  return req;
}

// ===== 正常链路 + audience 串用拒绝 =====
const winV = makeVerifier('windows-service', winDev);
const macV = makeVerifier('macos-packet-tunnel-provider', macDev);
{
  const ctx = winV.newChallenge(NOW);
  const req = buildRequest(winDev, ctx);
  const issued = server.issue(req, NOW);
  check('AUTH 服务端桩签发 Grant(win)', issued.ok, issued.category || issued.grant_id);
  // mac 验证方先生成自己的 challenge 上下文，再拿 win Grant 串用
  macV.newChallenge(NOW);
  const cross = macV.verifyAndConsume(issued.grant, NOW);
  check('AUTH audience 串用拒绝 win→mac', !cross.ok && cross.category === 'invalid:audience', cross.category);
  const ok = winV.verifyAndConsume(issued.grant, NOW);
  check('AUTH 正常验签+消费通过(win)', ok.ok);
  const replay = winV.verifyAndConsume(issued.grant, NOW);
  check('AUTH 重放同一 Grant 拒绝', !replay.ok, replay.category);
  // 幂等：同键同语义返原 Grant；同键异语义拒绝；同 Challenge 异键不多发
  const again = server.issue(req, NOW);
  check('AUTH 幂等同键同语义返原 grant_id', again.ok && again.grant_id === issued.grant_id && again.idempotentReplay);
  const conflictReq = buildRequest(winDev, ctx, { idempotency_key: req.idempotency_key, config_hash: G.sha256hex('other') });
  const conflict = server.issue(conflictReq, NOW);
  check('AUTH 幂等同键异语义拒绝', !conflict.ok && conflict.category === 'idempotency-conflict', conflict.category);
  const secondKey = server.issue(buildRequest(winDev, ctx), NOW);
  check('AUTH 同 Challenge 异幂等键不多发', !secondKey.ok && secondKey.category === 'challenge-already-consumed', secondKey.category);
}
{
  const ctx = macV.newChallenge(NOW);
  const issued = server.issue(buildRequest(macDev, ctx), NOW);
  check('AUTH 服务端桩签发 Grant(mac)', issued.ok, issued.category || '');
  winV.newChallenge(NOW);
  const cross = winV.verifyAndConsume(issued.grant, NOW);
  check('AUTH audience 串用拒绝 mac→win', !cross.ok && cross.category === 'invalid:audience', cross.category);
  check('AUTH 正常验签+消费通过(mac)', macV.verifyAndConsume(issued.grant, NOW).ok);
}

// ===== Challenge 原子一次性消费：并发只一成功（验证方侧 + 服务端侧 + 多进程原语） =====
{
  const v = makeVerifier('windows-service', winDev);
  const ctx = v.newChallenge(NOW);
  const issued = server.issue(buildRequest(winDev, ctx), NOW);
  const results = await Promise.all(Array.from({ length: 32 }, async () => {
    await new Promise(r => setImmediate(r)); // 制造交错，临界区仍同步
    return v.verifyAndConsume(issued.grant, NOW);
  }));
  check('AUTH 验证方并发消费 32 路只一成功', results.filter(r => r.ok).length === 1,
    `winners=${results.filter(r => r.ok).length}`);
}
{
  const v = makeVerifier('windows-service', winDev);
  const ctx = v.newChallenge(NOW);
  const reqs = Array.from({ length: 32 }, () => buildRequest(winDev, ctx)); // 同 Challenge 32 个异键申请
  const results = await Promise.all(reqs.map(async (r) => {
    await new Promise(res => setImmediate(res));
    return server.issue(r, NOW);
  }));
  check('AUTH 服务端并发申请同 Challenge 只签一张', results.filter(r => r.ok).length === 1,
    `issued=${results.filter(r => r.ok).length} rejected=${results.filter(r => !r.ok).length}`);
}
{
  const claim = path.join(root, 'tmp-store', `claim-${Date.now()}.lock`);
  fs.mkdirSync(path.dirname(claim), { recursive: true });
  const outs = await Promise.all(Array.from({ length: 20 }, () => new Promise((resolve) => {
    import('node:child_process').then(({ execFile }) =>
      execFile(process.execPath, [path.join(here, 'race-worker.mjs'), claim], (e, stdout) => resolve(stdout.trim())));
  })));
  check('AUTH 多进程原子 claim 20 路只一成功(O_EXCL 原语)', outs.filter(o => o === 'WINNER').length === 1,
    `winners=${outs.filter(o => o === 'WINNER').length} losers=${outs.filter(o => o === 'LOSER').length}`);
  fs.rmSync(claim, { force: true });
}

// ===== 过期 / 未生效 / TTL / 旧 Session / Challenge 过期 =====
function freshGrant(mutPayload) { // 直接用桩私钥签变体（模拟签发方误签/旧 Grant）
  const v = makeVerifier('windows-service', winDev);
  const ctx = v.newChallenge(NOW);
  const payload = { schema_version: '1', signature_format: 'jws-compact', issuer: G.ISSUER_STUB,
    subject: 'acct-pseudo-1', audience: 'windows-service', grant_id: 'grant-var-' + crypto.randomBytes(4).toString('hex'),
    session_id: ctx.session_id, challenge_id: ctx.challenge_id, device_id: winDev.deviceId,
    device_key_id: winDev.deviceKeyId, config_hash: configHash, config_version: configVersion,
    entitlement_version: 1, issued_at: NOW, not_before: NOW, expires_at: NOW + 300,
    challenge_nonce: ctx.challenge_nonce, global_revocation_epoch: 1,
    account_revocation_epoch: 1, device_revocation_epoch: 1, key_id: server.kid, ...mutPayload };
  return { v, ctx, token: G.signGrant(server.priv, server.kid, payload) };
}
{
  let t = freshGrant({ issued_at: NOW - 1000, not_before: NOW - 1000, expires_at: NOW - 700 });
  let r = t.v.verifyAndConsume(t.token, NOW);
  check('AUTH 过期 Grant 拒绝', !r.ok && r.category === 'expired', r.category);
  t = freshGrant({ issued_at: NOW, not_before: NOW + 600, expires_at: NOW + 900 });
  r = t.v.verifyAndConsume(t.token, NOW);
  check('AUTH 未生效 Grant 拒绝', !r.ok, r.category);
  t = freshGrant({ expires_at: NOW + 86400 });
  r = t.v.verifyAndConsume(t.token, NOW);
  check('AUTH TTL 超上限拒绝', !r.ok && r.category === 'invalid:ttl-over-cap', r.category);
  t = freshGrant({ session_id: G.uuid() });
  r = t.v.verifyAndConsume(t.token, NOW);
  check('AUTH 旧/异 Session 拒绝', !r.ok && r.category === 'challenge:mismatch', r.category);
  t = freshGrant({});
  r = t.v.verifyAndConsume(t.token, NOW + G.CHALLENGE_TTL_SEC + 10);
  check('AUTH Challenge 过期拒绝', !r.ok && r.category === 'challenge:expired', r.category);
  // 篡改 payload / alg=none / 未知字段 / 重复键 / 缺 device_key_id 不降级
  const good = freshGrant({});
  const seg = good.token.split('.');
  const tamperedPayload = JSON.parse(G.b64uDec(seg[1]).toString());
  tamperedPayload.entitlement_version = 999;
  const tampered = `${seg[0]}.${G.b64u(JSON.stringify(tamperedPayload))}.${seg[2]}`;
  r = good.v.verifyAndConsume(tampered, NOW);
  check('AUTH 篡改签名覆盖字段(entitlement_version)拒绝', !r.ok && r.category === 'invalid:signature', r.category);
  const noneHeader = G.b64u(JSON.stringify({ alg: 'none', kid: server.kid }));
  r = good.v.verifyAndConsume(`${noneHeader}.${seg[1]}.`, NOW);
  check('AUTH alg=none 拒绝', !r.ok && r.category === 'invalid:alg', r.category);
  const unk = freshGrant({ revocation_epoch: 1 }); // R1.2.1 旧单一字段
  r = unk.v.verifyAndConsume(unk.token, NOW);
  check('AUTH 旧单一 revocation_epoch 未知字段拒绝', !r.ok && r.category.startsWith('invalid:unknown-field'), r.category);
  const noKey = freshGrant({}); const p2 = JSON.parse(G.b64uDec(noKey.token.split('.')[1]).toString());
  delete p2.device_key_id;
  const noKeyTok = G.signGrant(server.priv, server.kid, p2);
  r = noKey.v.verifyAndConsume(noKeyTok, NOW);
  check('AUTH 缺 device_key_id 拒绝不降级弱绑定', !r.ok && r.category === 'invalid:missing-field:device_key_id', r.category);
  const dupRaw = `{"schema_version":"1","schema_version":"1"}`;
  r = good.v.verifyAndConsume(`${seg[0]}.${G.b64u(dupRaw)}.${seg[2]}`, NOW);
  check('AUTH 重复键严格解析拒绝', !r.ok && r.category === 'invalid:duplicate-key', r.category);
  const wrongIssuer = freshGrant({ issuer: 'evil-issuer' });
  r = wrongIssuer.v.verifyAndConsume(wrongIssuer.token, NOW);
  check('AUTH issuer 不符拒绝', !r.ok && r.category === 'invalid:issuer', r.category);
  const caseAud = freshGrant({ audience: 'Windows-Service' });
  r = caseAud.v.verifyAndConsume(caseAud.token, NOW);
  check('AUTH audience 大小写不符拒绝', !r.ok && r.category === 'invalid:audience', r.category);
}

// ===== 设备证明签名覆盖（§11.1/§11.3） =====
{
  const v = makeVerifier('windows-service', winDev); const ctx = v.newChallenge(NOW);
  for (const field of ['audience','device_id','device_key_id','session_id','challenge_id','challenge_nonce','config_hash','client_nonce']) {
    const req = buildRequest(winDev, ctx);
    req[field] = field.endsWith('nonce') ? G.nonce43() : field === 'config_hash' ? G.sha256hex('x')
      : field.endsWith('_id') && field !== 'device_id' && field !== 'device_key_id' ? G.uuid()
      : req[field] + '-tampered';
    if (field === 'audience') req.audience = 'macos-packet-tunnel-provider';
    const r = server.issue(req, NOW);
    check(`AUTH 设备证明覆盖篡改 ${field} 拒绝`, !r.ok, r.category);
  }
  // device_id 冒充无私钥：用 mac 私钥签 win 设备申请
  const req = buildRequest(winDev, ctx);
  req.device_proof_signature = G.signProof(macDev.kp.privateKey, 'FlyLinkDeviceProof/v1', G.PROOF_FIELDS, req);
  check('AUTH device_id 冒充(无对应私钥)拒绝', !server.issue(req, NOW).ok);
  // 未知字段：旧名 challenge / 自报公钥
  const r1 = buildRequest(winDev, ctx); r1.challenge = r1.challenge_nonce;
  check('AUTH 申请含旧名 challenge 未知字段拒绝', server.issue(r1, NOW).category === 'unknown-field:challenge');
  const r2 = buildRequest(winDev, ctx); r2.device_public_key = 'AAAA';
  check('AUTH 申请自报 device_public_key 拒绝', server.issue(r2, NOW).category === 'unknown-field:device_public_key');
  // client_nonce 重放（新 Challenge 复用旧 client_nonce）
  const v2 = makeVerifier('windows-service', winDev); const ctx2 = v2.newChallenge(NOW);
  const first = buildRequest(winDev, ctx2);
  check('AUTH client_nonce 首用签发', server.issue(first, NOW).ok);
  const ctx3 = v2.newChallenge(NOW);
  const replayCn = buildRequest(winDev, ctx3, { client_nonce: first.client_nonce });
  const rr = server.issue(replayCn, NOW);
  check('AUTH client_nonce 重放拒绝', !rr.ok && rr.category === 'client-nonce-replay', rr.category);
  // 高 s 签名拒绝（延展性）：构造 s' = n - s
  const reqHs = buildRequest(winDev, v2.newChallenge(NOW));
  const sig = G.b64uDec(reqHs.device_proof_signature);
  const N = BigInt('0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551');
  const sVal = BigInt('0x' + sig.subarray(32).toString('hex'));
  const sHigh = (N - sVal).toString(16).padStart(64, '0');
  reqHs.device_proof_signature = G.b64u(Buffer.concat([sig.subarray(0, 32), Buffer.from(sHigh, 'hex')]));
  check('AUTH 高 s 签名拒绝(防延展性)', !server.issue(reqHs, NOW).ok);
}

// ===== Revocation 三 scope（§13）+ 解绑/轮换旧钥 =====
{
  const v = makeVerifier('windows-service', winDev);
  // 先消费一张 epoch 全 5 的 Grant，抬高本地已见最高
  let t = freshGrant({ global_revocation_epoch: 5, account_revocation_epoch: 5, device_revocation_epoch: 5 });
  Object.assign(v, {}); // 用同一 v 承接 seen 状态：把 t 的 ctx 注入 v
  v.ctx = t.ctx;
  check('AUTH 三 scope epoch=5 正常消费(抬高已见最高)', v.verifyAndConsume(t.token, NOW).ok);
  for (const [scope, mut] of [['global', { global_revocation_epoch: 4, account_revocation_epoch: 5, device_revocation_epoch: 5 }],
                              ['account', { global_revocation_epoch: 5, account_revocation_epoch: 4, device_revocation_epoch: 5 }],
                              ['device', { global_revocation_epoch: 5, account_revocation_epoch: 5, device_revocation_epoch: 4 }]]) {
    const old = freshGrant(mut); v.ctx = old.ctx;
    const r = v.verifyAndConsume(old.token, NOW);
    check(`AUTH ${scope} scope epoch 回滚拒绝`, !r.ok && r.category === `revoked:${scope}-epoch-rollback`, r.category);
  }
  // 伪造高 epoch（坏签名）不得污染已见最高：之后 epoch=5 真 Grant 仍可过
  const forged = freshGrant({ global_revocation_epoch: 999, account_revocation_epoch: 999, device_revocation_epoch: 999 });
  const fseg = forged.token.split('.');
  const badSig = `${fseg[0]}.${fseg[1]}.${G.b64u(crypto.randomBytes(64))}`;
  v.ctx = forged.ctx;
  check('AUTH 伪造高 epoch 坏签名拒绝', !v.verifyAndConsume(badSig, NOW).ok);
  const legit = freshGrant({ global_revocation_epoch: 5, account_revocation_epoch: 5, device_revocation_epoch: 5 });
  v.ctx = legit.ctx;
  check('AUTH 伪造未污染已见最高(epoch=5 仍通过)', v.verifyAndConsume(legit.token, NOW).ok);
  // 解绑后拒绝签发 + 设备 epoch 递增
  const tmpDev = makeDevice('windows', 'dev-tmp-1');
  server.registerDevice(tmpDev.reg, tmpDev.sig);
  server.unbindDevice('dev-tmp-1');
  const vv = makeVerifier('windows-service', tmpDev);
  const r = server.issue(buildRequest(tmpDev, vv.newChallenge(NOW)), NOW);
  check('AUTH 已解绑设备拒绝签发', !r.ok && r.category === 'device-not-registered-or-unbound', r.category);
  // 密钥轮换后旧钥证明拒绝：同 device_id 注册新 key_id，旧钥申请成对不符
  const rotated = makeDevice('windows', 'dev-win-1'); rotated.reg.device_key_id = 'dev-win-1-key2';
  rotated.deviceKeyId = 'dev-win-1-key2';
  rotated.sig = G.signProof(rotated.kp.privateKey, 'FlyLinkDeviceRegistration/v1', G.REG_FIELDS, rotated.reg);
  check('AUTH 设备轮换注册新钥', server.registerDevice(rotated.reg, rotated.sig).ok);
  const vOld = makeVerifier('windows-service', winDev);
  const rOld = server.issue(buildRequest(winDev, vOld.newChallenge(NOW)), NOW);
  check('AUTH 轮换后旧钥证明拒绝(无宽限期)', !rOld.ok, rOld.category);
  // 恢复 winDev 登记供后续（重新注册原钥）
  server.registerDevice(winDev.reg, winDev.sig);
}
// 服务端重启持久化：CONSUMED 不复活、幂等返原
{
  const v = makeVerifier('windows-service', winDev); const ctx = v.newChallenge(NOW);
  const req = buildRequest(winDev, ctx);
  const issued = server.issue(req, NOW);
  const snapshot = server.serialize();
  const server2 = new G.GrantServerStub(); server2.restore(snapshot);
  const retry = server2.issue(req, NOW);
  check('AUTH 重启后幂等返原 Grant 不双发', retry.ok && retry.grant_id === issued.grant_id);
  const other = server2.issue(buildRequest(winDev, ctx), NOW);
  check('AUTH 重启后 CONSUMED 不复活(异键拒绝)', !other.ok && other.category === 'challenge-already-consumed', other.category);
}

// ===== POC-SEC-STORE-01 Harness（Linux 等价） =====
{
  const dir = path.join(root, 'tmp-store', 'secstore-' + Date.now());
  const store = new SecureStore(dir);
  const secret = { device_private_key_ref: 'SECRET-MARKER-9f3a', session: 'sess-xyz', n: 42 };
  store.put(secret);
  const got = store.get();
  check('STORE 密文往返读回一致', got.source === 'main' && got.value.device_private_key_ref === secret.device_private_key_ref);
  const rawMain = fs.readFileSync(path.join(dir, 'store.enc.json'), 'utf8');
  check('STORE 落盘密文不可读(无明文标记)', !rawMain.includes('SECRET-MARKER') && !rawMain.includes('sess-xyz'));
  // Windows 无 POSIX 权限位，密钥保护走 ACL/DPAPI（POC-SEC-STORE-01 实机项），此处只验 POSIX 平台。
  check('STORE 密钥文件权限 0600', process.platform === 'win32'
    || (fs.statSync(path.join(dir, 'keyring.json')).mode & 0o777) === 0o600);
  // 原子写：模拟崩溃半截 tmp 不影响主文件
  fs.writeFileSync(path.join(dir, 'store.enc.json.tmp-crash'), '{"v":1,"ct":"partial');
  check('STORE 崩溃半截 tmp 不影响主文件', store.get().value.n === 42);
  // 第二代写入后损坏主文件 → 回退备份代
  store.put({ ...secret, n: 43 });
  const mainPath = path.join(dir, 'store.enc.json');
  const env = JSON.parse(fs.readFileSync(mainPath, 'utf8'));
  env.ct = Buffer.from('corrupted-ciphertext-bytes!!').toString('base64');
  fs.writeFileSync(mainPath, JSON.stringify(env));
  const recovered = store.get();
  check('STORE 主文件损坏回退备份代恢复', recovered.source === 'backup' && recovered.value.n === 42,
    `source=${recovered.source} n=${recovered.value.n}`);
  // 两代皆坏 → fail-closed
  fs.writeFileSync(path.join(dir, 'store.enc.bak.json'), 'not-json{{{');
  let threw = false; try { store.get(); } catch { threw = true; }
  check('STORE 两代皆坏 fail-closed 抛错不返空', threw);
  // 轮换语义
  const dir2 = path.join(root, 'tmp-store', 'secstore-rot-' + Date.now());
  const s2 = new SecureStore(dir2);
  s2.put(secret);
  const beforeEnv = JSON.parse(fs.readFileSync(path.join(dir2, 'store.enc.json'), 'utf8'));
  const { oldKid, newKid } = s2.rotate();
  const afterEnv = JSON.parse(fs.readFileSync(path.join(dir2, 'store.enc.json'), 'utf8'));
  check('STORE 轮换后密文换新 kid 且可读', afterEnv.kid === newKid && s2.get().value.n === 42,
    `${oldKid}->${newKid}`);
  check('STORE 轮换后旧密文备份代因旧钥退役不可读', (() => {
    try { s2._decrypt(beforeEnv); return false; } catch { return true; }
  })());
  // 错误密钥不可读（模拟换用户/换机无平台钥）
  const krPath = path.join(dir2, 'keyring.json');
  const kr = JSON.parse(fs.readFileSync(krPath, 'utf8'));
  kr.keys[newKid] = crypto.randomBytes(32).toString('base64');
  fs.writeFileSync(krPath, JSON.stringify(kr));
  let wrongKeyThrew = false; try { s2.get(); } catch { wrongKeyThrew = true; }
  check('STORE 错误密钥 GCM 认证失败不可读', wrongKeyThrew);
}

// ===== POC-NET-PROTECT-01 合同 Harness =====
{
  const prot = new SimulatedProtector({ physicalIface: 'eth0' });
  let d = dial({ protector: prot, destIp: '203.0.113.10', destPort: 443, isProxyEndpoint: true, routeIface: 'tun0' });
  check('NET 代理端点路由进 TUN 时 protect 绑物理口防回环', d.connected && d.via === 'eth0' && d.decision.reason === 'would-loop-via-tun');
  check('NET protect 在 connect 前被调用', prot.calls.length === 1 && prot.calls[0].destIp === '203.0.113.10');
  d = dial({ protector: new SimulatedProtector({ failMode: 'error' }), destIp: '203.0.113.10', destPort: 443, isProxyEndpoint: true, routeIface: 'tun0' });
  check('NET protect 失败 fail-closed 不裸连', !d.connected && d.reason === 'protect-failed-fail-closed');
  d = dial({ protector: prot, destIp: '198.18.0.5', destPort: 443, isProxyEndpoint: true, routeIface: 'tun0' });
  check('NET 代理端点落在 TUN 网段判定回环阻断', !d.connected && d.decision.reason === 'proxy-endpoint-inside-tun-subnet-loop');
  let c = classifyOutbound({ destIp: '8.8.8.8', destPort: 53, isDns: true, routeIface: 'eth0', tunUp: true });
  check('NET DNS 绕隧道判定泄漏阻断', c.action === 'block' && c.reason === 'dns-bypass-leak');
  c = classifyOutbound({ destIp: '8.8.8.8', destPort: 53, isDns: true, routeIface: 'tun0', tunUp: true });
  check('NET DNS 进隧道放行', c.action === 'allow-via-tun');
  c = classifyOutbound({ destIp: '93.184.216.34', destPort: 443, routeIface: 'eth0', tunUp: true });
  check('NET 应用流量绕隧道判定泄漏阻断', c.action === 'block' && c.reason === 'app-traffic-bypass-leak');
  c = classifyOutbound({ destIp: '2606:4700:4700::1111', destPort: 443, routeIface: 'eth0', tunUp: true, ipv6Tunnel: false });
  check('NET IPv6 无隧道 fail-closed', c.action === 'block' && c.reason === 'ipv6-no-tunnel-fail-closed');
  c = classifyOutbound({ destIp: '93.184.216.34', destPort: 443, routeIface: 'tun0', tunUp: true });
  check('NET 应用流量进隧道放行', c.action === 'allow-via-tun');
  d = dial({ protector: new SimulatedProtector({ failMode: 'no-physical-iface' }), destIp: '203.0.113.10', destPort: 8443, isProxyEndpoint: true, routeIface: 'eth0' });
  check('NET 无物理接口时 protect 失败阻断', !d.connected);
}

const summary = `\nTOTAL pass=${pass} fail=${fail}`;
console.log(lines.join('\n') + summary);
fs.mkdirSync(path.join(root, 'evidence'), { recursive: true });
fs.writeFileSync(path.join(root, 'evidence', 'run.log'),
  `phase2-cross POC run ${new Date().toISOString()} node=${process.version} platform=${process.platform}\n` +
  lines.join('\n') + summary + '\n');
process.exit(fail ? 1 : 0);
