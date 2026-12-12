package main

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"testing"
)

func newTestServer(t *testing.T) *Server {
	t.Helper()
	return &Server{
		cfg:    Config{},
		tasks:  NewTaskStore(t.TempDir()),
		selfID: "pc-test",
		finder: newPhoneFinder(),
		hub:    NewHub(t.TempDir()),
	}
}

// 云端回复带执行者标记 → 回写到任务：执行方记上、正文去掉标记、状态收口成 done
func TestTaskExecResultWritesBack(t *testing.T) {
	s := newTestServer(t)
	tk := s.tasks.Upsert(&Task{Title: "整理一下桌面", Status: "pending", OwnerDevice: "pc-test"})

	body, _ := json.Marshal(map[string]interface{}{
		"id":   tk.ID,
		"text": "整理好了，删了 3 个临时文件 [执行:openclaw]",
		"done": true,
	})
	req := httptest.NewRequest("POST", "/api/tasks/exec", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	s.handleTaskExecResult(rec, req)

	if rec.Code != 200 {
		t.Fatalf("状态码 %d，返回 %s", rec.Code, rec.Body.String())
	}
	got := s.tasks.Get(tk.ID)
	if len(got.Executors) != 1 || got.Executors[0] != "openclaw" {
		t.Fatalf("执行方没写进去：%v", got.Executors)
	}
	if got.Detail != "整理好了，删了 3 个临时文件" {
		t.Fatalf("正文里还留着标记：%q", got.Detail)
	}
	if got.Status != "done" {
		t.Fatalf("状态没收口：%s", got.Status)
	}
	if len(got.Log) == 0 || got.Log[len(got.Log)-1].Text != "整理好了，删了 3 个临时文件" {
		t.Fatalf("对话没追加：%+v", got.Log)
	}
}

// 同一段回复重复回写，不能把对话堆重
func TestTaskExecResultDedup(t *testing.T) {
	s := newTestServer(t)
	tk := s.tasks.Upsert(&Task{Title: "x", Status: "pending", OwnerDevice: "pc-test"})
	text := "做完了 [执行:本机]"
	for i := 0; i < 3; i++ {
		body, _ := json.Marshal(map[string]interface{}{"id": tk.ID, "text": text, "done": true})
		req := httptest.NewRequest("POST", "/api/tasks/exec", bytes.NewReader(body))
		rec := httptest.NewRecorder()
		s.handleTaskExecResult(rec, req)
	}
	got := s.tasks.Get(tk.ID)
	amooTurns := 0
	for _, turn := range got.Log {
		if turn.Who == "amoo" {
			amooTurns++
		}
	}
	if amooTurns != 1 {
		t.Fatalf("对话被写重了，amoo 条数=%d，期望 1", amooTurns)
	}
	if len(got.Executors) != 1 {
		t.Fatalf("执行方重复记录：%v", got.Executors)
	}
}

// 没有标记的普通回复：不动执行方，但正文照写
func TestTaskExecResultPlainText(t *testing.T) {
	s := newTestServer(t)
	tk := s.tasks.Upsert(&Task{Title: "x", Status: "pending", OwnerDevice: "pc-test"})
	body, _ := json.Marshal(map[string]interface{}{"id": tk.ID, "text": "就一句话", "done": true})
	req := httptest.NewRequest("POST", "/api/tasks/exec", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	s.handleTaskExecResult(rec, req)
	got := s.tasks.Get(tk.ID)
	if len(got.Executors) != 0 {
		t.Fatalf("没标记却记了执行方：%v", got.Executors)
	}
	if got.Status != "done" {
		t.Fatalf("状态没收口：%s", got.Status)
	}
}
