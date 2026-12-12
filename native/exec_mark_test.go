package main

import (
	"reflect"
	"testing"
)

func TestParseExecMark(t *testing.T) {
	cases := []struct {
		in      string
		wantEx  []string
		wantTxt string
	}{
		{"已经建好了 [执行:openclaw]", []string{"openclaw"}, "已经建好了"},
		{"跑完了，用了两个工具 [执行:openclaw、本机]", []string{"openclaw", "本机"}, "跑完了，用了两个工具"},
		{"（执行：Amoo）", []string{"Amoo"}, ""},
		{"全部搞定[执行:openclaw, 本地大模型]", []string{"openclaw", "本地大模型"}, "全部搞定"},
		{"普通回复，没有标记", nil, "普通回复，没有标记"},
		{"", nil, ""},
	}
	for _, c := range cases {
		ex, txt := parseExecMark(c.in)
		if !reflect.DeepEqual(ex, c.wantEx) {
			t.Errorf("executors 不对: 输入 %q 得到 %v 期望 %v", c.in, ex, c.wantEx)
		}
		if txt != c.wantTxt {
			t.Errorf("正文不对: 输入 %q 得到 %q 期望 %q", c.in, txt, c.wantTxt)
		}
	}
}

func TestAddExecutorDedup(t *testing.T) {
	s := NewTaskStore(t.TempDir())
	tk := s.Upsert(&Task{Title: "x", OwnerDevice: "pc-1"})
	s.AddExecutor(tk.ID, "openclaw")
	s.AddExecutor(tk.ID, "本机")
	s.AddExecutor(tk.ID, "openclaw") // 重复，不该再加
	got := s.Get(tk.ID)
	want := []string{"openclaw", "本机"}
	if !reflect.DeepEqual(got.Executors, want) {
		t.Fatalf("执行方列表不对：%v 期望 %v", got.Executors, want)
	}
}
