package main

// 终端接口：电脑端界面和手机端都能直接跑命令

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// handleShellRun POST {cmd, cwd, timeoutSec, wait} -> 跑一条命令
func (s *Server) handleShellRun(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Cmd        string `json:"cmd"`
		Cwd        string `json:"cwd"`
		TimeoutSec int    `json:"timeoutSec"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	cmdline := strings.TrimSpace(body.Cmd)
	if cmdline == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "命令不能为空"})
		return
	}
	timeout := time.Duration(body.TimeoutSec) * time.Second
	if body.TimeoutSec <= 0 {
		timeout = 30 * time.Minute // 装模拟器这类可能跑很久，给足时间
	}
	j, err := s.shell.Start(cmdline, body.Cwd, timeout)
	if err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	s.agent.record("shell", cmdline, "start")
	// 给 20 秒机会：短命令直接把输出带回，长命令走作业查询
	s.shell.Wait(j, 20*time.Second)
	out, _ := j.Output(0)
	job := j.snapshot()
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "job": job, "out": out,
	})
}

// handleShellJob GET ?id=&since= -> 作业状态和增量输出
func (s *Server) handleShellJob(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	id := r.URL.Query().Get("id")
	j := s.shell.Get(id)
	if j == nil {
		writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "没有这个作业"})
		return
	}
	since := 0
	if v := r.URL.Query().Get("since"); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			since = n
		}
	}
	out, off := j.Output(since)
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "job": j.snapshot(), "out": out, "offset": off,
	})
}

// handleShellJobs GET ?n= -> 最近的作业列表
func (s *Server) handleShellJobs(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	n := 30
	if v := r.URL.Query().Get("n"); v != "" {
		if x, err := strconv.Atoi(v); err == nil && x > 0 && x <= 60 {
			n = x
		}
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "jobs": s.shell.List(n)})
}

// handleShellStop POST {id} -> 结束作业
func (s *Server) handleShellStop(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		ID string `json:"id"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	if body.ID == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少作业 id"})
		return
	}
	ok := s.shell.Stop(body.ID)
	writeJSON(w, 200, map[string]interface{}{"ok": ok})
}
