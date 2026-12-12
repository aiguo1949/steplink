//go:build !windows

package main

// setAutoStart 非 Windows 平台只记录设置，不做系统级注册
func setAutoStart(on bool) error { return nil }

// syncAutoStartPath 非 Windows 平台不需要处理
func syncAutoStartPath() {}
