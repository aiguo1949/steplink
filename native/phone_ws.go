package main

// 手机 → 电脑的实时通道（WebSocket，电脑当客户端、手机当服务端）。
// 手机端盯着订阅的会话，有新消息就推标准结构 {"t":"l2","conv":..,"seq":..,"msgs":[..]}；
// 电脑端收到就落进本地缓存，界面读的是本地缓存，不再每次都去问手机。

import (
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/http"
	"strconv"
	"sort"
	"strings"
	"sync"
	"time"
)

type liveStore struct {
	lastAt int64   // 最后一帧的时间（排障用）
	mu   sync.Mutex
	msgs map[string][]map[string]interface{}
	seq  map[string]int64
	subs map[string]bool
	ws   *WS
}

func (s *Server) liveInit() {
	if s.live != nil {
		return
	}
	s.live = &liveStore{
		msgs: map[string][]map[string]interface{}{},
		seq:  map[string]int64{},
		subs: map[string]bool{},
	}
}


// ---- 消息里的正文/思考内容抽取（手机端原始格式可能是字符串、数组或对象）----

// textOfAny 把可能是字符串 / 数组 / 对象的内容拍平成纯文本
func textOfAny(v interface{}) string {
	switch t := v.(type) {
	case nil:
		return ""
	case string:
		return t
	case []interface{}:
		parts := []string{}
		for _, it := range t {
			if s := strings.TrimSpace(textOfAny(it)); s != "" {
				parts = append(parts, s)
			}
		}
		return strings.Join(parts, "\n")
	case map[string]interface{}:
		for _, k := range []string{"text", "content", "thinking", "reasoning", "reasoning_content", "value"} {
			if s := strings.TrimSpace(textOfAny(t[k])); s != "" {
				return s
			}
		}
		return ""
	}
	return strings.TrimSpace(fmt.Sprintf("%v", v))
}

// contentBlocks 取 content 数组里的块，wantThink 决定挑思考块还是正文块
func contentBlocks(o map[string]interface{}, wantThink bool) string {
	arr, ok := o["content"].([]interface{})
	if !ok {
		return ""
	}
	parts := []string{}
	for _, it := range arr {
		m, ok := it.(map[string]interface{})
		if !ok {
			if !wantThink {
				if s := strings.TrimSpace(textOfAny(it)); s != "" {
					parts = append(parts, s)
				}
			}
			continue
		}
		kind := strings.ToLower(str(m["type"]))
		isThink := strings.Contains(kind, "think") || strings.Contains(kind, "reason")
		if isThink != wantThink {
			continue
		}
		if s := strings.TrimSpace(textOfAny(m)); s != "" {
			parts = append(parts, s)
		}
	}
	return strings.Join(parts, "\n")
}

// thinkOfMessage 取一条消息的思考内容，兼容 thinking / reasoning / reasoning_content
func thinkOfMessage(o map[string]interface{}) string {
	for _, k := range []string{"thinking", "reasoning", "reasoning_content", "thought", "think"} {
		if s := strings.TrimSpace(textOfAny(o[k])); s != "" {
			return s
		}
	}
	return contentBlocks(o, true)
}

// msgText 取一条消息的正文
func msgText(o map[string]interface{}) string {
	var s string
	if x := strings.TrimSpace(textOfAny(o["text"])); x != "" {
		s = x
	} else {
		s = contentBlocks(o, false)
	}
	return stripExtraMeta(s)
}

// stripExtraMeta 去掉 Amoo 正文里 <extra>{"attachments":...}</extra> 这段元数据。
// 不处理的话两端都会把这一长串当正文显示；里面的附件路径转成「附件：a、b」，
// 前端本来就认这一行，会渲染成缩略图。
func stripExtraMeta(s string) string {
	for i := 0; i < 4; i++ {
		a := strings.Index(s, "<extra>")
		if a < 0 {
			break
		}
		rest := s[a+len("<extra>"):]
		b := strings.Index(rest, "</extra>")
		var block string
		if b < 0 {
			block = rest
			s = strings.TrimRight(s[:a], " \n\t")
		} else {
			block = rest[:b]
			s = strings.TrimRight(s[:a], " \n\t") + rest[b+len("</extra>"):]
		}
		if paths := attachPathsFromExtra(block); len(paths) > 0 {
			s = strings.TrimSpace(s) + "\n附件：" + strings.Join(paths, "、")
		}
	}
	return strings.TrimSpace(s)
}

func attachPathsFromExtra(block string) []string {
	var v struct {
		Attachments []struct {
			DevicePath string `json:"devicePath"`
			Path       string `json:"path"`
			Filename   string `json:"filename"`
		} `json:"attachments"`
	}
	if json.Unmarshal([]byte(strings.TrimSpace(block)), &v) != nil {
		return nil
	}
	var out []string
	for _, a := range v.Attachments {
		p := a.DevicePath
		if p == "" {
			p = a.Path
		}
		if p != "" {
			out = append(out, p)
		}
	}
	return out
}

// numOf 兼容 int / int64 / float64 / json.Number 取整数
func numOf(v interface{}) int64 {
	switch n := v.(type) {
	case int:
		return int64(n)
	case int64:
		return n
	case float64:
		return int64(n)
	case float32:
		return int64(n)
	case json.Number:
		if i, err := n.Int64(); err == nil {
			return i
		}
	}
	return 0
}

// liveItem 把手机原始消息转成界面用的形状（字段和 /api/tasks/history 一致）
func liveItem(o map[string]interface{}) map[string]interface{} {
	text := msgText(o)
	think := thinkOfMessage(o)
	toolsAny, _ := o["tools"].([]interface{})
	if text == "" && think == "" && len(toolsAny) == 0 {
		return nil
	}
	who := str(o["who"])
	if who == "" {
		who = "amoo"
	}
	src := str(o["src"])
	if src == "" {
		if who == "me" {
			src = "phone"
		} else {
			src = "amoo"
		}
	}
	var ts, seq int64
	ts = numOf(o["timestamp"])
	if v, ok := o["ts"]; ok && ts == 0 {
		ts = numOf(v)
	}
	seq = numOf(o["seq"])
	item := map[string]interface{}{
		"who": who, "text": text, "ts": ts, "seq": seq, "src": src,
	}
	if think != "" {
		item["think"] = think
	}
	if len(toolsAny) > 0 {
		item["tools"] = toolsAny
	}
	// 附件要一路带过去，否则任务详情里图片/文件卡片会丢失
	if fs, ok := o["files"].([]interface{}); ok && len(fs) > 0 {
		item["files"] = fs
	}
	return item
}

// itemSeq 统一取缓存里消息的 seq（内部存 int64，兼容 float64）
func itemSeq(m map[string]interface{}) int64 {
	switch v := m["seq"].(type) {
	case int64:
		return v
	case int:
		return int64(v)
	case float64:
		return int64(v)
	}
	return 0
}

// itemTs 统一取缓存里消息的时间戳（内部存 int64，兼容 float64）
func itemTs(m map[string]interface{}) int64 {
	switch v := m["ts"].(type) {
	case int64:
		return v
	case int:
		return int64(v)
	case float64:
		return int64(v)
	}
	return 0
}

// liveAdd 把一批消息并进本地缓存（按 seq 去重、按 seq 排序，seq 缺失按时间戳兜底）
func (s *Server) liveAdd(key string, seq int64, rows []map[string]interface{}) {
	if key == "" || len(rows) == 0 {
		return
	}
	s.liveInit()
	s.live.mu.Lock()
	defer s.live.mu.Unlock()
	cur := s.live.msgs[key]
	seen := map[int64]bool{}
	for _, m := range cur {
		if sq := itemSeq(m); sq > 0 {
			seen[sq] = true
		}
	}
	for _, o := range rows {
		item := liveItem(o)
		if item == nil {
			continue
		}
		if sq := itemSeq(item); sq > 0 {
			if seen[sq] {
				continue
			}
			seen[sq] = true
		}
		cur = append(cur, item)
	}
	// 排序：带 seq 的按 seq 升序在前；没有 seq 的按时间戳排，时间也没有就保持到达顺序。
	// 以前只比 seq，seq 缺失（读成 0）时全部并列，排序结果随机，对话就乱序了。
	sort.SliceStable(cur, func(i, j int) bool {
		a, b := itemSeq(cur[i]), itemSeq(cur[j])
		if a > 0 && b > 0 {
			return a < b
		}
		if a > 0 {
			return true
		}
		if b > 0 {
			return false
		}
		ta, tb := itemTs(cur[i]), itemTs(cur[j])
		if ta > 0 && tb > 0 {
			return ta < tb
		}
		return false
	})
	if len(cur) > 400 {
		cur = cur[len(cur)-400:]
	}
	s.live.msgs[key] = cur
	if seq > s.live.seq[key] {
		s.live.seq[key] = seq
	}
}

// liveReset 清掉本地实时缓存（一条会话，或 key 为空时全清）。
// 从 Amoo 整段重拉之前必须先清，否则旧副本会和新拉回来的混在一起，
// 界面看起来还是「对不上号」。
func (s *Server) liveReset(key string) int {
	s.liveInit()
	s.live.mu.Lock()
	defer s.live.mu.Unlock()
	if key == "" {
		n := len(s.live.msgs)
		s.live.msgs = map[string][]map[string]interface{}{}
		s.live.seq = map[string]int64{}
		return n
	}
	delete(s.live.msgs, key)
	delete(s.live.seq, key)
	return 1
}

// liveSince 从本地缓存取 since 之后的增量；没有缓存就返回 false，让调用方去问手机
func (s *Server) liveSince(key string, since int64) ([]interface{}, int64, bool) {
	s.liveInit()
	s.live.mu.Lock()
	defer s.live.mu.Unlock()
	cur := s.live.msgs[key]
	if len(cur) == 0 {
		return nil, 0, false
	}
	out := make([]interface{}, 0, len(cur))
	for _, m := range cur {
		if itemSeq(m) > since {
			out = append(out, m)
		}
	}
	return out, s.live.seq[key], true
}

// liveSeed 首次全量塞入缓存
func (s *Server) liveSeed(key string, seq int64, rows []map[string]interface{}) {
	s.liveAdd(key, seq, rows)
}

func (s *Server) liveSubscribe(key string) {
	if key == "" {
		return
	}
	s.liveInit()
	s.live.mu.Lock()
	_, had := s.live.subs[key]
	s.live.subs[key] = true
	ws := s.live.ws
	since := s.live.seq[key]
	keys := make([]string, 0, len(s.live.subs))
	for k := range s.live.subs {
		keys = append(keys, k)
	}
	s.live.mu.Unlock()
	if had || ws == nil || ws.IsClosed() {
		return
	}
	sub := map[string]interface{}{
		"t":     "sub",
		"keys":  keys,
		"since": map[string]int64{key: since},
		"l2":    true,   // 本机认新结构：手机只发标准结构，别再发一份旧的
	}
	if raw, err := json.Marshal(sub); err == nil {
		_ = ws.SendText(string(raw))
	}
}

// handleLive 处理手机推来的一条消息
func (s *Server) handleLive(raw string) {
	var m map[string]interface{}
	if json.Unmarshal([]byte(raw), &m) != nil {
		return
	}
	s.liveInit()
	s.live.mu.Lock()
	s.live.lastAt = nowMs()
	s.live.mu.Unlock()
	switch str(m["t"]) {
	case "state":
		// 会话状态（在跑 / 排队清单）变了：直接转给界面，两边显示保持一致
		s.pushRoom(m)
	case "tasks":
		// 手机那边会话列表有变更：带着增量直接转给界面，界面不用再去问一遍
		s.pushRoom(m)
	case "l2":
		// 传输层 v1：手机已经转成标准结构，这里只排序去重，不再二次转换
		conv := str(m["conv"])
		rows, _ := m["msgs"].([]interface{})
		got := make([]interface{}, 0, len(rows))
		for _, r := range rows {
			o, ok := r.(map[string]interface{})
			if !ok {
				continue
			}
			raw, err := json.Marshal(o)
			if err != nil {
				continue
			}
			lm, err := ParseLinkMsg(raw)
			if err != nil || lm.Conv == "" {
				continue
			}
			if globalLinkStore.Put(lm) {
				got = append(got, o)
			}
		}
		if len(got) > 0 {
			// 直接传输：不再等点开，收到就把原图/原文件拉到本地
			var pool []interface{}
			for _, r := range got {
				o, ok := r.(map[string]interface{})
				if !ok {
					continue
				}
				if fs, ok2 := o["files"].([]interface{}); ok2 {
					pool = append(pool, fs...)
				}
			}
			if len(pool) > 0 {
				s.prefetchFiles(pool)
			}
			// 同一份数据也要进任务详情用的缓存，否则 /api/tasks/history 读到的是
			// 另一套（或空的），界面就会出现顺序错乱、重复、丢消息
			liveRows := make([]map[string]interface{}, 0, len(got))
			for _, r := range got {
				o, ok := r.(map[string]interface{})
				if !ok {
					continue
				}
				who := str(o["who"])
				if who == "" {
					if str(o["role"]) == "user" {
						who = "me"
					} else {
						who = "amoo"
					}
				}
				item := map[string]interface{}{
					"who":  who,
					"text": str(o["text"]),
					"ts":   numOf(o["ts"]),
					"seq":  numOf(o["seq"]),
					"src":  str(o["src"]),
				}
				if th := str(o["think"]); th != "" {
					item["think"] = th
				}
				if fs, ok := o["files"].([]interface{}); ok && len(fs) > 0 {
					item["files"] = fs
				}
				liveRows = append(liveRows, item)
			}
			if len(liveRows) > 0 {
				s.liveAdd(conv, globalLinkStore.LastSeq(conv), liveRows)
			}
			s.pushRoom(map[string]interface{}{
				"t":    "l2",
				"conv": conv,
				"seq":  globalLinkStore.LastSeq(conv),
				"msgs": got,
			})
		}
	}
}

// pushRoom 把手机推来的东西转给本机界面（跳过 bridge，别绕回中转）
func (s *Server) pushRoom(payload map[string]interface{}) {
	if s.hub == nil {
		return
	}
	// 本机界面可能在不同房间号下连进来（配置改过、或页面缓存旧房间），
	// 所以给所有本地连着的界面都推一份，避免只推一个房间推不到
	rooms := s.hub.allRooms()
	raw, err := json.Marshal(payload)
	if err != nil {
		return
	}
	if len(rooms) == 0 {
		return
	}
	for _, room := range rooms {
		for _, m := range room.membersSnapshot() {
			if m.Role == "bridge" || m.ws == nil || m.ws.IsClosed() {
				continue
			}
			_ = m.ws.SendText(string(raw))
		}
	}
}

// rememberPhone 记住这次连通的地址
func (s *Server) rememberPhone(p PhoneLAN) {
	if p.IP == "" {
		return
	}
	s.phoneMu.Lock()
	s.lastGood = p
	s.phoneMu.Unlock()
}

// knownPhone 取上次连通的地址
func (s *Server) knownPhone() (PhoneLAN, bool) {
	s.phoneMu.Lock()
	defer s.phoneMu.Unlock()
	if s.lastGood.IP == "" {
		return PhoneLAN{}, false
	}
	return s.lastGood, true
}

// forgetPhone 已知地址失效了，下次重新发现
func (s *Server) forgetPhone() {
	s.phoneMu.Lock()
	s.lastGood = PhoneLAN{}
	s.phoneMu.Unlock()
}

// startPhoneLive 连手机上的 /ws；断了就重连，内网不通时静默等（走中转的原有通道）
func (s *Server) startPhoneLive() {
	// 中转模式也要试内网：在同一 Wi-Fi 时优先走实时通道，连不上再交给轮询
	s.liveInit()
	lastLog := time.Now()
	for {
		// 已经连过一次：地址记着，断了直接照它重连。
		// 内网 IP 不会自己变，没必要每次重连都重新发现/扫描。
		p, ok := s.knownPhone()
		if !ok {
			p, ok = s.pickPhone()
			if ok {
				s.rememberPhone(p)
			}
		}
		if !ok {
			if time.Since(lastLog) > 60*time.Second {
				log.Printf("[实时通道] 还没发现内网手机，先用轮询兜着")
				lastLog = time.Now()
			}
			time.Sleep(3 * time.Second)
			continue
		}
		u := "ws://" + net.JoinHostPort(p.IP, strconv.Itoa(p.Port)) + "/ws"
		ws, err := Dial(u, 4*time.Second)
		if err != nil {
			// 记着的地址连不上（手机换了网 / 重启后 IP 变了）：丢掉，重新发现一次
			s.forgetPhone()
			if p2, ok2 := s.pickPhone(); ok2 {
				s.rememberPhone(p2)
				continue
			}
			time.Sleep(2 * time.Second)
			continue
		}
		closed := make(chan struct{}, 1)
		ws.OnText = func(t string) { s.handleLive(t) }
		ws.OnClose = func() {
			select {
			case closed <- struct{}{}:
			default:
			}
		}
		s.live.mu.Lock()
		s.live.ws = ws
		keys := make([]string, 0, len(s.live.subs))
		since := map[string]int64{}
		for k := range s.live.subs {
			keys = append(keys, k)
			since[k] = s.live.seq[k]
		}
		s.live.mu.Unlock()
		if len(keys) > 0 {
			if raw, err := json.Marshal(map[string]interface{}{"t": "sub", "keys": keys, "since": since, "l2": true}); err == nil {
				_ = ws.SendText(string(raw))
			}
		}
		log.Printf("[实时通道] 已连上手机 %s", u)

		// 心跳：25 秒一次，断了就退出去重连
		go func(w *WS) {
			for !w.IsClosed() {
				time.Sleep(25 * time.Second)
				if w.IsClosed() {
					return
				}
				_ = w.Ping()
			}
		}(ws)

		select {
		case <-closed:
		case <-time.After(10 * time.Minute):
			ws.Close()
			<-closed
		}
		s.live.mu.Lock()
		if s.live.ws == ws {
			s.live.ws = nil
		}
		s.live.mu.Unlock()
		log.Printf("[实时通道] 断开，准备重连")
		time.Sleep(1500 * time.Millisecond)
	}
}

/* ---------------- 给界面用的实时事件流（SSE） ---------------- */

type sseHub struct {
	mu   sync.Mutex
	subs map[chan string]bool
}

func (s *Server) sseInit() *sseHub {
	if s.events != nil {
		return s.events
	}
	s.events = &sseHub{subs: map[chan string]bool{}}
	return s.events
}

// pushEvent 往所有开着的界面推一条事件
func (s *Server) pushEvent(msg string) {
	h := s.sseInit()
	h.mu.Lock()
	defer h.mu.Unlock()
	for ch := range h.subs {
		select {
		case ch <- msg:
		default:
		}
	}
}

// handleEvents 界面用 EventSource 订阅：有新消息/任务变化立刻收到
func (s *Server) handleEvents(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	flusher, ok := w.(http.Flusher)
	if !ok {
		http.Error(w, "stream unsupported", 500)
		return
	}
	h := s.sseInit()
	ch := make(chan string, 32)
	h.mu.Lock()
	h.subs[ch] = true
	h.mu.Unlock()
	defer func() {
		h.mu.Lock()
		delete(h.subs, ch)
		h.mu.Unlock()
	}()

	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Connection", "keep-alive")
	fmt.Fprint(w, ": ok\n\n")
	flusher.Flush()

	for {
		select {
		case msg := <-ch:
			fmt.Fprintf(w, "data: %s\n\n", msg)
			flusher.Flush()
		case <-time.After(20 * time.Second):
			fmt.Fprint(w, ": ping\n\n")
			flusher.Flush()
		case <-r.Context().Done():
			return
		}
	}
}

// forgetAmoo 会话被删了：本地实时缓存、订阅和列表隐藏标记一起清掉
func (s *Server) forgetAmoo(key string) {
	if key == "" {
		return
	}
	s.liveInit()
	s.live.mu.Lock()
	delete(s.live.msgs, key)
	delete(s.live.seq, key)
	delete(s.live.subs, key)
	s.live.mu.Unlock()
	s.hideTaskID("amoo:" + key)
}

// liveStatus 实时通道状态（排障用）
func (s *Server) liveStatus() map[string]interface{} {
	s.liveInit()
	s.live.mu.Lock()
	defer s.live.mu.Unlock()
	conn := s.live.ws != nil && !s.live.ws.IsClosed()
	keys := make([]string, 0, len(s.live.subs))
	for k := range s.live.subs {
		keys = append(keys, k)
	}
	out := map[string]interface{}{
		"ok": true, "mode": s.cfg.Mode, "connected": conn,
		"subs": keys, "lastFrameAt": s.live.lastAt,
	}
	if p, ok := s.pickPhone(); ok {
		out["phone"] = p.IP + ":" + strconv.Itoa(p.Port)
	}
	return out
}
