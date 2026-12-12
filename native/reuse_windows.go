//go:build windows

package main

import "syscall"

// reusePort Windows 上直接放行，不额外设 SO_REUSEPORT
func reusePort(network, address string, c syscall.RawConn) error { return nil }
