// POC-SEC-STORE-01 Harness（Linux 等价实现）
// 语义对齐 DPAPI/Keychain 目标：密文落盘、原子写、损坏恢复、密钥轮换、失败 fail-closed。
// Linux 等价：AES-256-GCM + 本地密钥文件(0600) 模拟平台密钥包装。
// ⚠️ 这不是 DPAPI/CNG/TPM，也不是 Keychain/Secure Enclave；实机语义（导出策略/跨用户/
//    配置文件不可用/备份迁移/重装保留）全部待 Windows/macOS 实机验证，不得据此宣称通过。
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

export class SecureStore {
  constructor(dir) {
    this.dir = dir; fs.mkdirSync(dir, { recursive: true });
    this.main = path.join(dir, 'store.enc.json');
    this.backup = path.join(dir, 'store.enc.bak.json');
    this.keyringFile = path.join(dir, 'keyring.json'); // 模拟平台包装的密钥环（0600）
    if (!fs.existsSync(this.keyringFile)) {
      const kid = 'k1';
      this._writeKeyring({ current: kid, keys: { [kid]: crypto.randomBytes(32).toString('base64') } });
    }
  }
  _writeKeyring(kr) {
    const tmp = this.keyringFile + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(kr), { mode: 0o600 });
    fs.renameSync(tmp, this.keyringFile); fs.chmodSync(this.keyringFile, 0o600);
  }
  _keyring() { return JSON.parse(fs.readFileSync(this.keyringFile, 'utf8')); }
  _encrypt(plaintextObj) {
    const kr = this._keyring(), kid = kr.current;
    const key = Buffer.from(kr.keys[kid], 'base64');
    const iv = crypto.randomBytes(12);
    const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
    const ct = Buffer.concat([cipher.update(JSON.stringify(plaintextObj), 'utf8'), cipher.final()]);
    return { v: 1, kid, iv: iv.toString('base64'), tag: cipher.getAuthTag().toString('base64'),
             ct: ct.toString('base64') };
  }
  _decrypt(env) {
    const kr = this._keyring();
    const keyB64 = kr.keys[env.kid];
    if (!keyB64) throw new Error(`key-retired-or-missing:${env.kid}`);
    const decipher = crypto.createDecipheriv('aes-256-gcm', Buffer.from(keyB64, 'base64'),
      Buffer.from(env.iv, 'base64'));
    decipher.setAuthTag(Buffer.from(env.tag, 'base64'));
    const pt = Buffer.concat([decipher.update(Buffer.from(env.ct, 'base64')), decipher.final()]);
    return JSON.parse(pt.toString('utf8'));
  }
  // 原子写：tmp 写满+fsync → 旧主文件转备份 → rename → 目录 fsync。读者永不见半截文件。
  put(obj) {
    const env = JSON.stringify(this._encrypt(obj));
    const tmp = this.main + `.tmp-${process.pid}-${crypto.randomBytes(4).toString('hex')}`;
    const fd = fs.openSync(tmp, 'w', 0o600);
    fs.writeSync(fd, env); fs.fsyncSync(fd); fs.closeSync(fd);
    if (fs.existsSync(this.main)) fs.renameSync(this.main, this.backup);
    fs.renameSync(tmp, this.main);
    // Windows 不支持目录 fsync（EPERM）；文件本身已 fsync，rename 原子性由 NTFS 保证。
    if (process.platform !== 'win32') {
      const dfd = fs.openSync(this.dir, 'r'); fs.fsyncSync(dfd); fs.closeSync(dfd);
    }
  }
  // 损坏恢复：主文件损坏/认证失败 → 回退备份代；两者皆坏 → fail-closed 抛错，绝不返回明文/空值冒充
  get() {
    let mainErr;
    try { return { value: this._decrypt(JSON.parse(fs.readFileSync(this.main, 'utf8'))), source: 'main' }; }
    catch (e) { mainErr = e; }
    try { return { value: this._decrypt(JSON.parse(fs.readFileSync(this.backup, 'utf8'))), source: 'backup' }; }
    catch { throw new Error(`store-unrecoverable: main=${mainErr.message}`); }
  }
  // 轮换语义：新钥入环并切 current → 用新钥重加密落盘（原子写）→ 退役旧钥。
  // 中断点安全：重加密前旧密文仍可读（旧钥未退役）；重加密后新密文只认新钥。
  rotate({ retireOld = true } = {}) {
    const { value } = this.get();
    const kr = this._keyring(), oldKid = kr.current;
    const newKid = 'k' + (Object.keys(kr.keys).length + 1) + '-' + crypto.randomBytes(3).toString('hex');
    kr.keys[newKid] = crypto.randomBytes(32).toString('base64'); kr.current = newKid;
    this._writeKeyring(kr);
    this.put(value); // 新钥重加密；备份代仍为旧钥密文
    if (retireOld) { const kr2 = this._keyring(); delete kr2.keys[oldKid]; this._writeKeyring(kr2); }
    return { oldKid, newKid };
  }
}
