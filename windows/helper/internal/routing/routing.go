// Package routing validates the split-routing (分流) surface of a
// staged Mihomo config projection on the privileged side. The
// client-side rule engine lives in shared-core
// (com.flylink.shared.core.routing) and the backend builds the
// engineConfig, but the helper must not trust either: a malformed
// rules block is rejected here, before the one-time Grant is
// consumed, with CONFIG_PROJECTION_INVALID instead of surfacing as
// an opaque Mihomo start failure after the Grant is burned.
//
// Scope is deliberately narrow and backward compatible:
//   - no `rules:` block: accepted (pre-split-routing projections);
//   - a `rules:` block: every line must be a well-formed Mihomo
//     rule with a known type and a sane target, and (unless the
//     config runs Mihomo's native global mode) the block must end
//     in MATCH, so a truncated projection cannot silently fall
//     through to Mihomo's implicit DIRECT;
//   - logic rules (AND/OR/NOT) pass with only shape checks, since
//     fully parsing them here would risk false rejections of valid
//     backend configs.
//
// This is a validator, not a second rule engine: mode semantics and
// the domestic-direct defaults live in shared-core and are
// documented in docs/SPLIT-ROUTING.md.
package routing

import (
	"fmt"
	"net/netip"
	"strings"
)

// Split modes carried by the config projection (wire names shared
// with shared-core SplitMode). Empty means a pre-split-routing
// projection and stays valid.
const (
	ModeGlobal = "global"
	ModeRule   = "rule"
	ModeAuto   = "auto"
)

// ValidSplitMode reports whether s is an acceptable projection
// splitMode value (empty = not carried by this projection).
func ValidSplitMode(s string) bool {
	switch s {
	case "", ModeGlobal, ModeRule, ModeAuto:
		return true
	}
	return false
}

const (
	maxRuleLines  = 20000
	maxRuleLength = 512
)

// knownRuleTypes is the Mihomo rule-type allowlist. An unknown type
// makes Mihomo refuse the whole config at start; rejecting it here
// keeps the failure pre-Grant and categorized. Keep in sync with
// Mihomo releases and shared-core RuleMatchType (a subset).
var knownRuleTypes = map[string]bool{
	"DOMAIN": true, "DOMAIN-SUFFIX": true, "DOMAIN-KEYWORD": true,
	"DOMAIN-REGEX": true, "DOMAIN-WILDCARD": true,
	"GEOSITE": true, "GEOIP": true,
	"IP-CIDR": true, "IP-CIDR6": true, "IP-SUFFIX": true,
	"IP-ASN": true, "SRC-IP-CIDR": true, "SRC-IP-SUFFIX": true,
	"SRC-GEOIP": true, "SRC-IP-ASN": true,
	"SRC-PORT": true, "DST-PORT": true, "IN-PORT": true,
	"PROCESS-NAME": true, "PROCESS-PATH": true,
	"PROCESS-NAME-REGEX": true, "PROCESS-PATH-REGEX": true,
	"IN-TYPE": true, "IN-USER": true, "IN-NAME": true,
	"NETWORK": true, "UID": true, "DSCP": true,
	"RULE-SET": true, "MATCH": true,
	"AND": true, "OR": true, "NOT": true, "SUB-RULE": true,
}

// ValidateEngineRules checks the `rules:` block (and the top-level
// `mode:` it interacts with) of a Mihomo YAML config. It parses
// only the small YAML subset projections actually use: top-level
// keys at column 0 and `- item` lines under `rules:`. Flow-style
// `rules: [...]` is left to Mihomo rather than false-rejected.
func ValidateEngineRules(engineConfig string) error {
	mode, rules, found, err := extractRules(engineConfig)
	if err != nil {
		return err
	}
	if !found {
		return nil
	}
	if len(rules) > maxRuleLines {
		return fmt.Errorf("rules: %d lines exceeds cap %d", len(rules), maxRuleLines)
	}
	for i, line := range rules {
		if err := validateRuleLine(line); err != nil {
			return fmt.Errorf("rules[%d]: %w", i, err)
		}
		if isMatchRule(line) && i != len(rules)-1 {
			return fmt.Errorf("rules[%d]: MATCH must be the last rule", i)
		}
	}
	if len(rules) > 0 && mode != "global" && !isMatchRule(rules[len(rules)-1]) {
		return fmt.Errorf("rules: last rule must be MATCH (mode %q would fall through to DIRECT)", mode)
	}
	return nil
}

func isMatchRule(line string) bool {
	return line == "MATCH" || strings.HasPrefix(line, "MATCH,")
}

// extractRules returns the top-level mode value, the unquoted rule
// lines and whether a block-style rules section was present.
func extractRules(config string) (mode string, rules []string, found bool, err error) {
	inRules := false
	for _, raw := range strings.Split(config, "\n") {
		line := strings.TrimRight(raw, " \t\r")
		trimmed := strings.TrimSpace(line)
		if trimmed == "" || strings.HasPrefix(trimmed, "#") {
			continue
		}
		indented := len(line) > 0 && (line[0] == ' ' || line[0] == '\t')
		if !indented {
			inRules = false
			key, value, ok := strings.Cut(line, ":")
			if !ok {
				continue
			}
			switch strings.TrimSpace(key) {
			case "mode":
				mode = strings.Trim(strings.TrimSpace(value), `"'`)
			case "rules":
				rest := strings.TrimSpace(value)
				if rest == "" {
					inRules = true
					found = true
				}
				// Inline flow form (rules: [...] / rules: []):
				// not block style; leave validation to Mihomo.
			}
			continue
		}
		if !inRules {
			continue
		}
		item, ok := strings.CutPrefix(trimmed, "-")
		if !ok {
			return mode, nil, found, fmt.Errorf("rules: expected '- <rule>' line, got %q", trimmed)
		}
		item = strings.TrimSpace(item)
		if item == "" {
			return mode, nil, found, fmt.Errorf("rules: empty rule line")
		}
		rules = append(rules, unquoteRule(item))
	}
	return mode, rules, found, nil
}

func unquoteRule(item string) string {
	if len(item) >= 2 {
		if (item[0] == '"' && item[len(item)-1] == '"') ||
			(item[0] == '\'' && item[len(item)-1] == '\'') {
			return item[1 : len(item)-1]
		}
	}
	// Plain scalar: a trailing YAML comment is not part of the rule.
	if i := strings.Index(item, " #"); i >= 0 {
		item = strings.TrimSpace(item[:i])
	}
	return item
}

func validateRuleLine(line string) error {
	if len(line) > maxRuleLength {
		return fmt.Errorf("rule exceeds %d chars", maxRuleLength)
	}
	for _, r := range line {
		if r < 0x20 || r == 0x7f {
			return fmt.Errorf("rule contains control character")
		}
	}
	parts := strings.Split(line, ",")
	typ := strings.TrimSpace(parts[0])
	if !knownRuleTypes[typ] {
		return fmt.Errorf("unknown rule type %q", typ)
	}
	// Logic rules embed commas/parentheses; shape-check only.
	if typ == "AND" || typ == "OR" || typ == "NOT" || typ == "SUB-RULE" {
		if len(parts) < 2 {
			return fmt.Errorf("%s rule has no target", typ)
		}
		return validateTarget(parts[len(parts)-1])
	}
	if typ == "MATCH" {
		if len(parts) != 2 {
			return fmt.Errorf("MATCH takes exactly one target")
		}
		return validateTarget(parts[1])
	}
	// TYPE,value,TARGET[,no-resolve]
	if len(parts) < 3 || len(parts) > 4 {
		return fmt.Errorf("%s rule must be TYPE,value,TARGET[,no-resolve]", typ)
	}
	value := strings.TrimSpace(parts[1])
	if value == "" {
		return fmt.Errorf("%s rule has empty value", typ)
	}
	if len(parts) == 4 && strings.TrimSpace(parts[3]) != "no-resolve" {
		return fmt.Errorf("unknown rule option %q", parts[3])
	}
	if err := validateTarget(parts[2]); err != nil {
		return err
	}
	switch typ {
	case "IP-CIDR", "IP-CIDR6", "SRC-IP-CIDR":
		prefix, err := netip.ParsePrefix(value)
		if err != nil {
			return fmt.Errorf("%s value %q is not a CIDR", typ, value)
		}
		if typ == "IP-CIDR6" && !prefix.Addr().Is6() {
			return fmt.Errorf("IP-CIDR6 value %q is not IPv6", value)
		}
		if typ == "IP-CIDR" && prefix.Addr().Is6() && !prefix.Addr().Is4In6() {
			return fmt.Errorf("IP-CIDR value %q is IPv6; use IP-CIDR6", value)
		}
	case "DOMAIN", "DOMAIN-SUFFIX":
		if !validDomainValue(value) {
			return fmt.Errorf("%s value %q is not a domain", typ, value)
		}
	}
	return nil
}

func validateTarget(raw string) error {
	target := strings.TrimSpace(raw)
	if target == "" {
		return fmt.Errorf("rule has empty target")
	}
	// Targets are outbound/group names (DIRECT, REJECT, PROXY, a
	// node name). Spaces are legal in group names; quotes and YAML
	// structural characters are not.
	if strings.ContainsAny(target, `"'#[]{}`) {
		return fmt.Errorf("rule target %q contains forbidden character", target)
	}
	return nil
}

func validDomainValue(v string) bool {
	v = strings.TrimPrefix(v, "*.")
	v = strings.TrimPrefix(v, ".")
	if v == "" || len(v) > 253 || strings.HasPrefix(v, ".") || strings.HasSuffix(v, ".") {
		return false
	}
	for _, label := range strings.Split(v, ".") {
		if label == "" || len(label) > 63 {
			return false
		}
		for _, r := range label {
			ok := (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') ||
				(r >= '0' && r <= '9') || r == '-' || r == '_'
			if !ok {
				return false
			}
		}
		if label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
	}
	return true
}
