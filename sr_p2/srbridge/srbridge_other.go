//go:build !linux

package main

import (
	"os"
	"os/signal"
)

// killPID 非 linux 环境仅用于本机逻辑自测。
func killPID(pid int) {
	if p, err := os.FindProcess(pid); err == nil {
		_ = p.Kill()
	}
}

// lockFile 非 linux 环境不做跨进程互斥（仅自测用）。
func lockFile(f *os.File) error { return nil }

func unlockFile(f *os.File) {}

func notifySignals(ch chan os.Signal) {
	signal.Notify(ch, os.Interrupt)
}

func isHangup(s os.Signal) bool { return false }
