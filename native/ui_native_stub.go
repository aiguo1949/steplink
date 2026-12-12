//go:build !windows || !steplink_gui

package main

// 非原生窗口构建（Linux 中转端、以及没开 steplink_gui 标签的 Windows 构建）：
// 界面照旧用系统浏览器打开。

const nativeShell = false

// 这些构建里本来就没有原生窗口，静默标记无需起作用
var silentWindow = false

// runNativeShell 这类构建里不会被调用
func runNativeShell(url, title string) { openAppWindowTitled(url, title) }

// studio 内嵌浏览器：这些构建里没有原生窗口，走 iframe 兜底
func studioShowAt(x, y, w, h int) bool { return false }
func studioHideWin()                   {}
func studioReloadWin()                 {}

// focusExistingWindow 非原生窗口构建里没有窗口可叫
func focusExistingWindow(title string) bool { return false }
