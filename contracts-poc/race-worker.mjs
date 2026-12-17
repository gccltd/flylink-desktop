// 多进程原子消费竞态工人：以 O_EXCL 独占创建 claim 文件模拟服务端 CAS/check-and-mark 原子原语。
// 真实 BE 须以 DB 事务/唯一约束实现同等语义（§14），本原语仅证明"原子一次成功"合同可达。
import fs from 'node:fs';
const claimFile = process.argv[2];
try {
  const fd = fs.openSync(claimFile, 'wx'); // 原子：已存在即 EEXIST
  fs.writeSync(fd, String(process.pid)); fs.closeSync(fd);
  console.log('WINNER');
} catch (e) {
  console.log(e.code === 'EEXIST' ? 'LOSER' : `ERROR:${e.code}`);
}
