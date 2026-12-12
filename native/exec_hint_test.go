package main

import (
	"strings"
	"testing"
)

// 发给云端的任务必须写清在哪台机器上做，否则云端会顺手在自己服务器上干
func TestWithExecHintCarriesDevice(t *testing.T) {
	once := withExecHint("帮我整理桌面", "pc-dell", "DELL")
	if !strings.Contains(once, "DELL") {
		t.Fatalf("没带上设备名：%q", once)
	}
	if !strings.Contains(once, "pc-dell") {
		t.Fatalf("没带上设备 id：%q", once)
	}
	if !strings.Contains(once, "不要在你所在的云服务器上") {
		t.Fatalf("没写清不要在本机执行：%q", once)
	}
	if !strings.HasPrefix(once, "帮我整理桌面") {
		t.Fatalf("原文被改了：%q", once)
	}
	// 重复调用不能叠加
	if withExecHint(once, "pc-dell", "DELL") != once {
		t.Fatal("约定被重复叠加了")
	}
}

// 手机发起的任务归云端执行，不带电脑限制
func TestWithExecHintForPhone(t *testing.T) {
	h := withExecHint("帮我查天气", "phone", "")
	if !strings.Contains(h, "手机") {
		t.Fatalf("没写清是手机任务：%q", h)
	}
	if strings.Contains(h, "不要在你所在的云服务器上") {
		t.Fatalf("手机任务不该限制执行位置：%q", h)
	}
}

// 拿不到设备名时也要把 id 带上，别退化成没有目标
func TestWithExecHintWithoutName(t *testing.T) {
	h := withExecHint("装个软件", "pc-xyz", "")
	if !strings.Contains(h, "pc-xyz") {
		t.Fatalf("没有 id：%q", h)
	}
	if !strings.Contains(h, "那台电脑") {
		t.Fatalf("没有兜底称呼：%q", h)
	}
}
