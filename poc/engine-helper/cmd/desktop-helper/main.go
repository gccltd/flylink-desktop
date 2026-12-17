// desktop-helper: minimal pure-Go desktop engine entry (Phase2 POC).
// IPC-02 shape: inherited stdin/stdout JSON lines only, NO listening
// socket/pipe name, config by hash-checked inline payload, no path/cmd/url
// parameters. Real Mihomo embedding + Wintun session are Windows steps.
package main

import (
	"bufio"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"strings"
)

type msg struct {
	V         int             `json:"v"`
	ID        string          `json:"id"`
	Type      string          `json:"type"`
	SessionID string          `json:"sessionId"`
	Payload   json.RawMessage `json:"payload"`
}

var allowed = map[string]bool{"engine.hello": true, "engine.config": true,
	"engine.health": true, "engine.stop": true, "engine.diagnostics": true}

func main() {
	if len(os.Args) > 1 {
		fmt.Fprintln(os.Stderr, "no CLI args accepted (config/grant never via argv)")
		os.Exit(2)
	}
	enc := json.NewEncoder(os.Stdout)
	sc := bufio.NewScanner(os.Stdin)
	sc.Buffer(make([]byte, 64<<10), 64<<10)
	helloed, session := false, ""
	for sc.Scan() {
		var m msg
		reply := func(ok bool, code string, payload any) {
			r := map[string]any{"v": 1, "id": m.ID, "type": m.Type + ".result",
				"sessionId": m.SessionID, "ok": ok, "payload": payload}
			if code != "" {
				r["error"] = map[string]any{"code": code}
			}
			enc.Encode(r)
		}
		if json.Unmarshal(sc.Bytes(), &m) != nil || m.ID == "" {
			reply(false, "IPC_BAD_REQUEST", nil)
			continue
		}
		if m.V != 1 {
			reply(false, "IPC_VERSION_UNSUPPORTED", nil)
			continue
		}
		if !allowed[m.Type] {
			reply(false, "IPC_UNKNOWN_TYPE", nil)
			continue
		}
		low := strings.ToLower(string(m.Payload))
		if strings.Contains(low, `"path"`) || strings.Contains(low, `"command"`) || strings.Contains(low, `"url"`) {
			reply(false, "IPC_BAD_REQUEST", nil)
			continue
		}
		switch m.Type {
		case "engine.hello":
			helloed, session = true, m.SessionID
			reply(true, "", map[string]any{"engine": "flylink-desktop-helper-poc",
				"capabilities": []string{"tun-wintun-by-name", "ipc02-stdin"}, "job": jobDescription()})
		case "engine.config":
			if !helloed || m.SessionID != session {
				reply(false, "IPC_UNAUTHORIZED", nil)
				continue
			}
			var p struct {
				SHA256 string `json:"sha256"`
				Body   string `json:"body"`
			}
			json.Unmarshal(m.Payload, &p)
			sum := sha256.Sum256([]byte(p.Body))
			if hex.EncodeToString(sum[:]) != strings.ToLower(p.SHA256) {
				reply(false, "CONFIG_DIGEST_MISMATCH", nil)
				continue
			}
			reply(true, "", map[string]any{"configAck": true, "bytes": len(p.Body)})
		case "engine.health":
			reply(true, "", map[string]any{"alive": true, "sessionId": session})
		case "engine.diagnostics":
			reply(true, "", map[string]any{"version": "poc", "counters": map[string]int{}})
		case "engine.stop":
			reply(true, "", map[string]any{"stopping": true})
			return // one-session-one-life: process exits, never reused
		}
	}
	// stdin EOF = parent gone => exit (orphan prevention, non-Job path).
}
