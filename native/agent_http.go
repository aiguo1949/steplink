package main

// 把电脑操作引擎接到 HTTP 和 WebSocket 两条入口上：
//   - 手机浏览器页面发 t:"agent" 的 WebSocket 消息
//   - 采集端 / 脚本调 POST /api/agent

import (
	"encoding/json"
	"net/http"
	"strings"
)

func (s *Server) handleAgentHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	if s.cfg.Token != "" {
		tk := r.Header.Get("X-Token")
		if tk == "" {
			tk = r.URL.Query().Get("token")
		}
		if tk != s.cfg.Token {
			writeJSON(w, 401, map[string]interface{}{"ok": false, "error": "配对密钥不对"})
			return
		}
	}
	var body struct {
		Text   string `json:"text"`
		Caller string `json:"caller"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	if strings.TrimSpace(body.Text) == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "text 不能为空"})
		return
	}
	if body.Caller == "" {
		body.Caller = "http"
	}
	res := s.agent.Exec(body.Text, body.Caller)
	writeJSON(w, 200, res)
}

func (s *Server) handleAgentLog(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, map[string]interface{}{"ok": true, "logs": s.agent.Logs(50)})
}

// runAgentTask 执行一条指令，同时记进任务列表（手机来的记 source=phone）
func (s *Server) runAgentTask(text, caller, source string) AgentResult {
	var taskID string
	if strings.TrimSpace(text) != "" {
		if t := s.tasks.Upsert(&Task{Title: text, Source: source, Status: "doing", OwnerDevice: s.selfID}); t != nil {
			taskID = t.ID
		}
	}
	res := s.agent.Exec(text, caller)
	if taskID != "" {
		status := "done"
		if !res.OK {
			status = "pending"
		}
		s.tasks.Upsert(&Task{ID: taskID, Title: text, Detail: res.Text, Status: status, Source: source})
	}
	return res
}

// agentReply 生成一条来自 Amoo 的回复
func agentReply(res AgentResult) map[string]interface{} {
	return map[string]interface{}{
		"t":    "msg",
		"id":   shortID(10, msgChars),
		"ts":   nowMs(),
		"kind": "agent",
		"ok":   res.OK,
		"need": res.NeedConfirm,
		"body": res.Text,
		"from": map[string]interface{}{"id": "amoo", "role": "desktop", "name": "Amoo"},
	}
}
