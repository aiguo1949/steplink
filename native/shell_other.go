//go:build !windows

package main

import "os/exec"

// hideWindow 非 Windows 平台不用管
func hideWindow(c *exec.Cmd) {}
