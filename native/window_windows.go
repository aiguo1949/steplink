//go:build windows && !steplink_gui

package main

// 端内界面：不再依赖 WebView2 之类的第三方运行时，
// 直接用系统默认浏览器打开本机页面，任何 Windows 都能跑。

import "log"

// openAppWindow 打开界面
func openAppWindow(url string) { openAppWindowTitled(url, "StepLink · 电脑端") }

// openAppWindowTitled 同上，标题只在日志里体现
func openAppWindowTitled(url, title string) {
	log.Printf("%s 界面：%s", title, url)
	openBrowser(url)
}
