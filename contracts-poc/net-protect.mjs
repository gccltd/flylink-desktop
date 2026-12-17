// POC-NET-PROTECT-01 合同 Harness（接口/判定逻辑模拟，非真实流量）
// 目标语义：引擎出站到代理服务器的 socket 必须绕过 TUN（绑物理接口/mark），否则回环；
// protect 失败必须 fail-closed 中止拨号，绝不裸连；DNS 不得绕隧道泄漏；
// IPv6 在仅 v4 隧道时 fail-closed。Windows(WFP/接口绑定) 与 macOS(NE 接口) 实机待验，
// 本 Harness 只验合同判定逻辑，不替代 PROBE-WFP-01..10 与 DNS 三阶段真实流量验收。

export const TUN_SUBNET = '198.18.0.0/15'; // 模拟 TUN 网段（benchmarking 段常用作 fake-ip/tun）
export const TUN_GATEWAY = '198.18.0.1';

function ipToInt(ip) { return ip.split('.').reduce((a, o) => ((a << 8) + Number(o)) >>> 0, 0); }
export function inTunSubnet(ip) {
  if (!/^\d+\.\d+\.\d+\.\d+$/.test(ip)) return false;
  const [base, bits] = TUN_SUBNET.split('/');
  const mask = bits === '0' ? 0 : (0xFFFFFFFF << (32 - Number(bits))) >>> 0;
  return (ipToInt(ip) & mask) === (ipToInt(base) & mask);
}

// Socket Protector 接口合同：protect(sock) -> {ok, bindIface?}；调用方必须在 connect 前调用，
// ok=false 必须中止拨号（fail-closed）。平台实现：Win=绑物理接口索引/WFP mark；mac=NE 接口绑定。
export class SimulatedProtector {
  constructor({ physicalIface = 'eth0', failMode = null } = {}) {
    this.physicalIface = physicalIface; this.failMode = failMode; this.calls = [];
  }
  protect(sock) {
    this.calls.push({ ...sock });
    if (this.failMode === 'error') return { ok: false, reason: 'protector-error' };
    if (this.failMode === 'no-physical-iface') return { ok: false, reason: 'no-physical-interface' };
    return { ok: true, bindIface: this.physicalIface };
  }
}

// 防回环判定：输入一次出站意图 + 当前路由视角，输出动作。
// routeIface: 若不做保护，路由表会把该流量送进哪个接口（'tun0'|'eth0'）
export function classifyOutbound({ destIp, destPort, proto = 'tcp', isProxyEndpoint = false,
                                   isDns = false, routeIface, tunUp = true, ipv6Tunnel = false }) {
  const isV6 = destIp.includes(':');
  if (isV6 && tunUp && !ipv6Tunnel && !isProxyEndpoint)
    return { action: 'block', reason: 'ipv6-no-tunnel-fail-closed' };
  if (destIp === TUN_GATEWAY || inTunSubnet(destIp))
    return isProxyEndpoint
      ? { action: 'block', reason: 'proxy-endpoint-inside-tun-subnet-loop' }
      : { action: 'allow-via-tun', reason: 'tun-internal-destination' };
  if (isProxyEndpoint) {
    // 引擎自身出站：路由若进 TUN 即回环，必须 protect 绑物理接口；已走物理口也仍须 protect 固化
    return { action: 'protect-bind-physical', reason: routeIface === 'tun0' ? 'would-loop-via-tun' : 'pin-physical-interface' };
  }
  if (isDns && tunUp && routeIface !== 'tun0')
    return { action: 'block', reason: 'dns-bypass-leak' };
  if (tunUp && routeIface !== 'tun0' && !isDns)
    return { action: 'block', reason: 'app-traffic-bypass-leak' };
  return { action: tunUp ? 'allow-via-tun' : 'allow-direct', reason: tunUp ? 'routed-into-tunnel' : 'tunnel-down' };
}

// 拨号器模拟：严格执行合同——protect-before-connect，失败中止，绝不裸连回退
export function dial({ protector, destIp, destPort, isProxyEndpoint, routeIface, tunUp = true, ipv6Tunnel = false }) {
  const decision = classifyOutbound({ destIp, destPort, isProxyEndpoint, routeIface, tunUp, ipv6Tunnel,
    isDns: destPort === 53 });
  if (decision.action === 'block') return { connected: false, decision };
  if (decision.action === 'protect-bind-physical') {
    const r = protector.protect({ destIp, destPort });
    if (!r.ok) return { connected: false, decision, protectResult: r, reason: 'protect-failed-fail-closed' };
    return { connected: true, via: r.bindIface, decision, protectResult: r };
  }
  return { connected: true, via: decision.action === 'allow-via-tun' ? 'tun0' : routeIface, decision };
}
