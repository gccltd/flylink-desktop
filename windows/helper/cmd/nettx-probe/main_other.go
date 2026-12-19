//go:build !windows

package main

import (
	"fmt"
	"os"
)

func main() {
	fmt.Fprintln(os.Stderr, "nettx-probe is Windows-only; no evidence claimed on this platform")
	os.Exit(3)
}
