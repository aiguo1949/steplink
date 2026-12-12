package main

// 缓存管理接口的验证：能统计、能按日期清干净、不清不该清的。
import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestCacheInfoAndClean(t *testing.T) {
	dir := t.TempDir()
	InitLink2(filepath.Join(dir, "link2"))
	lm := linkMedia()
	if _, err := lm.Save(FImage, "aaaa1111", "a.jpg", []byte("img-1")); err != nil {
		t.Fatalf("save image: %v", err)
	}
	if _, err := lm.Save(FFile, "bbbb2222", "b.pdf", []byte("file-2")); err != nil {
		t.Fatalf("save file: %v", err)
	}
	// 造一份「老」文件，验证按日期只清该清的
	old := filepath.Join(lm.base, "images", "old.jpg")
	_ = os.MkdirAll(filepath.Dir(old), 0o755)
	if err := os.WriteFile(old, []byte("old"), 0o644); err != nil {
		t.Fatalf("write old: %v", err)
	}
	past := time.Now().AddDate(0, 0, -20)
	_ = os.Chtimes(old, past, past)

	s := &Server{cfg: Config{DataDir: dir}}

	rr := httptest.NewRecorder()
	s.handleCacheInfo(rr, httptest.NewRequest("GET", "/api/cache/info", nil))
	var info struct {
		OK    bool  `json:"ok"`
		Count int   `json:"count"`
		Size  int64 `json:"size"`
		Days  []struct {
			Day   string `json:"day"`
			Count int    `json:"count"`
		} `json:"days"`
	}
	if err := json.Unmarshal(rr.Body.Bytes(), &info); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if !info.OK || info.Count < 3 || info.Size <= 0 {
		t.Fatalf("统计不对: %+v", info)
	}

	// 只清 20 天前那天及更早 → 只该掉 old.jpg
	cut := past.Format("2006-01-02")
	body := strings.NewReader(`{"before":"` + cut + `"}`)
	rr2 := httptest.NewRecorder()
	reqClean := httptest.NewRequest("POST", "/api/cache/clean", body)
	reqClean.RemoteAddr = "127.0.0.1:5555"
	s.handleCacheClean(rr2, reqClean)
	var res struct {
		OK      bool  `json:"ok"`
		Removed int   `json:"removed"`
		Freed   int64 `json:"freed"`
	}
	if err := json.Unmarshal(rr2.Body.Bytes(), &res); err != nil {
		t.Fatalf("decode clean: %v", err)
	}
	if !res.OK || res.Removed != 1 || res.Freed != int64(len("old")) {
		t.Fatalf("清理结果不对: %+v", res)
	}
	if _, err := os.Stat(old); !os.IsNotExist(err) {
		t.Fatalf("老文件应该被删掉")
	}
	if !lm.Exists(FImage, "aaaa1111", "a.jpg") || !lm.Exists(FFile, "bbbb2222", "b.pdf") {
		t.Fatalf("今天的文件不该被删")
	}
}

func TestCacheCleanWithoutDateRefused(t *testing.T) {
	dir := t.TempDir()
	InitLink2(filepath.Join(dir, "link2"))
	s := &Server{cfg: Config{DataDir: dir}}
	rr := httptest.NewRecorder()
	reqBad := httptest.NewRequest("POST", "/api/cache/clean", strings.NewReader(`{}`))
	reqBad.RemoteAddr = "127.0.0.1:5555"
	s.handleCacheClean(rr, reqBad)
	if rr.Code != 400 {
		t.Fatalf("没给日期应拒绝，得到 %d", rr.Code)
	}
}

// 不是本机来的请求，清理接口必须拒绝
func TestCacheCleanRejectsRemote(t *testing.T) {
	dir := t.TempDir()
	InitLink2(filepath.Join(dir, "link2"))
	s := &Server{cfg: Config{DataDir: dir}}
	req := httptest.NewRequest("POST", "/api/cache/clean", strings.NewReader(`{"before":"2026-01-01"}`))
	req.RemoteAddr = "192.168.1.50:4000"
	rr := httptest.NewRecorder()
	s.handleCacheClean(rr, req)
	if rr.Code != 403 {
		t.Fatalf("非本机应被拒绝，实际 %d", rr.Code)
	}
}
