package engine

import (
	"net/netip"
	"regexp"
	"strconv"
	"strings"
)

// Subscription-link mode (engine.startLocal): the client generates
// a single-node Projection locally from a user-pasted subscription.
// That content is third-party input entering a SYSTEM helper, so
// this validator is the security boundary: top-level engineConfig
// keys are whitelist-only, exactly one proxy of a whitelisted type
// whose server is pinned to the projection endpoint, one PROXY
// group, and split-routing rules whose targets are only
// PROXY/DIRECT/REJECT ending in MATCH (same rule validation as the
// account channel, routing.ValidateEngineRules). Anything else — external-controller,
// allow-lan, script, providers, listeners, extra proxies, unknown
// types — is refused whole. The account channel (engine.start,
// Grant mandatory) is untouched by this path.

const CatLocalConfigInvalid = "LOCAL_CONFIG_INVALID"

// CatEngineNotConfigured is the local channel's honest refusal when
// the engine session itself is not configured (the Grant channel
// keeps GRANT_NOT_CONFIGURED).
const CatEngineNotConfigured = "ENGINE_NOT_CONFIGURED"

var localTopKeys = map[string]bool{
	"mode": true, "log-level": true, "ipv6": true, "tun": true,
	"dns": true, "proxies": true, "proxy-groups": true, "rules": true,
	"find-process-mode": true, "sniffer": true,
}

var localProxyTypes = map[string]bool{
	"ss": true, "vless": true, "hysteria2": true, "tuic": true,
	"trojan": true, "vmess": true,
}

var localProxyKeys = map[string]bool{
	"name": true, "type": true, "server": true, "port": true,
	"udp": true, "ip-version": true, "tfo": true, "mptcp": true,
	"keep-alive-interval": true, "fast-open": true,
	"cipher": true, "password": true, "plugin": true,
	"plugin-opts": true, "udp-over-tcp": true,
	"udp-over-tcp-version": true,
	"uuid":                 true, "alterId": true, "flow": true, "tls": true,
	"servername": true, "sni": true, "skip-cert-verify": true,
	"fingerprint": true, "client-fingerprint": true, "alpn": true,
	"network": true, "ws-opts": true, "grpc-opts": true,
	"h2-opts": true, "http-opts": true, "reality-opts": true,
	"encryption": true, "packet-encoding": true, "xudp": true,
	"global-padding": true, "authenticated-length": true,
	"auth": true, "obfs": true, "obfs-password": true,
	"ports": true, "up": true, "down": true,
	"recv-window-conn": true, "recv-window": true,
	"disable-mtu-discovery": true,
	"congestion-controller": true, "udp-relay-mode": true,
	"reduce-rtt": true, "heartbeat-interval": true,
	"disable-sni": true, "request-timeout": true,
	"max-udp-relay-packet-size": true,
}

var localTunKeys = map[string]bool{
	"enable": true, "device": true, "stack": true,
	"auto-route": true, "auto-detect-interface": true,
	"dns-hijack": true, "strict-route": true, "mtu": true,
}

var localDnsKeys = map[string]bool{
	"enable": true, "ipv6": true, "enhanced-mode": true,
	"fake-ip-range": true, "default-nameserver": true,
	"nameserver": true, "fallback": true,
	"proxy-server-nameserver": true, "respect-rules": true,
	"use-hosts": true, "use-system-hosts": true,
	// Backend-projection parity (B5). Each is value-validated in
	// validateLocalDNSBlock: these keys steer resolution, so a
	// hostile subscription must not point them at LAN resolvers
	// (intranet DNS probing / rebinding) or unbounded lists.
	"direct-nameserver":               true,
	"direct-nameserver-follow-policy": true,
	"fake-ip-filter":                  true, "fake-ip-filter-mode": true,
	"nameserver-policy": true,
}

var localSnifferKeys = map[string]bool{
	"enable": true, "parse-pure-ip": true,
	"force-dns-mapping": true, "override-destination": true,
	"skip-domain": true, "skip-dst-address": true,
	"skip-src-address": true, "sniff": true,
}

var localSniffProtocolKeys = map[string]bool{
	"HTTP": true, "TLS": true, "QUIC": true,
}

// Rejected at any depth, even inside *-opts maps.
var localDangerousKeys = map[string]bool{
	"external-controller": true, "external-controller-tls": true,
	"external-ui": true, "external-ui-url": true,
	"allow-lan": true, "bind-address": true, "script": true,
	"proxy-providers": true, "rule-providers": true,
	"listeners": true, "socks-port": true, "mixed-port": true,
	"redir-port": true, "tproxy-port": true, "secret": true,
	"authentication": true, "skip-auth-prefixes": true,
	"lan-allowed-ips": true, "lan-disallowed-ips": true,
	"dialer-proxy": true, "interface-name": true,
	"routing-mark": true, "smux": true, "ss-opts": true,
	"listen": true,
}

var localNestedKeyShape = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

// --- minimal YAML subset (block/flow maps+lists, scalars) ----------

type yamlNode struct {
	scalar string
	isMap  bool
	isSeq  bool
	fields map[string]*yamlNode
	order  []string
	items  []*yamlNode
}

type yamlLine struct {
	indent  int
	content string
}

func yamlLinesOf(text string) []yamlLine {
	var out []yamlLine
	for _, raw := range strings.Split(text, "\n") {
		line := strings.TrimRight(raw, "\r")
		trimmed := strings.TrimSpace(line)
		if trimmed == "" || strings.HasPrefix(trimmed, "#") {
			continue
		}
		out = append(out, yamlLine{
			indent:  len(line) - len(strings.TrimLeft(line, " ")),
			content: trimmed,
		})
	}
	return out
}

type yamlParser struct {
	lines []yamlLine
	idx   int
}

func isYamlMapEntry(content string) bool {
	if strings.HasPrefix(content, "{") || strings.HasPrefix(content, "[") {
		return false
	}
	colon := strings.Index(content, ":")
	if colon <= 0 {
		return false
	}
	return colon+1 >= len(content) || content[colon+1] == ' '
}

func (p *yamlParser) parseBlock(indent int) *yamlNode {
	if p.idx >= len(p.lines) || p.lines[p.idx].indent < indent {
		return nil
	}
	first := p.lines[p.idx]
	switch {
	case first.content == "-" || strings.HasPrefix(first.content, "- "):
		return p.parseSeq(first.indent)
	case isYamlMapEntry(first.content):
		return p.parseMap(first.indent)
	default:
		p.idx++
		return parseYamlInline(first.content)
	}
}

func (p *yamlParser) parseSeq(indent int) *yamlNode {
	node := &yamlNode{isSeq: true}
	for p.idx < len(p.lines) {
		line := p.lines[p.idx]
		if line.indent != indent ||
			!(line.content == "-" || strings.HasPrefix(line.content, "- ")) {
			break
		}
		rest := strings.TrimSpace(strings.TrimPrefix(line.content, "-"))
		switch {
		case rest == "":
			p.idx++
			if item := p.parseBlock(indent + 1); item != nil {
				node.items = append(node.items, item)
			}
		case isYamlMapEntry(rest):
			p.lines[p.idx] = yamlLine{indent: indent + 2, content: rest}
			if item := p.parseMap(indent + 2); item != nil {
				node.items = append(node.items, item)
			}
		default:
			p.idx++
			if item := parseYamlInline(rest); item != nil {
				node.items = append(node.items, item)
			}
		}
		if len(node.items) > 1024 {
			break
		}
	}
	return node
}

func (p *yamlParser) parseMap(indent int) *yamlNode {
	node := &yamlNode{isMap: true, fields: map[string]*yamlNode{}}
	for p.idx < len(p.lines) {
		line := p.lines[p.idx]
		if line.indent != indent || !isYamlMapEntry(line.content) {
			break
		}
		colon := strings.Index(line.content, ":")
		key := strings.Trim(strings.TrimSpace(line.content[:colon]), `"'`)
		rest := strings.TrimSpace(line.content[colon+1:])
		p.idx++
		var value *yamlNode
		switch {
		case rest != "":
			value = parseYamlInline(rest)
		case p.idx < len(p.lines) && p.lines[p.idx].indent > indent:
			value = p.parseBlock(p.lines[p.idx].indent)
		case p.idx < len(p.lines) && p.lines[p.idx].indent == indent &&
			(p.lines[p.idx].content == "-" ||
				strings.HasPrefix(p.lines[p.idx].content, "- ")):
			value = p.parseSeq(indent)
		default:
			value = &yamlNode{scalar: ""}
		}
		if key != "" && value != nil {
			if _, dup := node.fields[key]; !dup {
				node.fields[key] = value
				node.order = append(node.order, key)
			}
		}
	}
	return node
}

type flowParser struct {
	text string
	pos  int
}

func parseYamlInline(text string) *yamlNode {
	t := strings.TrimSpace(text)
	if t == "" {
		return &yamlNode{scalar: ""}
	}
	// Anchors, aliases, tags and block scalars are refused.
	if strings.HasPrefix(t, "&") || strings.HasPrefix(t, "*") ||
		strings.HasPrefix(t, "!") || t == "|" || t == ">" ||
		strings.HasPrefix(t, "|-") || strings.HasPrefix(t, ">-") {
		return nil
	}
	f := &flowParser{text: t}
	node := f.parseValue()
	if node == nil || !f.atEnd() {
		return nil
	}
	return node
}

func (f *flowParser) atEnd() bool {
	f.skipSpaces()
	return f.pos >= len(f.text)
}

func (f *flowParser) skipSpaces() {
	for f.pos < len(f.text) && f.text[f.pos] == ' ' {
		f.pos++
	}
	if f.pos > 0 && f.pos < len(f.text) && f.text[f.pos] == '#' &&
		f.text[f.pos-1] == ' ' {
		f.pos = len(f.text)
	}
}

func (f *flowParser) parseValue() *yamlNode {
	f.skipSpaces()
	if f.pos >= len(f.text) {
		return &yamlNode{scalar: ""}
	}
	switch f.text[f.pos] {
	case '{':
		return f.parseFlowMap()
	case '[':
		return f.parseFlowSeq()
	case '"', '\'':
		if s, ok := f.parseQuoted(); ok {
			return &yamlNode{scalar: s}
		}
		return nil
	default:
		start := f.pos
		for f.pos < len(f.text) && f.text[f.pos] != ',' &&
			f.text[f.pos] != '}' && f.text[f.pos] != ']' {
			f.pos++
		}
		value := strings.TrimSpace(f.text[start:f.pos])
		if i := strings.Index(value, " #"); i >= 0 {
			value = strings.TrimSpace(value[:i])
		}
		return &yamlNode{scalar: value}
	}
}

func (f *flowParser) parseFlowMap() *yamlNode {
	f.pos++
	node := &yamlNode{isMap: true, fields: map[string]*yamlNode{}}
	for {
		f.skipSpaces()
		if f.pos < len(f.text) && f.text[f.pos] == '}' {
			f.pos++
			return node
		}
		var key string
		if f.pos < len(f.text) && (f.text[f.pos] == '"' || f.text[f.pos] == '\'') {
			s, ok := f.parseQuoted()
			if !ok {
				return nil
			}
			key = s
		} else {
			start := f.pos
			for f.pos < len(f.text) && f.text[f.pos] != ':' &&
				f.text[f.pos] != ',' && f.text[f.pos] != '}' {
				f.pos++
			}
			key = strings.TrimSpace(f.text[start:f.pos])
		}
		f.skipSpaces()
		if f.pos >= len(f.text) || f.text[f.pos] != ':' {
			return nil
		}
		f.pos++
		value := f.parseValue()
		if value == nil {
			return nil
		}
		if key != "" {
			if _, dup := node.fields[key]; !dup {
				node.fields[key] = value
				node.order = append(node.order, key)
			}
		}
		f.skipSpaces()
		if f.pos < len(f.text) && f.text[f.pos] == ',' {
			f.pos++
		} else if f.pos >= len(f.text) || f.text[f.pos] != '}' {
			return nil
		}
	}
}

func (f *flowParser) parseFlowSeq() *yamlNode {
	f.pos++
	node := &yamlNode{isSeq: true}
	for {
		f.skipSpaces()
		if f.pos < len(f.text) && f.text[f.pos] == ']' {
			f.pos++
			return node
		}
		value := f.parseValue()
		if value == nil {
			return nil
		}
		node.items = append(node.items, value)
		f.skipSpaces()
		if f.pos < len(f.text) && f.text[f.pos] == ',' {
			f.pos++
		} else if f.pos >= len(f.text) || f.text[f.pos] != ']' {
			return nil
		}
	}
}

func (f *flowParser) parseQuoted() (string, bool) {
	quote := f.text[f.pos]
	f.pos++
	var sb strings.Builder
	for f.pos < len(f.text) {
		c := f.text[f.pos]
		switch {
		case quote == '"' && c == '\\' && f.pos+1 < len(f.text):
			next := f.text[f.pos+1]
			switch next {
			case 'n':
				sb.WriteByte('\n')
			case 't':
				sb.WriteByte('\t')
			default:
				sb.WriteByte(next)
			}
			f.pos += 2
		case c == quote:
			if quote == '\'' && f.pos+1 < len(f.text) && f.text[f.pos+1] == '\'' {
				sb.WriteByte('\'')
				f.pos += 2
			} else {
				f.pos++
				return sb.String(), true
			}
		default:
			sb.WriteByte(c)
			f.pos++
		}
	}
	return "", false
}

// --- validation ------------------------------------------------------

func localFail(format string, args ...any) error {
	return failf(CatLocalConfigInvalid, format, args...)
}

func scalarOf(node *yamlNode, key string) (string, bool) {
	if node == nil || !node.isMap {
		return "", false
	}
	v, ok := node.fields[key]
	if !ok || v.isMap || v.isSeq {
		return "", false
	}
	return v.scalar, true
}

// scalarField distinguishes absent from present-but-not-a-
// scalar. scalarOf alone conflates them, so a seq/map value
// for a boolean/enum key (respect-rules: [true]) read as
// "absent" and was waved through to Mihomo; every validated
// scalar key must reject the non-scalar shape explicitly.
func scalarField(node *yamlNode, key string) (value string,
	present, isScalar bool) {
	if node == nil || !node.isMap {
		return "", false, false
	}
	v, ok := node.fields[key]
	if !ok {
		return "", false, false
	}
	if v.isMap || v.isSeq {
		return "", true, false
	}
	return v.scalar, true, true
}

// checkBoolField validates an optional boolean key: absent
// is fine, present must be the scalar true/false.
func checkBoolField(node *yamlNode, section, key string) error {
	v, present, isScalar := scalarField(node, key)
	if !present {
		return nil
	}
	if !isScalar || (v != "true" && v != "false") {
		return localFail("%s.%s must be boolean", section, key)
	}
	return nil
}

// checkEnumField validates an optional enum key likewise.
func checkEnumField(node *yamlNode, section, key string,
	allowed ...string) error {
	v, present, isScalar := scalarField(node, key)
	if !present {
		return nil
	}
	if isScalar {
		for _, a := range allowed {
			if v == a {
				return nil
			}
		}
	}
	return localFail("%s.%s %q not allowed", section, key, v)
}

func checkNested(node *yamlNode, depth int) error {
	if depth > 4 {
		return localFail("config nesting too deep")
	}
	switch {
	case node.isMap:
		for _, key := range node.order {
			// nameserver-policy keys are domain patterns
			// (+.lan); everything else keeps the plain shape.
			if localDangerousKeys[key] ||
				(!localNestedKeyShape.MatchString(key) &&
					!localDomainPattern.MatchString(key)) {
				return localFail("key %q not allowed", key)
			}
			if err := checkNested(node.fields[key], depth+1); err != nil {
				return err
			}
		}
	case node.isSeq:
		if len(node.items) > 32 {
			return localFail("list too long")
		}
		for _, item := range node.items {
			if err := checkNested(item, depth+1); err != nil {
				return err
			}
		}
	default:
		if len(node.scalar) > 4096 {
			return localFail("scalar too long")
		}
		for _, r := range node.scalar {
			if r < 0x20 && r != '\t' {
				return localFail("control character in scalar")
			}
		}
	}
	return nil
}

func checkSectionKeys(node *yamlNode, allowed map[string]bool, section string) error {
	if node == nil || !node.isMap {
		return localFail("%s must be a map", section)
	}
	for _, key := range node.order {
		if !allowed[key] {
			return localFail("%s key %q not allowed", section, key)
		}
	}
	return checkNested(node, 0)
}

// nonPublicPrefixes are the special-purpose ranges that are
// not globally reachable unicast (IANA special-purpose
// registries): documentation TEST-NETs, benchmarking
// 198.18/15 (also the fake-ip range -- a resolver or node
// there is Mihomo's own synthetic space), CGNAT, protocol
// assignments, deprecated relays, discard/documentation/
// ORCHID/Teredo/6to4/NAT64 IPv6, and the reserved tail.
// netip's IsPrivate/IsGlobalUnicast do not cover these, so
// they are pinned explicitly: a hostile subscription must
// not steer resolution or the node endpoint at anything but
// a genuinely public address.
var nonPublicPrefixes = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("192.88.99.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"),
	netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("64:ff9b::/96"),
	netip.MustParsePrefix("64:ff9b:1::/48"),
	netip.MustParsePrefix("100::/64"),
	netip.MustParsePrefix("2001::/32"),
	netip.MustParsePrefix("2001:2::/48"),
	netip.MustParsePrefix("2001:db8::/32"),
	netip.MustParsePrefix("2001:10::/28"),
	netip.MustParsePrefix("2001:20::/28"),
	netip.MustParsePrefix("2002::/16"),
}

// isPublicAddr reports whether addr is a genuinely public
// unicast literal: no zone (fe80::1%eth0 style scoped
// forms), no IPv4-in-IPv6 mapped form (ambiguity between
// validators), no private/loopback/link-local/multicast,
// and none of the special-purpose ranges above. IPv6 must
// additionally sit in the global unicast block 2000::/3.
func isPublicAddr(addr netip.Addr) bool {
	if !addr.IsValid() || addr.Zone() != "" || addr.Is4In6() {
		return false
	}
	if addr.IsUnspecified() || addr.IsLoopback() ||
		addr.IsPrivate() || addr.IsLinkLocalUnicast() ||
		addr.IsLinkLocalMulticast() || addr.IsMulticast() {
		return false
	}
	if addr.Is6() &&
		!netip.MustParsePrefix("2000::/3").Contains(addr) {
		return false
	}
	for _, prefix := range nonPublicPrefixes {
		if prefix.Contains(addr) {
			return false
		}
	}
	return true
}

// scalarList flattens a yaml seq node (or a lone scalar) to strings.
func scalarList(node *yamlNode) ([]string, bool) {
	if node == nil {
		return nil, false
	}
	if node.isSeq {
		out := make([]string, 0, len(node.items))
		for _, item := range node.items {
			if item.isMap || item.isSeq {
				return nil, false
			}
			out = append(out, item.scalar)
		}
		return out, true
	}
	if node.isMap {
		return nil, false
	}
	return []string{node.scalar}, true
}

var localDomainPattern = regexp.MustCompile(
	`^(\+\.|\*\.)?[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*$`)

// validateLocalDNSBlock pins the value shapes of the parity DNS
// keys. direct-nameserver / nameserver-policy resolvers must be
// public IP literals (or rcode://success/refused in policy): a
// hostname would need bootstrap resolution, and a private/
// loopback address would let a hostile subscription make Mihomo
// probe intranet DNS. proxy-server-nameserver (the respect-rules
// bootstrap, backend #1185) gets the same public-IP pinning and
// may only carry the #DIRECT pin: any other #group suffix would
// route node bootstrap resolution through a proxy group.
func validateLocalDNSBlock(dns *yamlNode) error {
	// Scalar boolean keys reject seq/map shapes like every
	// other validated scalar (enable: [true] read as absent
	// before and was waved through to Mihomo).
	for _, key := range []string{
		"enable", "ipv6", "use-hosts", "use-system-hosts",
		"respect-rules",
	} {
		if err := checkBoolField(dns, "dns", key); err != nil {
			return err
		}
	}
	if node, ok := dns.fields["fake-ip-range"]; ok {
		v, present, isScalar := scalarField(dns, "fake-ip-range")
		_ = node
		prefix, err := netip.ParsePrefix(v)
		if !present || !isScalar || err != nil ||
			!netip.MustParsePrefix("198.18.0.0/15").
				Contains(prefix.Addr()) ||
			prefix.Bits() < 15 {
			return localFail(
				"dns.fake-ip-range must be a prefix inside 198.18.0.0/15")
		}
	}
	// nameserver / default-nameserver / fallback steer
	// resolution exactly like the parity keys, so they get
	// the same pinning: public IP literals or
	// https://<public IP>/dns-query, at most a #DIRECT pin.
	// A hostname would need bootstrap resolution and a
	// private/loopback address would let a hostile
	// subscription probe intranet DNS. The generated forms
	// (default 1.1.1.1/8.8.8.8, nameserver DoH on those IPs)
	// pass unchanged.
	for _, key := range []string{
		"default-nameserver", "nameserver", "fallback",
	} {
		node, ok := dns.fields[key]
		if !ok {
			continue
		}
		servers, ok := scalarList(node)
		if !ok || len(servers) == 0 || len(servers) > 8 {
			return localFail(
				"dns.%s must be 1-8 public IP resolvers", key)
		}
		for _, server := range servers {
			if !validBootstrapResolver(server) {
				return localFail(
					"dns.%s must be public IP literals "+
						"(optionally https://IP/dns-query) "+
						"with at most a #DIRECT pin", key)
			}
		}
	}
	if node, ok := dns.fields["proxy-server-nameserver"]; ok {
		servers, ok := scalarList(node)
		if !ok || len(servers) == 0 || len(servers) > 4 {
			return localFail(
				"dns.proxy-server-nameserver must be 1-4 public IP resolvers")
		}
		for _, server := range servers {
			if !validBootstrapResolver(server) {
				return localFail(
					"dns.proxy-server-nameserver must be public IP literals " +
						"(optionally https://IP/dns-query) with at most a #DIRECT pin")
			}
		}
	}
	if node, ok := dns.fields["direct-nameserver"]; ok {
		servers, ok := scalarList(node)
		if !ok || len(servers) == 0 || len(servers) > 4 {
			return localFail("dns.direct-nameserver must be 1-4 public IP literals")
		}
		for _, server := range servers {
			addr, err := netip.ParseAddr(server)
			if err != nil || !isPublicAddr(addr) {
				return localFail("dns.direct-nameserver must be public IP literals only")
			}
		}
	}
	if err := checkBoolField(dns, "dns",
		"direct-nameserver-follow-policy"); err != nil {
		return err
	}
	if err := checkEnumField(dns, "dns", "fake-ip-filter-mode",
		"blacklist", "whitelist", "rule"); err != nil {
		return err
	}
	if node, ok := dns.fields["fake-ip-filter"]; ok {
		patterns, ok := scalarList(node)
		if !ok || len(patterns) > 32 {
			return localFail("dns.fake-ip-filter must be a list of at most 32 patterns")
		}
		for _, pattern := range patterns {
			if len(pattern) > 128 || !localDomainPattern.MatchString(pattern) {
				return localFail("dns.fake-ip-filter pattern not allowed")
			}
		}
	}
	if node, ok := dns.fields["nameserver-policy"]; ok {
		if !node.isMap || len(node.order) > 32 {
			return localFail("dns.nameserver-policy must be a map of at most 32 entries")
		}
		for _, key := range node.order {
			if len(key) > 128 || !localDomainPattern.MatchString(key) {
				return localFail("dns.nameserver-policy key not allowed")
			}
			servers, ok := scalarList(node.fields[key])
			if !ok || len(servers) == 0 || len(servers) > 4 {
				return localFail("dns.nameserver-policy values must be 1-4 resolvers")
			}
			for _, server := range servers {
				// rcode://success is the generated form (empty
				// NOERROR, #1185); refused stays accepted so an
				// older GUI projection is not refused whole.
				if server == "rcode://success" ||
					server == "rcode://refused" {
					continue
				}
				addr, err := netip.ParseAddr(server)
				if err != nil || !isPublicAddr(addr) {
					return localFail(
						"dns.nameserver-policy resolvers must be public IP literals or rcode://success")
				}
			}
		}
	}
	return nil
}

// validBootstrapResolver accepts exactly the generated
// proxy-server-nameserver shapes: a public IP literal, or
// https://<public IP>/dns-query, each with an optional #DIRECT
// pin and nothing else (no hostname, no private address, no
// other proxy-group pin, no extra path/query).
func validBootstrapResolver(server string) bool {
	s := strings.TrimSuffix(server, "#DIRECT")
	if strings.Contains(s, "#") {
		return false
	}
	if strings.HasPrefix(s, "https://") {
		rest := strings.TrimPrefix(s, "https://")
		host, found := strings.CutSuffix(rest, "/dns-query")
		if !found {
			return false
		}
		s = host
	} else if strings.Contains(s, "://") || strings.Contains(s, "/") {
		return false
	}
	addr, err := netip.ParseAddr(s)
	return err == nil && isPublicAddr(addr)
}

func validateLocalSniffer(sniffer *yamlNode) error {
	for _, key := range []string{
		"enable", "parse-pure-ip", "force-dns-mapping", "override-destination",
	} {
		if err := checkBoolField(sniffer, "sniffer", key); err != nil {
			return err
		}
	}
	if node, ok := sniffer.fields["skip-domain"]; ok {
		patterns, ok := scalarList(node)
		if !ok || len(patterns) > 32 {
			return localFail("sniffer.skip-domain must be a list of at most 32 patterns")
		}
		for _, pattern := range patterns {
			if len(pattern) > 128 || !localDomainPattern.MatchString(pattern) {
				return localFail("sniffer.skip-domain pattern not allowed")
			}
		}
	}
	for _, key := range []string{"skip-dst-address", "skip-src-address"} {
		node, ok := sniffer.fields[key]
		if !ok {
			continue
		}
		prefixes, ok := scalarList(node)
		if !ok || len(prefixes) > 32 {
			return localFail("sniffer.%s must be a list of at most 32 prefixes", key)
		}
		for _, text := range prefixes {
			if _, err := netip.ParsePrefix(text); err != nil {
				if _, err := netip.ParseAddr(text); err != nil {
					return localFail("sniffer.%s entry must be an IP or prefix", key)
				}
			}
		}
	}
	if node, ok := sniffer.fields["sniff"]; ok {
		if !node.isMap {
			return localFail("sniffer.sniff must be a map")
		}
		for _, proto := range node.order {
			if !localSniffProtocolKeys[proto] {
				return localFail("sniffer.sniff protocol %q not allowed", proto)
			}
			entry := node.fields[proto]
			if !entry.isMap {
				return localFail("sniffer.sniff.%s must be a map", proto)
			}
			for _, key := range entry.order {
				if key != "ports" && key != "override-destination" {
					return localFail("sniffer.sniff.%s key %q not allowed", proto, key)
				}
			}
			if portsNode, ok := entry.fields["ports"]; ok {
				ports, ok := scalarList(portsNode)
				if !ok || len(ports) == 0 || len(ports) > 8 {
					return localFail("sniffer.sniff.%s ports must be 1-8 entries", proto)
				}
				for _, port := range ports {
					if !validPortOrRange(port) {
						return localFail("sniffer.sniff.%s port %q not allowed", proto, port)
					}
				}
			}
		}
	}
	return nil
}

func validPortOrRange(text string) bool {
	parts := strings.Split(text, "-")
	if len(parts) > 2 {
		return false
	}
	prev := 0
	for _, part := range parts {
		n, err := strconv.Atoi(part)
		if err != nil || n < 1 || n > 65535 || n < prev {
			return false
		}
		prev = n
	}
	return true
}

// ValidateLocalProjection enforces the startLocal shape on top of
// ParseProjection's generic checks. It never logs config content;
// error details name keys only, never values with credentials.
func ValidateLocalProjection(p Projection) error {
	if len(p.EngineConfig) > 256<<10 {
		return localFail("engineConfig too large for local channel")
	}
	if p.AllowLAN {
		return localFail("allowLan must be false on local channel")
	}
	if p.Tun.Name != DefaultTunName || p.Tun.Mode != "engine" {
		return localFail("tun must be %s/engine", DefaultTunName)
	}
	if p.Tun.Address4 != "172.19.0.1/30" || p.Tun.Address6 != "" {
		return localFail("tun address must be 172.19.0.1/30")
	}
	endpoint, err := netip.ParseAddr(p.Endpoint)
	if err != nil || !isPublicAddr(endpoint) {
		return localFail("endpoint must be a public IP literal")
	}
	for _, d := range p.DNS {
		addr, err := netip.ParseAddr(d)
		if err != nil || !isPublicAddr(addr) {
			return localFail("dns server must be a public IP literal")
		}
	}
	if strings.Contains(p.EngineConfig, "\t") {
		return localFail("tabs are not allowed")
	}
	lines := yamlLinesOf(p.EngineConfig)
	if len(lines) == 0 {
		return localFail("engineConfig empty")
	}
	parser := &yamlParser{lines: lines}
	root := parser.parseBlock(0)
	if root == nil || !root.isMap || parser.idx != len(lines) {
		return localFail("engineConfig is not a plain map")
	}
	for _, key := range root.order {
		if !localTopKeys[key] {
			return localFail("top-level key %q not allowed", key)
		}
	}
	// Split routing contract: mode: rule always (global is
	// MATCH,PROXY); Mihomo native global would route through the
	// GLOBAL selector whose default can be DIRECT.
	if mode, _ := scalarOf(root, "mode"); mode != "rule" {
		return localFail("mode must be rule")
	}
	if err := checkBoolField(root, "config", "ipv6"); err != nil {
		return err
	}
	if err := checkEnumField(root, "config", "find-process-mode",
		"always"); err != nil {
		return err
	}
	if err := checkEnumField(root, "config", "log-level",
		"silent", "error", "warning", "info"); err != nil {
		return err
	}
	// tun
	tun := root.fields["tun"]
	if err := checkSectionKeys(tun, localTunKeys, "tun"); err != nil {
		return err
	}
	if v, _ := scalarOf(tun, "enable"); v != "true" {
		return localFail("tun.enable must be true")
	}
	if v, _ := scalarOf(tun, "device"); v != DefaultTunName {
		return localFail("tun.device must be %s", DefaultTunName)
	}
	if v, _ := scalarOf(tun, "auto-route"); v != "false" {
		return localFail("tun.auto-route must be false")
	}
	if err := checkEnumField(tun, "tun", "stack",
		"mixed", "system", "gvisor"); err != nil {
		return err
	}
	if hijack, ok := tun.fields["dns-hijack"]; ok {
		if !hijack.isSeq {
			return localFail("tun.dns-hijack must be a list")
		}
		for _, item := range hijack.items {
			switch item.scalar {
			case "any:53", "tcp://any:53", "udp://any:53":
			default:
				return localFail("tun.dns-hijack entry not allowed")
			}
		}
	}
	// dns (no listen key: checkSectionKeys rejects it)
	if dns := root.fields["dns"]; dns != nil {
		if err := checkSectionKeys(dns, localDnsKeys, "dns"); err != nil {
			return err
		}
		if err := checkEnumField(dns, "dns", "enhanced-mode",
			"fake-ip", "redir-host", "normal"); err != nil {
			return err
		}
		if err := validateLocalDNSBlock(dns); err != nil {
			return err
		}
	}
	// sniffer (backend parity): shape-pinned, no listener/control
	// surface; skip lists are capped and entries shape-checked.
	if sniffer := root.fields["sniffer"]; sniffer != nil {
		if err := checkSectionKeys(sniffer, localSnifferKeys, "sniffer"); err != nil {
			return err
		}
		if err := validateLocalSniffer(sniffer); err != nil {
			return err
		}
	}
	// proxies: exactly one, whitelisted type/keys, pinned server.
	proxies := root.fields["proxies"]
	if proxies == nil || !proxies.isSeq || len(proxies.items) != 1 {
		return localFail("exactly one proxy is required")
	}
	proxy := proxies.items[0]
	if !proxy.isMap {
		return localFail("proxy must be a map")
	}
	for _, key := range proxy.order {
		if !localProxyKeys[key] {
			return localFail("proxy key %q not allowed", key)
		}
	}
	if err := checkNested(proxy, 0); err != nil {
		return err
	}
	proxyName, _ := scalarOf(proxy, "name")
	if proxyName == "" || len(proxyName) > 64 {
		return localFail("proxy name missing or too long")
	}
	proxyType, _ := scalarOf(proxy, "type")
	if !localProxyTypes[proxyType] {
		return localFail("proxy type %q not allowed", proxyType)
	}
	server, _ := scalarOf(proxy, "server")
	serverAddr, err := netip.ParseAddr(server)
	if err != nil || serverAddr != endpoint {
		return localFail("proxy server must be pinned to the endpoint IP")
	}
	portText, _ := scalarOf(proxy, "port")
	port, err := strconv.Atoi(portText)
	if err != nil || port < 1 || port > 65535 {
		return localFail("proxy port invalid")
	}
	// proxy-groups: exactly the PROXY select group for that proxy.
	groups := root.fields["proxy-groups"]
	if groups == nil || !groups.isSeq || len(groups.items) != 1 {
		return localFail("exactly one proxy group is required")
	}
	group := groups.items[0]
	if !group.isMap {
		return localFail("proxy group must be a map")
	}
	for _, key := range group.order {
		switch key {
		case "name", "type", "proxies":
		default:
			return localFail("proxy-group key %q not allowed", key)
		}
	}
	if v, _ := scalarOf(group, "name"); v != "PROXY" {
		return localFail("proxy group must be PROXY")
	}
	if v, _ := scalarOf(group, "type"); v != "select" {
		return localFail("proxy group type must be select")
	}
	members := group.fields["proxies"]
	if members == nil || !members.isSeq || len(members.items) != 1 ||
		members.items[0].scalar != proxyName {
		return localFail("proxy group must contain exactly the proxy")
	}
	// rules: split-routing lines, targets only PROXY/DIRECT/REJECT,
	// MATCH last. Shape validation is shared with the account
	// channel (routing.ValidateEngineRules, run in ParseProjection);
	// here we additionally pin the target set so a subscription can
	// never route to an undefined group or DIRECT-by-typo.
	rules := root.fields["rules"]
	if rules == nil || !rules.isSeq || len(rules.items) == 0 ||
		len(rules.items) > 512 {
		return localFail("rules must be a non-empty list")
	}
	for i, item := range rules.items {
		line := strings.TrimSpace(item.scalar)
		parts := strings.Split(line, ",")
		if len(parts) < 2 {
			return localFail("rule %d malformed", i)
		}
		target := parts[len(parts)-1]
		if target == "no-resolve" && len(parts) >= 3 {
			target = parts[len(parts)-2]
		}
		switch target {
		case "PROXY", "DIRECT", "REJECT":
		default:
			return localFail("rule %d target not allowed", i)
		}
		isMatch := parts[0] == "MATCH"
		if isMatch && i != len(rules.items)-1 {
			return localFail("MATCH must be the last rule")
		}
		if !isMatch && i == len(rules.items)-1 {
			return localFail("last rule must be MATCH")
		}
	}
	return nil
}
