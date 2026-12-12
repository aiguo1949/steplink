//go:build windows

package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
)

const runKeyPath = `Software\Microsoft\Windows\CurrentVersion\Run`
const runKeyName = "StepLink"

// setAutoStart 写注册表 Run 项，开机后自动拉起电脑端
func setAutoStart(on bool) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	if on {
		cmd := exec.Command("reg", "add",
			`HKCU\`+runKeyPath, "/v", runKeyName, "/t", "REG_SZ", "/d", `"`+exe+`" --tray`, "/f")
		cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		return cmd.Run()
	}
	cmd := exec.Command("reg", "delete", `HKCU\`+runKeyPath, "/v", runKeyName, "/f")
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	_ = cmd.Run()
	return nil
}

// syncAutoStartPath 更新后 exe 会换成带版本号的新文件名，
// 把开机自启项指到当前这个文件，否则下次开机还去找旧路径
func syncAutoStartPath() {
	exe, err := os.Executable()
	if err != nil {
		return
	}
	exe, _ = filepath.Abs(exe)
	q := exec.Command("reg", "query", `HKCU\`+runKeyPath, "/v", runKeyName)
	q.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	out, err := q.Output()
	if err != nil {
		return
	}
	if strings.Contains(strings.ToLower(string(out)), strings.ToLower(exe)) {
		return
	}
	_ = setAutoStart(true)
}
