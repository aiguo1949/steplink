//go:build !windows

package main

import (
	"os"
	"syscall"
	"unsafe"
)

// stdinIsTTY 用 ioctl 判断标准输入是不是终端，/dev/null 会被正确排除
func stdinIsTTY() bool {
	var termios syscall.Termios
	_, _, errno := syscall.Syscall6(
		syscall.SYS_IOCTL,
		os.Stdin.Fd(),
		uintptr(syscall.TCGETS),
		uintptr(unsafe.Pointer(&termios)),
		0, 0, 0,
	)
	return errno == 0
}
