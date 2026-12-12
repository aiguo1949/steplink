package main

import (
	"testing"
	"time"
)

// 会话错乱的根因：公开历史里混着通知条目
func TestFilterChatDropsNotice(t *testing.T) {
	in := []map[string]interface{}{
		{"kind": "text", "body": "你好"},
		{"kind": "notice", "conv": "0 步", "body": "今日活动小时数偏低"},
		{"kind": "text", "body": "在"},
		{"kind": "notice", "conv": "95599", "body": "发来1条信息"},
	}
	out := filterChat(in)
	if len(out) != 2 {
		t.Fatalf("期望只留 2 条聊天，实际 %d 条", len(out))
	}
	for _, m := range out {
		if str(m["kind"]) == "notice" {
			t.Fatalf("通知条目没被过滤掉：%v", m)
		}
	}
}

// 任务列表错乱：同一句话连发多帧只认第一帧
func TestDedupGuardWindow(t *testing.T) {
	d := newDedupGuard()
	key := "rpc|p-1||建个文件|建个文件"
	if d.seen(key, 3*time.Second) {
		t.Fatal("第一帧不该被丢")
	}
	for i := 0; i < 5; i++ {
		if !d.seen(key, 3*time.Second) {
			t.Fatalf("第 %d 帧重复派发没被拦住", i+2)
		}
	}
	// 换一句话要放行
	if d.seen("rpc|p-1||另一件事|另一件事", 3*time.Second) {
		t.Fatal("不同内容不该被当成重复")
	}
}

// 只有正文没有标题时，用正文首行当标题，不再堆「未命名任务」
func TestUpsertTitleFromDetail(t *testing.T) {
	s := NewTaskStore("")
	a := s.Upsert(&Task{Detail: "在电脑桌面新建 amoo-电脑任务.txt\n第二行不要"})
	if a.Title != "在电脑桌面新建 amoo-电脑任务.txt" {
		t.Fatalf("标题没从正文取首行：%q", a.Title)
	}
	b := s.Upsert(&Task{})
	if b.Title != "未命名任务" {
		t.Fatalf("完全空的任务标题应兜底：%q", b.Title)
	}
}

// 中文标题不能再被按字节切坏
func TestClipRunesKeepsUTF8(t *testing.T) {
	got := clipRunes("在电脑桌面新建一个很长的任务标题用来测试截断", 6)
	if got != "在电脑桌面新" {
		t.Fatalf("按字符截断不对：%q", got)
	}
	for _, r := range got {
		if r == '\uFFFD' {
			t.Fatal("切出了半个字")
		}
	}
}
