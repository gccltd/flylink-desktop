package engine

import (
	"regexp"
	"strings"
)

var (
	// key: value / key=value secrets in engine logs and YAML echoes.
	secretKVRe = regexp.MustCompile(`(?i)\b(password|passwd|secret|token|uuid|authorization|private[-_ ]?key|psk|auth)\b(\s*[:=]\s*|\s+)("[^"]*"|'[^']*'|\S+)`)
	// URL credentials scheme://user:pass@host
	urlCredRe = regexp.MustCompile(`([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\s]+@`)
	// Bearer tokens.
	bearerRe = regexp.MustCompile(`(?i)\bBearer\s+\S+`)
)

// Redact scrubs credential-shaped material from a log line. Engine
// stdout/stderr and helper operational logs pass through here; Grant
// tokens and config bytes are never logged in the first place, this is
// defence in depth for whatever the engine prints.
func Redact(line string, secrets ...string) string {
	out := line
	for _, s := range secrets {
		if s != "" {
			out = strings.ReplaceAll(out, s, "[redacted]")
		}
	}
	out = bearerRe.ReplaceAllString(out, "Bearer [redacted]")
	out = urlCredRe.ReplaceAllString(out, "$1[redacted]@")
	out = secretKVRe.ReplaceAllString(out, "$1$2[redacted]")
	return out
}
