package main

import "testing"

// 归属设备要在后续更新里保留下来，否则每次发消息都会被冲掉
func TestUpsertKeepsOwnerDevice(t *testing.T) {
	st := NewTaskStore("")
	tk := st.Upsert(&Task{Title: "电脑上的任务", Detail: "第一句", OwnerDevice: "pc-abc"})
	if tk.OwnerDevice != "pc-abc" {
		t.Fatalf("首次写入没记下归属：%q", tk.OwnerDevice)
	}
	// 后面接着聊，不带归属字段
	again := st.Upsert(&Task{ID: tk.ID, Detail: "第二句"})
	if again.OwnerDevice != "pc-abc" {
		t.Fatalf("更新后归属丢了：%q", again.OwnerDevice)
	}
	// 显式传新值时允许改
	over := st.Upsert(&Task{ID: tk.ID, Detail: "第三句", OwnerDevice: "pc-xyz"})
	if over.OwnerDevice != "pc-xyz" {
		t.Fatalf("显式覆盖没生效：%q", over.OwnerDevice)
	}
}

// 手机派来的任务要记成本机（手机）的归属
func TestFillOwnerDeviceForPhone(t *testing.T) {
	s := &Server{}
	tk := &Task{Source: "phone", Detail: "手机上发起的"}
	s.fillOwnerDevice(tk)
	if tk.OwnerDevice == "" {
		t.Fatal("手机来源的任务没补上归属设备")
	}
	// 已经有归属的不动
	tk2 := &Task{Source: "phone", OwnerDevice: "keep-me"}
	s.fillOwnerDevice(tk2)
	if tk2.OwnerDevice != "keep-me" {
		t.Fatalf("已有归属被改写：%q", tk2.OwnerDevice)
	}
	// 非手机来源不补
	tk3 := &Task{Source: "amoo"}
	s.fillOwnerDevice(tk3)
	if tk3.OwnerDevice != "" {
		t.Fatalf("非手机来源不该补归属：%q", tk3.OwnerDevice)
	}
}

// 多个执行方按顺序、去重记录
func TestExecutorsOrderAndDedup(t *testing.T) {
	st := NewTaskStore("")
	tk := st.Upsert(&Task{Title: "混合执行", Detail: "一句话"})
	st.AddExecutor(tk.ID, "openclaw")
	st.AddExecutor(tk.ID, "本机")
	st.AddExecutor(tk.ID, "openclaw")
	got := st.Get(tk.ID)
	if len(got.Executors) != 2 {
		t.Fatalf("执行方应去重成 2 个，实际 %d: %v", len(got.Executors), got.Executors)
	}
	if got.Executors[0] != "openclaw" || got.Executors[1] != "本机" {
		t.Fatalf("执行方顺序不对：%v", got.Executors)
	}
}
