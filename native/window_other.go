//go:build !windows

package main

import "log"

// openAppWindow 没有端内窗口，用系统默认浏览器打开
func openAppWindow(url string) { openAppWindowTitled(url, "StepLink · 电脑端") }

// openAppWindowTitled 同上
func openAppWindowTitled(url, title string) {
	log.Printf("%s 界面：%s", title, url)
	openBrowser(url)
}
