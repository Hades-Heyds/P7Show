//go:build linux

package main

import (
	"os"
	"os/signal"
	"syscall"
)

// killPID 车机侧硬杀采集子进程（Toybox sh 在 3.0 内核对 SIGTERM 处理不保证，直接 SIGKILL）。
func killPID(pid int) {
	_ = syscall.Kill(pid, syscall.SIGKILL)
}

func lockFile(f *os.File) error {
	return syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
}

func unlockFile(f *os.File) {
	_ = syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
}

func notifySignals(ch chan os.Signal) {
	signal.Notify(ch, syscall.SIGINT, syscall.SIGTERM, syscall.SIGHUP)
}

func isHangup(s os.Signal) bool {
	return s == syscall.SIGHUP
}
