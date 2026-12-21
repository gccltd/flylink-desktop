package engine

import (
	"strings"
	"testing"
)

const validLocalYAML = `mode: rule
log-level: warning
ipv6: false
tun:
  enable: true
  device: 'FlyLinkTun'
  stack: mixed
  auto-route: false
  auto-detect-interface: false
  dns-hijack:
    - 'any:53'
  strict-route: false
  mtu: 1400
dns:
  enable: true
  ipv6: false
  enhanced-mode: fake-ip
  fake-ip-range: '198.18.0.1/16'
  default-nameserver:
    - '1.1.1.1'
    - '8.8.8.8'
  nameserver:
    - 'https://1.1.1.1/dns-query'
    - 'https://8.8.8.8/dns-query'
proxies:
  - name: 'FlyLinkSubNode'
    type: 'trojan'
    server: '203.0.113.9'
    port: 443
    password: 'pw123'
    sni: 'tj.example.com'
    udp: true
proxy-groups:
  - name: 'PROXY'
    type: 'select'
    proxies:
      - 'FlyLinkSubNode'
rules:
  - "IP-CIDR,192.168.0.0/16,DIRECT,no-resolve"
  - "DOMAIN-SUFFIX,example.cn,DIRECT"
  - "MATCH,PROXY"
`

func validLocalProjection() Projection {
	return Projection{
		Version:      1,
		Endpoint:     "203.0.113.9",
		DNS:          []string{"1.1.1.1", "8.8.8.8"},
		Tun:          TunConfig{Name: "FlyLinkTun", Mode: "engine", Address4: "172.19.0.1/30", MTU: 1400},
		EngineConfig: validLocalYAML,
	}
}

func TestValidateLocalProjectionAcceptsGeneratedShape(t *testing.T) {
	if err := ValidateLocalProjection(validLocalProjection()); err != nil {
		t.Fatalf("valid local projection refused: %v", err)
	}
}

func TestValidateLocalProjectionRejectsAbuseSurface(t *testing.T) {
	cases := map[string]func(p *Projection){
		"external-controller": func(p *Projection) {
			p.EngineConfig += "external-controller: 127.0.0.1:9090\n"
		},
		"allow-lan top": func(p *Projection) {
			p.EngineConfig = "allow-lan: true\n" + p.EngineConfig
		},
		"script": func(p *Projection) {
			p.EngineConfig += "script:\n  code: evil\n"
		},
		"proxy-providers": func(p *Projection) {
			p.EngineConfig += "proxy-providers:\n  x:\n    type: http\n"
		},
		"listeners": func(p *Projection) {
			p.EngineConfig += "listeners:\n  - type: socks\n    port: 1080\n"
		},
		"dns listen": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"dns:\n  enable: true", "dns:\n  listen: 127.0.0.1:53\n  enable: true", 1)
		},
		"proxy dangerous key": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"    udp: true", "    udp: true\n    dialer-proxy: other", 1)
		},
		"second proxy": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig, "proxy-groups:",
				"  - name: 'Second'\n    type: 'ss'\n    server: '203.0.113.9'\n    port: 8388\nproxy-groups:", 1)
		},
		"server mismatch": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"server: '203.0.113.9'", "server: '198.51.100.7'", 1)
		},
		"hostname server": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"server: '203.0.113.9'", "server: 'tj.example.com'", 1)
		},
		"unknown type": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"type: 'trojan'", "type: 'socks5'", 1)
		},
		"non-proxy group": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"name: 'PROXY'", "name: 'GLOBAL'", 1)
		},
		"native global mode": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"mode: rule", "mode: global", 1)
		},
		"rule target other group": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				`"MATCH,PROXY"`, `"MATCH,OTHER"`, 1)
		},
		"match not last": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				`"DOMAIN-SUFFIX,example.cn,DIRECT"`, `"MATCH,PROXY"`, 1)
		},
		"no match fallback": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				`"MATCH,PROXY"`, `"DOMAIN-SUFFIX,example.com,PROXY"`, 1)
		},
		"auto-route true": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"auto-route: false", "auto-route: true", 1)
		},
		"private endpoint": func(p *Projection) {
			p.Endpoint = "192.168.1.1"
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"server: '203.0.113.9'", "server: '192.168.1.1'", 1)
		},
		"allowLan projection": func(p *Projection) { p.AllowLAN = true },
		"tab indentation": func(p *Projection) {
			p.EngineConfig = strings.Replace(p.EngineConfig,
				"  enable: true", "\tenable: true", 1)
		},
	}
	for name, mutate := range cases {
		p := validLocalProjection()
		mutate(&p)
		err := ValidateLocalProjection(p)
		if err == nil {
			t.Fatalf("%s: accepted, want refusal", name)
		}
		if CategoryOf(err) != CatLocalConfigInvalid {
			t.Fatalf("%s: category = %s, want %s", name, CategoryOf(err), CatLocalConfigInvalid)
		}
		if strings.Contains(err.Error(), "pw123") {
			t.Fatalf("%s: error leaked credential", name)
		}
	}
}
