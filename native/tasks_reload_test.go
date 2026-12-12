package main

import (
	"net/http/httptest"
	"strings"
	"testing"
)

// 重拉接口：只清本地副本，接口本身要能跑通，且清完缓存里确实没东西了
func TestTasksReloadClearsLocalCopy(t *testing.T) {
	s := &Server{}
	globalLinkStore.Put(&LinkMsg{V: 1, ID: "m1", Seq: 1, Conv: "k1", Text: "旧副本"})
	s.liveAdd("k1", 1, []map[string]interface{}{{"who": "me", "text": "旧副本", "seq": int64(1)}})

	req := httptest.NewRequest("POST", "/api/tasks/reload", strings.NewReader(`{"id":"amoo:k1"}`))
	w := httptest.NewRecorder()
	s.handleTasksReload(w, req)

	if w.Code != 200 {
		t.Fatalf("状态码不对: %d %s", w.Code, w.Body.String())
	}
	if got := globalLinkStore.List("k1", 0); len(got) != 0 {
		t.Fatalf("副本没清掉: %+v", got)
	}
	if rows, _, ok := s.liveSince("k1", 0); ok && len(rows) > 0 {
		t.Fatalf("实时缓存没清掉: %+v", rows)
	}
	// 清完再拉：缓存里没有，得回去问 Amoo，不能拿空缓存糊弄
	if rows, _, ok := s.liveSince("k1", 0); ok && len(rows) == 0 {
		t.Fatal("清空后 liveSince 还回报有缓存，界面会以为「已是最新」而不去拉")
	}
}

// 非 Amoo 的任务没有「从 Amoo 重拉」这回事，要明确拒绝而不是把缓存全清
func TestTasksReloadRejectsNonAmoo(t *testing.T) {
	s := &Server{}
	req := httptest.NewRequest("POST", "/api/tasks/reload", strings.NewReader(`{"id":"t-abc"}`))
	w := httptest.NewRecorder()
	s.handleTasksReload(w, req)
	if w.Code != 400 {
		t.Fatalf("应该拒绝，实际 %d %s", w.Code, w.Body.String())
	}
}
