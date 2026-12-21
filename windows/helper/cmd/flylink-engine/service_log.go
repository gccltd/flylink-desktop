package main

import (
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// serviceLog appends one line to %ProgramData%\FlyLinkEngine\
// service.log (best effort). A LocalSystem service has no console:
// without this, an MSI-registered service that fails to start leaves
// only SCM error 1920 and no reason. Never log secrets/config values.
func serviceLog(format string, args ...any) {
	dir := os.Getenv("ProgramData")
	if dir == "" {
		return
	}
	dir = filepath.Join(dir, "FlyLinkEngine")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return
	}
	f, err := os.OpenFile(filepath.Join(dir, "service.log"),
		os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	defer f.Close()
	fmt.Fprintf(f, "%s %s\n", time.Now().UTC().Format(time.RFC3339),
		fmt.Sprintf(format, args...))
}
