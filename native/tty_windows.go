//go:build windows

package main

import (
	"os"
	"syscall"
)

// stdinIsTTY Windows 下判断是不是真控制台（双击打开有，服务/计划任务没有）
func stdinIsTTY() bool {
	var mode uint32
	err := syscall.GetConsoleMode(syscall.Stdin, &mode)
	return err == nil
}

var _ = os.Stdin
