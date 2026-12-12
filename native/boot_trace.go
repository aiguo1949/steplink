package main

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"time"
)

// bootTrace 启动的第一件事就是落一行痕迹：
// 如果这个文件都没生成，说明程序连 Go 运行时都没起来（架构/内核层面崩的）
func bootTrace() {
	line := time.Now().Format("2006-01-02 15:04:05") + " boot " + version + " " +
		runtime.GOOS + "/" + runtime.GOARCH + "\n"
	paths := []string{"/tmp/steplink-boot.log"}
	if exe, err := os.Executable(); err == nil {
		paths = append([]string{filepath.Join(filepath.Dir(exe), "boot.log")}, paths...)
	}
	for _, p := range paths {
		f, err := os.OpenFile(p, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0644)
		if err == nil {
			_, _ = f.WriteString(line)
			_ = f.Close()
		}
	}
}

// printVersion 只打一行版本就退出，用来快速判断这个二进制能不能在这台机器上启动
func printVersion() {
	fmt.Printf("StepLink %s %s/%s\n", version, runtime.GOOS, runtime.GOARCH)
}
