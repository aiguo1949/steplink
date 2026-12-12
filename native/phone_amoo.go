package main

// 手机相关接口按职责拆成四个文件：
//   phone_lan.go    内网通道与设备发现
//   phone_amoo.go   Amoo 会话、消息、队列
//   phone_media.go  媒体、文件收发与缓存
//   phone_data.go   相册/短信/通话/联系人/通知/天气/日历等数据接口

import (
	"bytes"
	"sync"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// phoneTasksCacheEntry 一份带过期时间的任务清单
type phoneTasksCacheEntry struct {
	at   int64
	data map[string]interface{}
}

// phoneTasksCached 3 秒内重复请求直接给缓存；按设备分开存，切手机不能串
func (s *Server) phoneTasksCached(device string) (map[string]interface{}, bool) {
	key := device
	s.taskMu.Lock()
	e := s.taskCache[key]
	s.taskMu.Unlock()
	if e != nil && e.data != nil && nowMs()-e.at < 3000 {
		cp := make(map[string]interface{}, len(e.data))
		for k, v := range e.data {
			cp[k] = v
		}
		return cp, true
	}
	m, ok := s.phoneTasks(device)
	if ok && m != nil {
		s.taskMu.Lock()
		if s.taskCache == nil {
			s.taskCache = map[string]*phoneTasksCacheEntry{}
		}
		s.taskCache[key] = &phoneTasksCacheEntry{at: nowMs(), data: m}
		s.taskMu.Unlock()
	}
	return m, ok
}

// phoneFor 按设备挑手机；device 为空时按老的「最近那台」
func (s *Server) phoneFor(device string) (PhoneLAN, bool) {
	if device == "" {
		return s.livePhone()
	}
	if p, ok := s.pickPhoneFor(device); ok {
		return p, true
	}
	return PhoneLAN{}, false
}

// relayIDFor 走中转时发给谁：指定了设备就发给它，否则发给房间里的手机
func (s *Server) relayIDFor(device string) string {
	if device != "" {
		return device
	}
	return s.phoneRelayID()
}

// phoneTasks 直连手机读它自己的任务清单，并把 Amoo 面板里的会话一并带上
func (s *Server) phoneTasks(device string) (map[string]interface{}, bool) {
	var m map[string]interface{}
	var amoo map[string]interface{}
	if p, ok := s.phoneFor(device); ok {
		// 两个接口并行问：串着来最坏要等 24 秒，任务列表就一直是「读取中」
		var tasksM, amooM map[string]interface{}
		var tasksErr, amooErr error
		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			tasksM, tasksErr = s.lanGet(p, "/tasks", 4000*time.Millisecond)
		}()
		go func() {
			defer wg.Done()
			amooM, amooErr = s.lanGet(p, "/gw-tasks?limit=500", 20000*time.Millisecond)
		}()
		wg.Wait()
		if tasksErr == nil {
			m = tasksM
		}
		if amooErr == nil {
			amoo = amooM
		}
		if m == nil && amoo != nil {
			// 手机自己的任务接口挂了，但 Amoo 会话读到了：先用它撑起列表
			m = map[string]interface{}{"ok": true, "tasks": []interface{}{}}
		}
	}
	if m == nil {
		// 内网不通：走中转，任务本身从手机的中转回应里拿，会话清单单独问一次
		id := s.relayIDFor(device)
		if id == "" {
			return nil, false
		}
		got, ok := s.callRemote(map[string]interface{}{"action": "list", "to": id}, 12*time.Second)
		if !ok {
			return nil, false
		}
		m = got
		if got2, ok2 := s.callRemote(map[string]interface{}{"action": "gwTasks", "to": id, "limit": 500}, 20*time.Second); ok2 {
			amoo = got2
		}
	}
	if amoo != nil {
		if items, ok := amoo["items"].([]interface{}); ok && len(items) > 0 {
			tasks, _ := m["tasks"].([]interface{})
			have := map[string]bool{}
			for _, t := range tasks {
				if o, ok := t.(map[string]interface{}); ok {
					if id := fmt.Sprint(o["id"]); id != "" {
						have[id] = true
					}
				}
			}
			for _, it := range items {
				o, ok := it.(map[string]interface{})
				if !ok {
					continue
				}
				title := fmt.Sprint(o["title"])
				id := fmt.Sprint(o["id"])
				// 按 id 去重：同名会话是两条不同对话，别被合并掉
				if title == "" || have[id] {
					continue
				}
				have[id] = true
				item := map[string]interface{}{
					"id":      fmt.Sprint(o["id"]),
					"key":     fmt.Sprint(o["key"]),
					"title":   title,
					"status":  "pending",
					"source":  "amoo",
					"virtual": true,
				}
				// 置顶标记和更新时间要带过去，否则电脑端排不出和手机一样的顺序
				if v, ok := o["pinned"].(bool); ok {
					item["pinned"] = v
				}
				if v, ok := o["updatedAt"].(float64); ok && v > 0 {
					item["updatedAt"] = int64(v)
				}
				tasks = append(tasks, item)
			}
			m["tasks"] = tasks
			if st, ok := m["stats"].(map[string]interface{}); ok {
				st["total"] = len(tasks)
				st["pending"] = len(tasks) - intOf(st["done"]) - intOf(st["doing"])
			}
		}
	}
	return m, true
}

// phoneAmooSend 把一句话送进手机 Amoo 面板里的某个会话
func (s *Server) phoneAmooSend(title, text string) (map[string]interface{}, bool) {
	p, ok := s.livePhone()
	if !ok {
		return nil, false
	}
	body, _ := json.Marshal(map[string]interface{}{"title": title, "text": text})
	cli := &http.Client{Timeout: 45 * time.Second}
	u := withToken(p.base()+"/amoo-send", s.cfg.Token)
	req, err := http.NewRequest(http.MethodPost, u, bytes.NewReader(body))
	if err != nil {
		return nil, false
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := cli.Do(req)
	if err != nil {
		return nil, false
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil || resp.StatusCode != 200 {
		return nil, false
	}
	var m map[string]interface{}
	if json.Unmarshal(raw, &m) != nil {
		return nil, false
	}
	m["from"] = "phone"
	return m, true
}

// phoneSessionsSync 会话增量：since 之后变了什么（含删除墓碑）。
// 内网直连优先，连不上再走中转，和消息同步一个套路。
// reset=true 表示手机那边的日志已经对不上这个游标了，返回值里带整份 items。
func (s *Server) phoneSessionsSync(device string, since int) (map[string]interface{}, bool) {
	var m map[string]interface{}
	if p, ok := s.phoneFor(device); ok {
		q := "/gw-sync?limit=500&since=" + strconv.Itoa(since)
		if got, err := s.lanGet(p, q, 12*time.Second); err == nil {
			m = got
		}
	}
	if m == nil {
		if id := s.relayIDFor(device); id != "" {
			if got, ok2 := s.callRemote(map[string]interface{}{
				"action": "gwTasksSync", "to": id, "since": since, "limit": 500,
			}, 15*time.Second); ok2 {
				m = got
			}
		}
	}
	if m == nil {
		return nil, false
	}
	if v, _ := m["ok"].(bool); !v {
		return nil, false
	}
	return m, true
}

func (s *Server) phoneSync(device, key string, since int64) (map[string]interface{}, bool) {
	if key == "" {
		return nil, false
	}
	var m map[string]interface{}
	if p, ok := s.phoneFor(device); ok {
		q := "/sync?key=" + url.QueryEscape(key) + "&since=" + strconv.FormatInt(since, 10)
		if got, err := s.lanGet(p, q, 15*time.Second); err == nil {
			m = got
		}
	}
	if m == nil {
		// 内网不通就走中转，效果一样，只是慢一点
		if id := s.relayIDFor(device); id != "" {
			if got, ok := s.callRemote(map[string]interface{}{
				"action": "gwSync", "to": id, "key": key, "since": since,
			}, 15*time.Second); ok {
				m = got
			}
		}
	}
	if m == nil {
		return nil, false
	}
	if v, _ := m["ok"].(bool); !v {
		return nil, false
	}
	rows, _ := m["messages"].([]interface{})
	out := make([]map[string]interface{}, 0, len(rows))
	for _, r := range rows {
		o, ok := r.(map[string]interface{})
		if !ok {
			continue
		}
		text := msgText(o)
		think := thinkOfMessage(o)
		toolsAny, _ := o["tools"].([]interface{})
		// 只有工具调用、还没落正文的消息也要留着，电脑端靠它显示「思考中」
		if text == "" && think == "" && len(toolsAny) == 0 {
			continue
		}
		who := fmt.Sprint(o["who"])
		if who == "" {
			who = "amoo"
		}
		ts := int64(0)
		switch v := o["timestamp"].(type) {
		case float64:
			ts = int64(v)
		case int64:
			ts = v
		}
		seq := int64(0)
		switch v := o["seq"].(type) {
		case float64:
			seq = int64(v)
		case int64:
			seq = v
		}
		src := fmt.Sprint(o["src"])
		if src == "" {
			if who == "me" {
				src = "phone"
			} else {
				src = "amoo"
			}
		}
		item := map[string]interface{}{
			"who": who, "text": text, "ts": ts, "seq": seq, "src": src,
		}
		if think != "" {
			item["think"] = think
		}
		if tools, ok := o["tools"].([]interface{}); ok && len(tools) > 0 {
			item["tools"] = tools
		}
		out = append(out, item)
	}
	maxSeq := int64(0)
	switch v := m["seq"].(type) {
	case float64:
		maxSeq = int64(v)
	case int64:
		maxSeq = v
	}
	return map[string]interface{}{"ok": true, "log": out, "count": len(out), "seq": maxSeq}, true
}

func (s *Server) phoneGwHistory(device, key string, limit int) (map[string]interface{}, bool) {
	if key == "" {
		return nil, false
	}
	if limit <= 0 {
		limit = 60
	}
	var m map[string]interface{}
	if p, ok := s.phoneFor(device); ok {
		q := "/gw-history?key=" + url.QueryEscape(key) + "&limit=" + strconv.Itoa(limit)
		if got, err := s.lanGet(p, q, 15*time.Second); err == nil {
			m = got
		}
	}
	if m == nil {
		if id := s.relayIDFor(device); id != "" {
			if got, ok := s.callRemote(map[string]interface{}{
				"action": "gwHistory", "to": id, "key": key, "limit": limit,
			}, 20*time.Second); ok {
				m = got
			}
		}
	}
	if m == nil {
		return nil, false
	}
	if v, _ := m["ok"].(bool); !v {
		return nil, false
	}
	payload, _ := m["payload"].(map[string]interface{})
	rows, _ := payload["messages"].([]interface{})
	out := make([]map[string]interface{}, 0, len(rows))
	for _, r := range rows {
		o, ok := r.(map[string]interface{})
		if !ok {
			continue
		}
		text := msgText(o)
		think := thinkOfMessage(o)
		if strings.TrimSpace(text) == "" && strings.TrimSpace(think) == "" {
			continue
		}
		role := fmt.Sprint(o["role"])
		who := "amoo"
		src := "amoo"
		if role == "user" {
			who = "me"
			src = fmt.Sprint(o["src"])
			if src == "" {
				src = "phone"
			}
		}
		seq := int64(0)
		switch v := o["seq"].(type) {
		case float64:
			seq = int64(v)
		case int64:
			seq = v
		}
		ts := int64(0)
		switch v := o["timestamp"].(type) {
		case float64:
			ts = int64(v)
		case int64:
			ts = v
		}
		item := map[string]interface{}{"who": who, "text": text, "ts": ts, "seq": seq, "src": src}
		if think != "" {
			item["think"] = think
		}
		out = append(out, item)
	}
	return map[string]interface{}{"ok": true, "log": out, "count": len(out)}, true
}

// phoneGwSend 通过手机本机的 OpenClaw 网关，把一句话发进指定 Amoo 会话
func (s *Server) phoneGwSend(key, text string, newSession ...bool) (map[string]interface{}, bool) {
	fresh := len(newSession) > 0 && newSession[0]
	if p, ok := s.livePhone(); !ok {
		// 内网不通就走中转，发消息也一样
		if id := s.phoneRelayID(); id != "" {
			p := map[string]interface{}{
				"action": "gwSend", "to": id, "key": key, "text": text, "src": "pc",
			}
			if fresh {
				p["newSession"] = true
			}
			if m, ok2 := s.callRemote(p, 40*time.Second); ok2 {
				if v, _ := m["ok"].(bool); v {
					m["from"] = "phone"
					m["via"] = "relay"
					return m, true
				}
			}
		}
		return nil, false
	} else {
		return s.phoneGwSendLan(p, key, text, fresh)
	}
}

func (s *Server) phoneGwSendLan(p PhoneLAN, key, text string, fresh ...bool) (map[string]interface{}, bool) {
	payload := map[string]interface{}{"key": key, "text": text, "src": "pc"}
	if len(fresh) > 0 && fresh[0] {
		payload["newSession"] = true
	}
	body, _ := json.Marshal(payload)
	cli := &http.Client{Timeout: 40 * time.Second}
	u := withToken(p.base()+"/gw-send", s.cfg.Token)
	req, err := http.NewRequest(http.MethodPost, u, bytes.NewReader(body))
	if err != nil {
		return nil, false
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := cli.Do(req)
	if err != nil {
		return nil, false
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil || resp.StatusCode != 200 {
		return nil, false
	}
	var m map[string]interface{}
	if json.Unmarshal(raw, &m) != nil {
		return nil, false
	}
	if v, _ := m["ok"].(bool); !v {
		return m, false
	}
	m["from"] = "phone"
	m["result"] = "已发送到 Amoo 会话「" + key + "」：" + text
	return m, true
}

// phoneAbort 中止手机端正在跑的这一轮（发错了能立刻叫停）
func (s *Server) phoneAbort(key string) (map[string]interface{}, bool) {
	if p, ok := s.livePhone(); ok {
		u := withToken(p.base()+"/amoo-abort?key="+url.QueryEscape(key), s.cfg.Token)
		cli := &http.Client{Timeout: 30 * time.Second}
		if resp, err := cli.Get(u); err == nil {
			raw, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
			resp.Body.Close()
			var m map[string]interface{}
			if json.Unmarshal(raw, &m) == nil {
				if v, _ := m["ok"].(bool); v {
					m["via"] = "lan"
					return m, true
				}
			}
		}
	}
	if id := s.phoneRelayID(); id != "" {
		if m, ok := s.callRemote(map[string]interface{}{
			"action": "gwAbort", "to": id, "key": key,
		}, 40*time.Second); ok {
			if v, _ := m["ok"].(bool); v {
				m["via"] = "relay"
				return m, true
			}
			return m, false
		}
	}
	return nil, false
}

// phoneDelete 让手机把 Amoo 会话真删掉（连 Amoo 那边一起删）
func (s *Server) phoneDelete(key string) (map[string]interface{}, bool) {
	if key == "" {
		return nil, false
	}
	ph, okPh := s.livePhone()
	if !okPh {
		ph, okPh = s.pickPhone()
	}
	if okPh {
		u := withToken(ph.base()+"/amoo-delete?key="+url.QueryEscape(key), s.cfg.Token)
		cli := &http.Client{Timeout: 25 * time.Second}
		if resp, err := cli.Get(u); err == nil {
			raw, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
			resp.Body.Close()
			var m map[string]interface{}
			if json.Unmarshal(raw, &m) == nil {
				if v, _ := m["ok"].(bool); v {
					m["via"] = "lan"
					return m, true
				}
			}
		}
	}
	if id := s.phoneRelayID(); id != "" {
		if m, ok := s.callRemote(map[string]interface{}{
			"action": "gwDelete", "to": id, "key": key,
		}, 40*time.Second); ok {
			if v, _ := m["ok"].(bool); v {
				m["via"] = "relay"
				return m, true
			}
			return m, false
		}
	}
	return nil, false
}

// handleAbort 电脑端「中止」按钮
func (s *Server) handleAbort(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	key := strings.TrimPrefix(strings.TrimSpace(r.URL.Query().Get("key")), "amoo:")
	if key == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少会话"})
		return
	}
	if m, ok := s.phoneAbort(key); ok {
		writeJSON(w, 200, m)
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机没连上，中止没送到"})
}

// phoneTaskOp 在手机任务清单上新建 / 改状态 / 删除
func (s *Server) phoneTaskOp(payload map[string]interface{}) (map[string]interface{}, bool) {
	p, ok := s.livePhone()
	if !ok {
		return nil, false
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return nil, false
	}
	m, err := s.lanPost(p, "/tasks", raw, 6*time.Second)
	if err != nil {
		return nil, false
	}
	return m, true
}

// phoneRun 让手机端当场执行一句话（任务库只在手机这一份，执行完把结果写回同一条任务）
func (s *Server) phoneRun(payload map[string]interface{}, timeout time.Duration) (map[string]interface{}, bool) {
	p, ok := s.livePhone()
	if !ok {
		return nil, false
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return nil, false
	}
	m, err := s.lanPost(p, "/run", raw, timeout)
	if err != nil {
		return nil, false
	}
	return m, true
}

// handleQueue 排队中的消息清单（电脑端显示在输入框上面）
func (s *Server) handleQueue(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	key := strings.TrimPrefix(strings.TrimSpace(r.URL.Query().Get("key")), "amoo:")
	out := map[string]interface{}{"ok": true, "items": []interface{}{}}
	if key == "" {
		writeJSON(w, 200, out)
		return
	}
	if p, ok := s.livePhone(); ok {
		q := "/amoo-queue?key=" + url.QueryEscape(key)
		if m, err := s.lanGet(p, q, 6*time.Second); err == nil {
			writeJSON(w, 200, m)
			return
		}
	}
	// 内网不通就从中转问手机（排队消息也得能实时看到）
	if id := s.phoneRelayID(); id != "" {
		if m, ok := s.callRemote(map[string]interface{}{
			"action": "gwQueue", "to": id, "key": key,
		}, 12*time.Second); ok {
			m["via"] = "relay"
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 200, out)
}

// handleQueueCancel 撤销一条还没发出去的排队消息
func (s *Server) handleQueueCancel(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	var body struct {
		Key string `json:"key"`
		ID  string `json:"id"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	key := strings.TrimPrefix(strings.TrimSpace(body.Key), "amoo:")
	if key == "" || body.ID == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少参数"})
		return
	}
	if p, ok := s.livePhone(); ok {
		q := "/amoo-queue-cancel?key=" + url.QueryEscape(key) + "&id=" + url.QueryEscape(body.ID)
		if m, err := s.lanGet(p, q, 6*time.Second); err == nil {
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 502, map[string]interface{}{"ok": false, "error": "手机没连上"})
}

// phoneNewAmoo 在手机 Amoo 里开一个新会话并送进第一句话，返回会话 key
// markOwner 为 true 表示这个会话是电脑自己的任务（要在电脑列表里显示、手机列表里不显示）；
// 在手机设备下新建的会话属于手机，不能标成电脑发起
func (s *Server) phoneNewAmoo(text string, markOwner bool) (string, bool) {
	text = strings.TrimSpace(text)
	if text == "" {
		return "", false
	}
	key := fmt.Sprintf("agent:main:%08x-%04x-%04x-%04x-%012x",
		time.Now().UnixNano()&0xffffffff, uint16(time.Now().UnixNano()>>32)&0xffff,
		uint16(os.Getpid())&0xffff, uint16(time.Now().UnixNano()>>16)&0xffff,
		time.Now().UnixNano()&0xffffffffffff)
	// 只有电脑自己的任务会话才标「电脑发起」，之后用户在这个会话里继续聊也不会再改归属
	if _, ok := s.phoneGwSend(key, text, markOwner); !ok {
		return "", false
	}
	return key, true
}
