//go:build windows

package main

import (
	"os/exec"
	"syscall"
)

// hideWindow 不弹黑框
func hideWindow(c *exec.Cmd) {
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
}
