package main

import "testing"

// 回归：Upsert 更新任务时不能把 Owner 冲掉，否则每发一条消息都会新开一个 Amoo 会话
func TestUpsertKeepsOwner(t *testing.T) {
	s := NewTaskStore(t.TempDir())
	tk := s.Upsert(&Task{Title: "测试任务", Detail: "第一句", Source: "desktop"})
	s.SetOwner(tk.ID, "amoo:agent:main:abc")

	// 模拟 execTaskSync 的写法：只带 id/title/detail，不带 Owner
	s.Upsert(&Task{ID: tk.ID, Title: "测试任务", Detail: "第二句", Status: "pending", Source: "desktop"})

	got := s.Get(tk.ID)
	if got == nil {
		t.Fatal("任务丢了")
	}
	if got.Owner != "amoo:agent:main:abc" {
		t.Fatalf("Owner 被冲掉了：want amoo:agent:main:abc, got %q", got.Owner)
	}
}
