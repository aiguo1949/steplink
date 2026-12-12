package main

import "testing"

// 回归：交给云端的任务必须真的发出去，不能只登记就不管
// 没有手机时也要如实标「没发出去」，而不是留一句「已登记，等 Amoo 处理」然后没下文
func TestExecTaskAsyncReportsNotSent(t *testing.T) {
	s := &Server{
		cfg:    Config{},
		tasks:  NewTaskStore(t.TempDir()),
		selfID: "pc-test",
		finder: newPhoneFinder(),
		hub:    NewHub(t.TempDir()),
	}
	tk := s.tasks.Upsert(&Task{Title: "下载并安装", Detail: "装个东西", Source: "phone", OwnerDevice: "phone"})

	s.execTaskAsync(tk.ID, tk.Title, tk.Detail)

	got := s.tasks.Get(tk.ID)
	last := ""
	if n := len(got.Log); n > 0 {
		last = got.Log[n-1].Text
	}
	if last == "已登记，等 Amoo 处理" {
		t.Fatalf("仍然只登记没发：%q", last)
	}
	if last != "手机不在线，这条没发出去" {
		t.Fatalf("没有如实报没发出去，最后一条是：%q", last)
	}
	if got.Status != "pending" {
		t.Fatalf("没发出去不该算完成：%s", got.Status)
	}
}
