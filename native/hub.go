package main

// 房间中枢：成员管理、消息广播、历史落盘与补发

import (
	"bufio"
	"crypto/rand"
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"time"
)

const historyKeep = 600

// 每个房间保留的消息条数，可在配置里改
var historyMax = 300

// 通知单独存一份，避免成群的通知把聊天记录挤掉
const noticeMax = 200

func isNotice(m map[string]interface{}) bool {
	k, _ := m["kind"].(string)
	return k == "notice"
}

func msgTs(m map[string]interface{}) int64 {
	switch v := m["ts"].(type) {
	case float64:
		return int64(v)
	case int64:
		return v
	}
	return 0
}

var idChars = []byte("ABCDEFGHJKLMNPQRSTUVWXYZ23456789")
var msgChars = []byte("abcdefghijklmnopqrstuvwxyz0123456789")

// shortID 生成房间号/消息 id
func shortID(n int, alphabet []byte) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		for i := range b {
			b[i] = alphabet[i%len(alphabet)]
		}
		return string(b)
	}
	out := make([]byte, n)
	for i := 0; i < n; i++ {
		out[i] = alphabet[int(b[i])%len(alphabet)]
	}
	return string(out)
}

func nowMs() int64 { return time.Now().UnixNano() / int64(time.Millisecond) }

// Member 房间里的一个设备
type Member struct {
	ID    string
	Role  string
	Name  string
	Since int64
	Lan   string // 手机自己报的内网地址 ip:port，电脑端据此直连，省掉广播
	ws    *WS
}

func (m *Member) peerInfo() map[string]interface{} {
	out := map[string]interface{}{
		"id":    m.ID,
		"role":  m.Role,
		"name":  m.Name,
		"since": m.Since,
	}
	if m.Lan != "" {
		out["lan"] = m.Lan
	}
	return out
}

// Room 一个配对房间
type Room struct {
	Code    string
	roomKey string // 房间密钥：由第一台带密钥的设备定下，后来的必须一致
	mu      sync.Mutex
	members map[*WS]*Member
	virtual map[string][]map[string]interface{} // 跨端：中转/桥接替其它设备登记的在线信息
	history []map[string]interface{} // 聊天、任务等正常消息
	notices []map[string]interface{} // 手机上报的通知，单独限额
	file    string
}

// claimKey 房间密钥仲裁：
//   - 电脑端（desktop/bridge）带密钥进来时把房间密钥定下来；
//   - 手机端带空密钥，房间已设密钥就不让进；
//   - 谁都得跟已定的密钥一致。
func (r *Room) claimKey(token, role string) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	desktop := role == "desktop" || role == "bridge" || role == "self"
	if r.roomKey == "" {
		// 还没定密钥：电脑端带上来的密钥就是房间密钥，其余先放行
		if token != "" && desktop {
			r.roomKey = token
		}
		return true
	}
	return token == r.roomKey
}

// Hub 管理所有房间
type Hub struct {
	mu    sync.Mutex
	rooms map[string]*Room
	dir   string
}

// NewHub 指定存档目录
func NewHub(dir string) *Hub {
	return &Hub{rooms: make(map[string]*Room), dir: dir}
}

// Room 取或建房间
func (h *Hub) Room(code string) *Room {
	h.mu.Lock()
	defer h.mu.Unlock()
	if r, ok := h.rooms[code]; ok {
		return r
	}
	r := &Room{Code: code, members: make(map[*WS]*Member), virtual: make(map[string][]map[string]interface{})}
	if h.dir != "" {
		r.file = filepath.Join(h.dir, "rooms", code+".jsonl")
	}
	r.load()
	h.rooms[code] = r
	return r
}

// Stats 房间概览，供 /api/info 使用
func (h *Hub) Stats() []map[string]interface{} {
	h.mu.Lock()
	rooms := make([]*Room, 0, len(h.rooms))
	for _, r := range h.rooms {
		rooms = append(rooms, r)
	}
	h.mu.Unlock()

	out := make([]map[string]interface{}, 0, len(rooms))
	for _, r := range rooms {
		r.mu.Lock()
		devs := make([]map[string]interface{}, 0, len(r.members))
		for _, m := range r.members {
			// 电脑端经外网接入时角色是 bridge，它也是真实设备，要显示出来
			devs = append(devs, map[string]interface{}{
				"id": m.ID, "name": m.Name, "role": m.Role,
				"since": m.Since, "lan": m.Lan,
			})
		}
		var lastMs int64
		if n := len(r.history); n > 0 {
			lastMs = msgTs(r.history[n-1])
		}
		if n := len(r.notices); n > 0 {
			if v := msgTs(r.notices[n-1]); v > lastMs {
				lastMs = v
			}
		}
		out = append(out, map[string]interface{}{
			"room":    r.Code,
			"peers":   len(r.members),
			"msgs":    len(r.history) + len(r.notices),
			"devices": devs,
			"lastMs":  lastMs,
		})
		r.mu.Unlock()
	}
	return out
}

func (r *Room) load() {
	if r.file == "" {
		return
	}
	f, err := os.Open(r.file)
	if err != nil {
		return
	}
	defer f.Close()

	var lines [][]byte
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 64*1024), 2*1024*1024)
	for sc.Scan() {
		b := sc.Bytes()
		if len(b) == 0 {
			continue
		}
		cp := make([]byte, len(b))
		copy(cp, b)
		lines = append(lines, cp)
	}
	if len(lines) > historyKeep {
		lines = lines[len(lines)-historyKeep:]
	}
	for _, b := range lines {
		var m map[string]interface{}
		if json.Unmarshal(b, &m) == nil {
			r.appendLocked(m)
		}
	}
	// 启动时压缩一次，避免文件无限增长
	r.rewrite()
}

func (r *Room) rewrite() {
	if r.file == "" {
		return
	}
	if err := os.MkdirAll(filepath.Dir(r.file), 0o755); err != nil {
		return
	}
	f, err := os.Create(r.file)
	if err != nil {
		return
	}
	defer f.Close()
	for _, m := range r.mergedLocked() {
		if b, err := json.Marshal(m); err == nil {
			f.Write(b)
			f.Write([]byte("\n"))
		}
	}
}

// appendLocked 按类型放进各自的队列并裁剪（调用方持锁）
func (r *Room) appendLocked(msg map[string]interface{}) {
	if isNotice(msg) {
		r.notices = append(r.notices, msg)
		if len(r.notices) > noticeMax {
			r.notices = r.notices[len(r.notices)-noticeMax:]
		}
		return
	}
	r.history = append(r.history, msg)
	if len(r.history) > historyMax {
		r.history = r.history[len(r.history)-historyMax:]
	}
}

// mergedLocked 两条队列按时间合并（调用方持锁）
func (r *Room) mergedLocked() []map[string]interface{} {
	out := make([]map[string]interface{}, 0, len(r.history)+len(r.notices))
	out = append(out, r.history...)
	out = append(out, r.notices...)
	sort.SliceStable(out, func(i, j int) bool { return msgTs(out[i]) < msgTs(out[j]) })
	return out
}

func (r *Room) persist(msg map[string]interface{}) {
	if r.file == "" {
		return
	}
	if err := os.MkdirAll(filepath.Dir(r.file), 0o755); err != nil {
		return
	}
	f, err := os.OpenFile(r.file, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		return
	}
	defer f.Close()
	if b, err := json.Marshal(msg); err == nil {
		f.Write(b)
		f.Write([]byte("\n"))
	}
}

// Add 新成员进房间
func (r *Room) Add(ws *WS, id, role, name string) *Member {
	m := &Member{ID: id, Role: role, Name: name, Since: nowMs(), ws: ws}
	r.mu.Lock()
	// 同一台设备又连进来（重连/重复点保存）：把旧的顶掉，别让它挂在在线列表里
	var stale []*WS
	if id != "" {
		for old, om := range r.members {
			if om != nil && om.ID == id && old != ws {
				delete(r.members, old)
				delete(r.virtual, id)
				stale = append(stale, old)
			}
		}
	}
	r.members[ws] = m
	r.mu.Unlock()
	for _, old := range stale {
		old.Close()
	}
	return m
}

// clean 清掉已经断开的成员（进程被杀、网络断掉时 onClose 可能来得晚）
func (r *Room) clean() {
	r.mu.Lock()
	for ws, m := range r.members {
		if ws == nil || ws.IsClosed() {
			delete(r.members, ws)
			if m != nil {
				delete(r.virtual, m.ID)
			}
		}
	}
	r.mu.Unlock()
}

// Remove 成员离开
func (r *Room) Remove(ws *WS) *Member {
	r.mu.Lock()
	defer r.mu.Unlock()
	if m, ok := r.members[ws]; ok {
		delete(r.members, ws)
		delete(r.virtual, m.ID)
		return m
	}
	return nil
}

// SetVirtual 由桥接/中转代登记的在线设备
func (r *Room) SetVirtual(owner string, peers []map[string]interface{}) {
	r.mu.Lock()
	if r.virtual == nil {
		r.virtual = make(map[string][]map[string]interface{})
	}
	if len(peers) == 0 {
		delete(r.virtual, owner)
	} else {
		r.virtual[owner] = peers
	}
	r.mu.Unlock()
}

// Peers 在线设备列表
func (r *Room) Peers() []map[string]interface{} {
	r.clean()
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]map[string]interface{}, 0, len(r.members))
	for _, m := range r.members {
		if m.Role == "bridge" {
			continue // 通道本身不作为设备展示
		}
		out = append(out, m.peerInfo())
	}
	for _, list := range r.virtual {
		out = append(out, list...)
	}
	return out
}

// LocalPeers 本机直连的设备（不含通道与代登记项）
func (r *Room) LocalPeers() []map[string]interface{} {
	r.clean()
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]map[string]interface{}, 0, len(r.members))
	for _, m := range r.members {
		if m.Role == "bridge" {
			continue
		}
		out = append(out, m.peerInfo())
	}
	return out
}

// Count 在线设备数
func (r *Room) Count() int {
	r.clean()
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.members)
}

// Presence 广播在线状态
func (r *Room) Presence() map[string]interface{} {
	return map[string]interface{}{
		"t":     "presence",
		"room":  r.Code,
		"peers": r.Peers(),
		"ts":    nowMs(),
	}
}

// Broadcast 发给房间内所有连接（except 为 nil 时含发送者）
func (r *Room) Broadcast(payload interface{}, except *WS) int {
	b, err := json.Marshal(payload)
	if err != nil {
		return 0
	}
	s := string(b)

	r.mu.Lock()
	targets := make([]*WS, 0, len(r.members))
	for ws := range r.members {
		if ws == except || ws.IsClosed() {
			continue
		}
		targets = append(targets, ws)
	}
	r.mu.Unlock()

	n := 0
	for _, ws := range targets {
		if err := ws.SendText(s); err == nil {
			n++
		}
	}
	return n
}

// SendTo 只发给指定几个成员
func (r *Room) SendTo(ids []string, payload interface{}) int {
	raw, err := json.Marshal(payload)
	if err != nil {
		return 0
	}
	want := map[string]bool{}
	for _, id := range ids {
		if id != "" {
			want[id] = true
		}
	}
	r.mu.Lock()
	targets := make([]*WS, 0, 2)
	for ws, m := range r.members {
		if m == nil || ws.IsClosed() || !want[m.ID] {
			continue
		}
		targets = append(targets, ws)
	}
	r.mu.Unlock()
	n := 0
	for _, ws := range targets {
		if ws.SendText(string(raw)) == nil {
			n++
		}
	}
	return n
}

// Push 记录进历史并落盘（调用方负责广播）
func (r *Room) Push(msg map[string]interface{}) {
	r.mu.Lock()
	r.appendLocked(msg)
	r.mu.Unlock()
	r.persist(msg)
}

// History 取最近 n 条
func (r *Room) History(n int) []map[string]interface{} {
	r.mu.Lock()
	defer r.mu.Unlock()
	all := r.mergedLocked()
	if n <= 0 || n > len(all) {
		n = len(all)
	}
	out := make([]map[string]interface{}, n)
	copy(out, all[len(all)-n:])
	return out
}

// TextMessage 构造一条消息
func (r *Room) TextMessage(m *Member, kind, body string) map[string]interface{} {
	if kind == "" {
		kind = "text"
	}
	if len(body) > 20000 {
		body = body[:20000]
	}
	return map[string]interface{}{
		"t":    "msg",
		"id":   shortID(10, msgChars),
		"ts":   nowMs(),
		"from": map[string]interface{}{"id": m.ID, "role": m.Role, "name": m.Name},
		"kind": kind,
		"body": body,
	}
}

// allRooms 所有房间快照，心跳用
func (h *Hub) allRooms() []*Room {
	h.mu.Lock()
	defer h.mu.Unlock()
	out := make([]*Room, 0, len(h.rooms))
	for _, r := range h.rooms {
		out = append(out, r)
	}
	return out
}

// memberWS 按成员 id 找连接（同 id 可能有多条，返回第一个没断的）
func (r *Room) memberWS(id string) []*WS {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]*WS, 0, 1)
	for ws, m := range r.members {
		if m != nil && m.ID == id && ws != nil && !ws.IsClosed() {
			out = append(out, ws)
		}
	}
	return out
}

// membersSnapshot 成员快照，避免持锁发网络包
func (r *Room) membersSnapshot() []*Member {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]*Member, 0, len(r.members))
	for _, m := range r.members {
		out = append(out, m)
	}
	return out
}
