//go:build windows

package main

import "syscall"

var (
	kernel32         = syscall.NewLazyDLL("kernel32.dll")
	procSetConsoleCP = kernel32.NewProc("SetConsoleOutputCP")
	procSetConsoleIM = kernel32.NewProc("SetConsoleCP")
)

// setConsoleUTF8 让 Windows 控制台正确显示中文
func setConsoleUTF8() {
	_, _, _ = procSetConsoleCP.Call(uintptr(65001))
	_, _, _ = procSetConsoleIM.Call(uintptr(65001))
}
