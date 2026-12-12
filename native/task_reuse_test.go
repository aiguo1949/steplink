package main

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"testing"
)

// 回归：带着 id 再发一句话，必须接在这条任务后面，不能再新建一条
func TestPostTaskWithIDReusesTask(t *testing.T) {
	s := newTestServer(t)
	tk := s.tasks.Upsert(&Task{Title: "旧任务", Detail: "第一句", Source: "desktop", OwnerDevice: s.selfID})

	body, _ := json.Marshal(map[string]interface{}{
		"device": s.selfID,
		"id":     tk.ID,
		"title":  "旧任务",
		"detail": "第二句",
	})
	req := httptest.NewRequest("POST", "/api/tasks", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	s.postTaskToDevice(rec, req)

	if rec.Code != 200 {
		t.Fatalf("状态码 %d: %s", rec.Code, rec.Body.String())
	}
	list := s.tasks.List("")
	if len(list) != 1 {
		names := ""
		for _, x := range list {
			names += x.ID + ":" + x.Title + " "
		}
		t.Fatalf("应该还是 1 条任务，实际 %d 条：%s", len(list), names)
	}
	if list[0].ID != tk.ID {
		t.Fatalf("任务 id 变了：%s", list[0].ID)
	}
}

// 同一句话前端已经记过，后端不能再写第二遍
func TestLastTurnSameText(t *testing.T) {
	tk := &Task{Log: []TaskTurn{{Who: "me", Text: "下载一张壁纸"}}}
	if !lastTurnSameText(tk, "下载一张壁纸") {
		t.Fatal("应该判定为重复")
	}
	if lastTurnSameText(tk, "另一句") {
		t.Fatal("不同内容不该判重复")
	}
	if lastTurnSameText(&Task{}, "x") {
		t.Fatal("空任务不该判重复")
	}
}
