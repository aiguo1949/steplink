//go:build !windows

package main

import "syscall"

// reusePort 允许同机多实例绑定同一广播端口
func reusePort(network, address string, c syscall.RawConn) error {
	var serr error
	if err := c.Control(func(fd uintptr) {
		serr = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
		if serr == nil {
			// 0xf = SO_REUSEPORT（部分平台常量不同，直接给数值）
			_ = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, 0xf, 1)
		}
	}); err != nil {
		return err
	}
	return serr
}
