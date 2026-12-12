package main

// 安全回归：这几个接口能装软件、换 exe、删文件，必须只对本机开放。
// 以前它们一行校验都没有，同网段谁都能打；这个测试就是防止以后又漏掉。

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestDangerousEndpointsRejectRemote(t *testing.T) {
	s := newTestServer(t)

	cases := []struct {
		name    string
		path    string
		handler func(*Server) func(http.ResponseWriter, *http.Request)
	}{
		{"更新并替换exe", "/api/update/apply", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleUpdateApply }},
		{"openclaw状态", "/api/openclaw/status", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleOclawStatus }},
		{"openclaw安装", "/api/openclaw/install", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleOclawInstall }},
		{"openclaw启动", "/api/openclaw/start", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleOclawStart }},
		{"openclaw停止", "/api/openclaw/stop", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleOclawStop }},
		{"openclaw绑定", "/api/openclaw/bind", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleOclawBind }},
		{"openclaw配置目录", "/api/openclaw/config", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleOclawOpenConfig }},
		{"清缓存", "/api/cache/clean", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleCacheClean }},
		{"打开缓存目录", "/api/cache/open", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handleCacheOpen }},
		{"往手机写文件", "/api/phone/upload", func(s *Server) func(http.ResponseWriter, *http.Request) { return s.handlePhoneFileUpload }},
	}

	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodPost, c.path, strings.NewReader(`{}`))
			req.RemoteAddr = "192.168.1.77:51234" // 同网段的另一台设备
			req.Header.Set("Content-Type", "application/octet-stream")
			rr := httptest.NewRecorder()
			c.handler(s)(rr, req)
			if rr.Code != http.StatusForbidden {
				t.Fatalf("%s 从别的设备调用应被拒绝，实际返回 %d", c.path, rr.Code)
			}
		})
	}
}

// 本机调用不能被误拦
func TestLocalRequestStillAllowed(t *testing.T) {
	s := newTestServer(t)
	req := httptest.NewRequest(http.MethodPost, "/api/cache/clean", strings.NewReader(`{"before":"2000-01-01"}`))
	req.RemoteAddr = "127.0.0.1:51234"
	rr := httptest.NewRecorder()
	s.handleCacheClean(rr, req)
	if rr.Code == http.StatusForbidden {
		t.Fatal("本机调用被误拦了")
	}
}
