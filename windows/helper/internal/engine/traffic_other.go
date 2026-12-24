//go:build !windows

package engine

func TrafficCounters(ifIndex int) (rx, tx uint64, ok bool) {
	return 0, 0, false
}
