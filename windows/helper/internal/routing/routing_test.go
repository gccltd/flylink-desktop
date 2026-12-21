package routing

import "testing"

const tunBlock = "tun:\n  enable: true\n  device: FlyLinkTun\n  auto-route: false\n"

func TestValidateEngineRulesAccepts(t *testing.T) {
	cases := map[string]string{
		"no rules block (pre-split projection)": tunBlock + "proxies: []\n",
		"auto projection": "mode: rule\n" + tunBlock + "rules:\n" +
			"  - \"IP-CIDR,192.168.0.0/16,DIRECT,no-resolve\"\n" +
			"  - \"DOMAIN-SUFFIX,cn,DIRECT\"\n" +
			"  - \"DOMAIN-SUFFIX,qq.com,DIRECT\"\n" +
			"  - 'MATCH,PROXY'\n",
		"global as single match": "mode: rule\nrules:\n  - MATCH,PROXY\n",
		"native global without match": "mode: global\nrules:\n" +
			"  - DOMAIN-SUFFIX,cn,DIRECT\n",
		"unquoted with comment": "mode: rule\nrules:\n" +
			"  - DOMAIN-SUFFIX,google.com,PROXY # foreign\n" +
			"  - MATCH,DIRECT\n",
		"process and geo": "mode: rule\nfind-process-mode: always\nrules:\n" +
			"  - PROCESS-NAME,WeChat.exe,DIRECT\n" +
			"  - GEOIP,CN,DIRECT,no-resolve\n" +
			"  - GEOSITE,cn,DIRECT\n" +
			"  - MATCH,PROXY\n",
		"logic rule passes shape check": "mode: rule\nrules:\n" +
			"  - AND,((DOMAIN-SUFFIX,a.com),(NETWORK,UDP)),DIRECT\n" +
			"  - MATCH,PROXY\n",
		"rule-set provider": "mode: rule\nrules:\n" +
			"  - RULE-SET,cn-direct,DIRECT\n  - MATCH,PROXY\n",
		"inline flow left to mihomo": "mode: rule\nrules: [MATCH,PROXY]\n",
		"rules after other blocks": tunBlock + "dns:\n  enable: true\n" +
			"mode: rule\nrules:\n  - MATCH,PROXY\n",
	}
	for name, cfg := range cases {
		if err := ValidateEngineRules(cfg); err != nil {
			t.Errorf("%s: unexpected error: %v", name, err)
		}
	}
}

func TestValidateEngineRulesRejects(t *testing.T) {
	cases := map[string]string{
		"unknown type": "mode: rule\nrules:\n  - BANANA,a.com,DIRECT\n  - MATCH,PROXY\n",
		"missing match falls to direct": "mode: rule\nrules:\n" +
			"  - DOMAIN-SUFFIX,cn,DIRECT\n",
		"match not last":   "mode: rule\nrules:\n  - MATCH,PROXY\n  - DOMAIN-SUFFIX,cn,DIRECT\n",
		"empty target":     "mode: rule\nrules:\n  - DOMAIN-SUFFIX,cn,\n  - MATCH,PROXY\n",
		"bad cidr":         "mode: rule\nrules:\n  - IP-CIDR,999.0.0.0/8,DIRECT\n  - MATCH,PROXY\n",
		"v6 in ip-cidr":    "mode: rule\nrules:\n  - IP-CIDR,fe80::/10,DIRECT\n  - MATCH,PROXY\n",
		"bad domain":       "mode: rule\nrules:\n  - DOMAIN-SUFFIX,-bad-.com,DIRECT\n  - MATCH,PROXY\n",
		"unknown option":   "mode: rule\nrules:\n  - GEOIP,CN,DIRECT,resolve-please\n  - MATCH,PROXY\n",
		"match with value": "mode: rule\nrules:\n  - MATCH,cn,PROXY\n",
		"not a list item":  "mode: rule\nrules:\n  DOMAIN-SUFFIX,cn,DIRECT\n",
		"empty rule":       "mode: rule\nrules:\n  -\n  - MATCH,PROXY\n",
	}
	for name, cfg := range cases {
		if err := ValidateEngineRules(cfg); err == nil {
			t.Errorf("%s: expected error, got nil", name)
		}
	}
}

func TestValidSplitMode(t *testing.T) {
	for _, ok := range []string{"", "global", "rule", "auto"} {
		if !ValidSplitMode(ok) {
			t.Errorf("ValidSplitMode(%q) = false", ok)
		}
	}
	for _, bad := range []string{"default", "GLOBAL", "direct", "banana"} {
		if ValidSplitMode(bad) {
			t.Errorf("ValidSplitMode(%q) = true", bad)
		}
	}
}
