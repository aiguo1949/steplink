package main

import "testing"

// 不同会话里出现同一个消息 id（两边都从 1 开始编号就会撞），
// 必须各存各的，不能因为「见过这个 id」就把后一条丢掉。
func TestLinkStoreSameIdDiffConv(t *testing.T) {
	s := NewLinkStore()
	a := &LinkMsg{V: 1, ID: "1", Seq: 1, Conv: "k1", Role: "user", Text: "任务一的第1句"}
	b := &LinkMsg{V: 1, ID: "1", Seq: 1, Conv: "k2", Role: "user", Text: "任务二的第1句"}
	if !s.Put(a) || !s.Put(b) {
		t.Fatal("不同会话的同 id 消息被当成重复丢掉了")
	}
	if got := s.List("k1", 0); len(got) != 1 || got[0].Text != "任务一的第1句" {
		t.Fatalf("k1 内容错: %+v", got)
	}
	if got := s.List("k2", 0); len(got) != 1 || got[0].Text != "任务二的第1句" {
		t.Fatalf("k2 内容错: %+v", got)
	}
	// 同一会话里重复的同 id 仍然要去重
	if s.Put(&LinkMsg{V: 1, ID: "1", Seq: 1, Conv: "k1", Role: "user", Text: "任务一的第1句"}) {
		t.Fatal("同一会话重复消息没去重")
	}
}

// 没有 seq 的消息：保持原来的「占位排前面 + 到达顺序」，但不能被改写成负 seq。
func TestLinkStoreNoSeqKeepsOrder(t *testing.T) {
	s := NewLinkStore()
	conv := "k1"
	s.Put(&LinkMsg{V: 1, ID: "x", Seq: 3, Conv: conv, Text: "第三条"})
	s.Put(&LinkMsg{V: 1, ID: "a", Conv: conv, Text: "无seq-1"})
	s.Put(&LinkMsg{V: 1, ID: "b", Conv: conv, Text: "无seq-2"})
	s.Put(&LinkMsg{V: 1, ID: "y", Seq: 1, Conv: conv, Text: "第一条"})

	got := s.List(conv, 0)
	want := []string{"无seq-1", "无seq-2", "第一条", "第三条"}
	if len(got) != len(want) {
		t.Fatalf("条数不对: %d", len(got))
	}
	for i, w := range want {
		if got[i].Text != w {
			t.Fatalf("第 %d 条期望 %q，实际 %q（整体顺序 %v）", i, w, got[i].Text, texts(got))
		}
	}
	for _, m := range got {
		if m.Seq < 0 {
			t.Fatalf("不带 seq 的消息被改成了负 seq: %+v", m)
		}
	}
}

func texts(ms []*LinkMsg) []string {
	out := make([]string, 0, len(ms))
	for _, m := range ms {
		out = append(out, m.Text)
	}
	return out
}
