package main

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// serviceLog appends one line to %ProgramData%\FlyLinkEngine\
// service.log (best effort). A LocalSystem service has no console:
// without this, an MSI-registered service that fails to start leaves
// only SCM error 1920 and no reason. Never log secrets/config values.
//
// Size cap (v0.1.13 memory/disk hygiene): the log used to grow
// without bound for the life of the install (every mihomo warning
// line lands here). It now rotates at serviceLogMaxBytes keeping a
// single .1 backup, so the pair never exceeds ~2 MiB. Rotation is
// best-effort like the write itself: a failed rename must never
// take the service down, the append simply continues.
const serviceLogMaxBytes = 1 << 20 // 1 MiB per file, one backup

var serviceLogMu sync.Mutex

func serviceLogPath() string {
	dir := os.Getenv("ProgramData")
	if dir == "" {
		return ""
	}
	return filepath.Join(dir, "FlyLinkEngine", "service.log")
}

func serviceLog(format string, args ...any) {
	path := serviceLogPath()
	if path == "" {
		return
	}
	serviceLogMu.Lock()
	defer serviceLogMu.Unlock()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return
	}
	rotateServiceLog(path)
	f, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	defer f.Close()
	fmt.Fprintf(f, "%s %s\n", time.Now().UTC().Format(time.RFC3339),
		fmt.Sprintf(format, args...))
}

// rotateServiceLog moves an over-cap service.log to service.log.1
// (replacing the previous backup). Caller holds serviceLogMu.
func rotateServiceLog(path string) {
	info, err := os.Stat(path)
	if err != nil || info.Size() < serviceLogMaxBytes {
		return
	}
	backup := path + ".1"
	_ = os.Remove(backup)
	_ = os.Rename(path, backup)
}
