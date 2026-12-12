package main

// 电脑大脑的接口：界面上的「助手」页和手机发来的任务都走这里

import (
	"encoding/json"
	"net/http"
	"strings"
)

// handleBrainStatus GET -> 大脑是否配好了
func (s *Server) handleBrainStatus(w http.ResponseWriter, r *http.Request) {
	if !isLocalRequest(r) && !s.checkToken(w, r) {
		return
	}
	s.settingsMu.RLock()
	base, model := s.cfg.BrainBase, s.cfg.BrainModel
	ready := strings.TrimSpace(s.cfg.BrainKey) != ""
	s.settingsMu.RUnlock()
	if base == "" {
		base = "https://api.stepfun.com/v1"
	}
	if model == "" {
		model = "step-2-16k"
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "ready": ready, "base": base, "model": model,
		"skills": s.brain.skillsDir(),
	})
}

// handleBrainChat POST {text, session} -> 跑一轮，返回步骤和答复
func (s *Server) handleBrainChat(w http.ResponseWriter, r *http.Request) {
	if !isLocalRequest(r) && !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Text    string `json:"text"`
		Session string `json:"session"`
		Rounds  int    `json:"rounds"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.Text) == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "要说点什么"})
		return
	}
	if body.Session == "" {
		body.Session = "desk"
	}
	if !s.brain.Available() {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "needKey": true,
			"error": "还没填模型 API Key，去「设置 → 电脑大脑」里填一下"})
		return
	}
	reply, steps, err := s.brain.Run(body.Session, body.Text, body.Rounds)
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": err.Error(), "steps": steps})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "reply": reply, "steps": steps})
}

// handleBrainReset POST {session} -> 忘掉之前的对话
func (s *Server) handleBrainReset(w http.ResponseWriter, r *http.Request) {
	if !isLocalRequest(r) && !s.checkToken(w, r) {
		return
	}
	var body struct {
		Session string `json:"session"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	if body.Session == "" {
		body.Session = "desk"
	}
	s.brain.Reset(body.Session)
	writeJSON(w, 200, map[string]interface{}{"ok": true})
}
