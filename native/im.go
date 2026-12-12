package main

// 聊天与传输的服务端部分：
//   - 公共聊天：沿用房间消息流（所有人可见）
//   - 私聊：消息带 to，只送到对方和自己，另外单独存档
//   - 历史：/api/history?channel=public|dm|notice&peer=<设备id>

import (
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
)

const dmHistoryMax = 1000

// DMStore 私聊存档：键是两台设备的 id 排序后拼起来
type DMStore struct {
	mu    sync.RWMutex
	items map[string][]map[string]interface{}
	file  string
}

func newDMStore(dir string) *DMStore {
	d := &DMStore{items: map[string][]map[string]interface{}{}}
	if dir != "" {
		d.file = filepath.Join(dir, "dm.json")
		d.load()
	}
	return d
}

func dmKey(a, b string) string {
	if a > b {
		a, b = b, a
	}
	return a + "|" + b
}

func (d *DMStore) load() {
	raw, err := os.ReadFile(d.file)
	if err != nil {
		return
	}
	var data map[string][]map[string]interface{}
	if json.Unmarshal(raw, &data) != nil {
		return
	}
	d.mu.Lock()
	d.items = data
	d.mu.Unlock()
}

func (d *DMStore) save() {
	if d.file == "" {
		return
	}
	d.mu.RLock()
	raw, err := json.Marshal(d.items)
	d.mu.RUnlock()
	if err != nil {
		return
	}
	_ = os.MkdirAll(filepath.Dir(d.file), 0o755)
	tmp := d.file + ".tmp"
	if os.WriteFile(tmp, raw, 0o644) == nil {
		_ = os.Rename(tmp, d.file)
	}
}

func (d *DMStore) push(a, b string, msg map[string]interface{}) {
	key := dmKey(a, b)
	d.mu.Lock()
	list := append(d.items[key], msg)
	if len(list) > dmHistoryMax {
		list = list[len(list)-dmHistoryMax:]
	}
	d.items[key] = list
	d.mu.Unlock()
	d.save()
}

func (d *DMStore) list(a, b string) []map[string]interface{} {
	key := dmKey(a, b)
	d.mu.RLock()
	defer d.mu.RUnlock()
	list := d.items[key]
	out := make([]map[string]interface{}, len(list))
	copy(out, list)
	return out
}

// conversations 我参与过的所有私聊对方
func (d *DMStore) peers(self string) []string {
	d.mu.RLock()
	defer d.mu.RUnlock()
	out := []string{}
	for key := range d.items {
		parts := strings.Split(key, "|")
		if len(parts) != 2 {
			continue
		}
		if parts[0] == self {
			out = append(out, parts[1])
		} else if parts[1] == self {
			out = append(out, parts[0])
		}
	}
	sort.Strings(out)
	return out
}

// handleHistory 历史消息
func (s *Server) handleHistory(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	channel := r.URL.Query().Get("channel")
	if channel == "" {
		channel = "public"
	}
	limit := 1000
	code := sanitizeRoom(r.URL.Query().Get("room"))
	if code == "" {
		code = s.cfg.Room
	}
	room := s.hub.Room(code)

	switch channel {
	case "dm":
		peer := r.URL.Query().Get("peer")
		self := r.URL.Query().Get("self")
		if self == "" {
			self = s.selfID
		}
		if peer == "" {
			writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少 peer"})
			return
		}
		writeJSON(w, 200, map[string]interface{}{
			"ok":       true,
			"channel":  "dm",
			"peer":     peer,
			"messages": s.dm.list(self, peer),
		})
	case "notice":
		writeJSON(w, 200, map[string]interface{}{
			"ok":       true,
			"channel":  "notice",
			"messages": filterNotice(room.History(limit)),
		})
	default:
		// 公开通道只给聊天和任务，通知采集条目单独走 channel=notice。
		// 以前这里直接回全量，通知条目的 conv（通知标题）被当成会话名，
		// 会话列表就冒出「0 步」「95599」这类假会话。
		writeJSON(w, 200, map[string]interface{}{
			"ok":       true,
			"channel":  "public",
			"messages": filterChat(room.History(limit)),
			"peers":    s.dm.peers(s.selfID),
		})
	}
}

// filterChat 去掉采集端上报的通知，只留真聊天/任务条目
// （通知标题会被上层当会话名，混进来就是一堆假会话）
func filterChat(list []map[string]interface{}) []map[string]interface{} {
	out := make([]map[string]interface{}, 0, len(list))
	for _, m := range list {
		if str(m["kind"]) == "notice" {
			continue
		}
		out = append(out, m)
	}
	return out
}

// filterNotice 只留采集端上报的通知
func filterNotice(list []map[string]interface{}) []map[string]interface{} {
	out := make([]map[string]interface{}, 0, len(list))
	for _, m := range list {
		if str(m["kind"]) == "notice" {
			out = append(out, m)
		}
	}
	return out
}

// resolveDirectID 把「设备表里的 id」换成「房间里真实连着的成员 id」。
// 设备表为内网手机会用 phone:IP 这种虚拟 id，直接拿去投递是收不到的。
func (s *Server) resolveDirectID(room *Room, to, toName string) string {
	if room == nil || to == "" {
		return to
	}
	members := room.membersSnapshot()
	for _, m := range members {
		if m.ID == to {
			return to
		}
	}
	// 名字对得上就用它，手机内网/外网两条 id 不同但名字一样
	if n := strings.TrimSpace(toName); n != "" {
		for _, m := range members {
			if m.Role == "bridge" {
				continue
			}
			if strings.EqualFold(strings.TrimSpace(m.Name), n) {
				return m.ID
			}
		}
	}
	// 只剩一台手机/一台电脑时，直接认它
	if strings.HasPrefix(to, "phone:") || strings.HasPrefix(to, "lan:") || strings.HasPrefix(to, "wan:") {
		var cands []string
		for _, m := range members {
			if m.Role == "mobile" || m.Role == "desktop" {
				cands = append(cands, m.ID)
			}
		}
		if len(cands) == 1 {
			return cands[0]
		}
	}
	return to
}

// sendDirect 私聊：只发给对方和自己
func (s *Server) sendDirect(room *Room, from *Member, msg map[string]interface{}, to string) {
	origTo := to
	to = s.resolveDirectID(room, to, str(msg["toName"]))
	out := room.TextMessage(from, str(msg["kind"]), str(msg["body"]))
	out["to"] = to
	out["dm"] = true
	if origTo != to {
		// 发的时候用的是设备表里的虚拟 id，回显带上它，界面才好放回原来那条会话
		out["toDevice"] = origTo
	}

	// 本机自己写一条（可能是 bridge 模式，自己不在房间成员里）
	s.dm.push(from.ID, to, out)

	room.mu.Lock()
	targets := make([]*WS, 0, 2)
	for ws, m := range room.members {
		if m == nil || ws.IsClosed() {
			continue
		}
		if m.ID == to || m.ID == from.ID {
			targets = append(targets, ws)
		}
	}
	room.mu.Unlock()

	raw, err := json.Marshal(out)
	if err != nil {
		return
	}
	for _, ws := range targets {
		_ = ws.SendText(string(raw))
	}
	// 外网：经自己的通道补一份，中转那边会再按 to 派发
	s.pushToBridge(map[string]interface{}{
		"t":    "msg",
		"kind": str(msg["kind"]),
		"body": str(msg["body"]),
		"to":   to,
		"from": map[string]interface{}{"id": from.ID, "role": from.Role, "name": from.Name},
	})
}

// cloneDirect 中转侧复制一条私聊消息
func (s *Server) cloneDirect(m *Member, msg map[string]interface{}, to string) map[string]interface{} {
	out := map[string]interface{}{
		"t":    "msg",
		"id":   shortID(10, msgChars),
		"ts":   nowMs(),
		"kind": str(msg["kind"]),
		"body": str(msg["body"]),
		"to":   to,
		"dm":   true,
		"from": map[string]interface{}{"id": m.ID, "role": m.Role, "name": m.Name},
	}
	return out
}

// handleChatSend 手机端没有 WebSocket，用 HTTP 发消息。
// POST /api/send {room, token, device, body, to, kind}
//
//	to 为空 = 公共聊天；否则是私聊
func (s *Server) handleChatSend(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Device   string `json:"device"`
		DeviceID string `json:"deviceId"`
		Room     string `json:"room"`
		Body     string `json:"body"`
		To       string `json:"to"`
		Kind     string `json:"kind"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 2<<20)).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	if strings.TrimSpace(body.Body) == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "内容不能为空"})
		return
	}
	name := strings.TrimSpace(body.Device)
	if name == "" {
		name = "手机"
	}
	// 手机走 HTTP，没有 ws 身份：用它在 App 里存的固定 id，私聊存档才和两端对得上
	id := strings.TrimSpace(body.DeviceID)
	if id == "" {
		id = "phone:" + name
	}
	m := &Member{ID: id, Role: "mobile", Name: name}
	// 中转端没有固定房间号，得由手机把自己所在的房间带上来
	code := sanitizeRoom(body.Room)
	if code == "" {
		code = s.cfg.Room
	}
	if code == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "没带房间号"})
		return
	}
	room := s.hub.Room(code)

	if body.To != "" && body.To != "public" {
		msg := map[string]interface{}{"kind": body.Kind, "body": body.Body}
		s.sendDirect(room, m, msg, body.To)
		writeJSON(w, 200, map[string]interface{}{"ok": true, "dm": true, "to": body.To})
		return
	}
	out := room.TextMessage(m, body.Kind, body.Body)
	room.Push(out)
	room.Broadcast(out, nil)
	s.pushToBridge(out)
	writeJSON(w, 200, map[string]interface{}{"ok": true, "message": out})
}
