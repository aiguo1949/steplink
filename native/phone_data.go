package main

// 手机相关接口按职责拆成四个文件：
//   phone_lan.go    内网通道与设备发现
//   phone_amoo.go   Amoo 会话、消息、队列
//   phone_media.go  媒体、文件收发与缓存
//   phone_data.go   相册/短信/通话/联系人/通知/天气/日历等数据接口

import (
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"strconv"
	"sync"
	"net/url"
	"strings"
	"time"
)

// handlePhoneStatus 通道与设备状态
func (s *Server) handlePhoneStatus(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	mode, p := s.phoneMode()
	out := map[string]interface{}{
		"ok":   true,
		"mode": mode,
	}
	if devs := s.phoneDevices(); len(devs) > 0 {
		out["devices"] = devs
	}
	switch mode {
	case "lan":
		out["modeText"] = "内网直连"
		out["phone"] = p
		// 顺手问一下手机要了哪些权限、有哪些能力
		if info, err := s.lanGet(p, "/ping", 1200*time.Millisecond); err == nil {
			out["info"] = info
		} else {
			out["mode"] = "lan-unreachable"
			out["modeText"] = "内网发现但连不上"
			out["error"] = err.Error()
		}
	case "wan":
		snap := s.getSnapshot()
		out["modeText"] = "外网（手机上传）"
		if snap != nil {
			out["updated"] = snap.Updated
			out["device"] = snap.Device
			out["counts"] = map[string]int{
				"sms":   len(snap.SMS),
				"calls": len(snap.Calls),
				"media": len(snap.Media),
			}
		}
	default:
		out["modeText"] = "未找到手机"
	}
	writeJSON(w, 200, out)
}

// wanPhone 跨网手机：id/名字 + 清单里的在线结论
type wanPhone struct {
	id, name string
	online   bool
}

// wanPhones 跨网手机清单。
// 不能只认房间成员：房间名单靠中转 presence 推过来，漏一次首页就整块空了。
// 这里把「房间成员」和「中转推来的设备清单」合并，跟设备列表口径保持一致。
func (s *Server) wanPhones() []wanPhone {
	out := []wanPhone{}
	seen := map[string]bool{}
	add := func(id, name string, online bool) {
		id = strings.TrimSpace(id)
		if id == "" || seen[id] {
			return
		}
		seen[id] = true
		out = append(out, wanPhone{id: id, name: name, online: online})
	}
	var rooms []*Room
	if s.cfg.Mode == "relay" {
		rooms = s.hub.allRooms()
	} else if r := s.hub.Room(s.cfg.Room); r != nil {
		rooms = []*Room{r}
	}
	live := s.cfg.Mode == "relay" || s.isBridgeUp()
	for _, room := range rooms {
		for _, p := range room.Peers() {
			if str(p["role"]) == "mobile" {
				add(str(p["id"]), str(p["name"]), live)
			}
		}
	}
	for _, d := range s.RemoteDevices() {
		if d.Role == "phone" {
			add(d.ID, d.Name, d.Online && live)
		}
	}
	return out
}

// handlePhoneOverview 首页总览：每台手机一行，带电量、存储、内网地址、token 用量和任务数
func (s *Server) handlePhoneOverview(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	type target struct {
		id   string
		name string
		p    PhoneLAN
		lan  bool
		wan  bool
		wanOn bool
		snap bool
	}
	list := []target{}
	seen := map[string]bool{}
	for _, p := range s.finder.List() {
		if p.ID == "" || seen[p.ID] {
			continue
		}
		seen[p.ID] = true
		list = append(list, target{id: p.ID, name: p.Name, p: p, lan: true})
	}
	// 跨网的手机：内网发现看不到，只能从房间里认。以前首页只认内网，
	// 手机一出门这台机器就从首页消失了，现在照样列出来、照样显示在线。
	for _, p := range s.wanPhones() {
		if p.id == "" || seen[p.id] {
			continue
		}
		seen[p.id] = true
		list = append(list, target{id: p.id, name: p.name, wan: true, wanOn: p.online})
	}
	for _, sn := range s.snapshotDevices() {
		id := str(sn["id"])
		if id == "" || seen[id] {
			continue
		}
		seen[id] = true
		// 只剩快照：这台手机既不在内网也没进中转房间，标灰并说清原因
		list = append(list, target{id: id, name: id, snap: true})
	}

	out := make([]map[string]interface{}, len(list))
	var wg sync.WaitGroup
	for i := range list {
		wg.Add(1)
		go func(i int, t target) {
			defer wg.Done()
			d := map[string]interface{}{"id": t.id, "name": t.name, "online": false}
			if t.lan {
				d["via"] = "lan"
			}
			if t.snap {
				// 内网没发现、房间名单里也没有：手机多半没连中转
				d["via"] = "none"
				d["note"] = "手机没连中转：在手机 App 里填中转地址，或连回同一个 Wi-Fi"
			}
			if t.wan {
				// 在线与否先按设备清单的口径来，探活只是补数据；
				// 探活失败不能把「其实连得上」的手机标成离线
				d["online"] = t.wanOn
				// 先探活：通了再问用量和任务，离线就只标灰，不白等
				ping, okPing := s.callRemote(map[string]interface{}{"action": "gwPing", "to": t.id}, 8*time.Second)
				if okPing && ping != nil {
					d["online"] = true
					if info, ok := ping["info"].(map[string]interface{}); ok {
						for _, k := range []string{"ip", "addr", "model", "battery", "charging", "storageTotal", "storageFree"} {
							if v, ok := info[k]; ok {
								d[k] = v
							}
						}
					}
					if u, ok := s.callRemote(map[string]interface{}{"action": "gwUsage", "to": t.id, "limit": 40}, 8*time.Second); ok && u != nil {
						if us, ok := u["usage"].(map[string]interface{}); ok {
							for _, k := range []string{"total", "input", "output", "sessions", "loading"} {
								if v, ok := us[k]; ok {
									d["token_"+k] = v
								}
							}
						}
					}
					// 任务数走带缓存的那条，首页轮询不会每次都拉全量；
					// 它要求手机的本地任务接口也通，不通用 Amoo 会话数兜一下
					got := false
					if tk, ok := s.phoneTasksCached(t.id); ok && tk != nil {
						if v, ok := tk["total"]; ok {
							d["tasks"] = v
							got = true
						}
					}
					if !got {
						if g, ok := s.callRemote(map[string]interface{}{
							"action": "gwTasks", "to": t.id, "limit": 500}, 15*time.Second); ok && g != nil {
							if items, ok := g["items"].([]interface{}); ok {
								d["tasks"] = len(items)
							}
						}
					}
				} else if t.wanOn {
					d["note"] = "在房间里，但这会儿没应答"
				} else {
					d["note"] = "跨网没连上（手机没连中转或中转断了）"
				}
				d["via"] = "wan"
				out[i] = d
				return
			}
			if t.lan {
				if info, err := s.lanGet(t.p, "/ping", 1800*time.Millisecond); err == nil {
					d["online"] = true
					for _, k := range []string{"ip", "addr", "model", "battery", "charging", "storageTotal", "storageFree"} {
						if v, ok := info[k]; ok {
							d[k] = v
						}
					}
				}
				if u, err := s.lanGet(t.p, "/amoo-usage", 2500*time.Millisecond); err == nil {
					for _, k := range []string{"total", "input", "output", "sessions", "loading"} {
						if v, ok := u[k]; ok {
							d["token_"+k] = v
						}
					}
				}
				// 手机那边 total 就是本次返回的条数，limit=1 只能数到 1 条，必须拉全再数
				if tk, err := s.lanGet(t.p, "/gw-tasks?limit=500", 6000*time.Millisecond); err == nil {
					if v, ok := tk["total"]; ok {
						d["tasks"] = v
					}
				}
			}
			out[i] = d
		}(i, list[i])
	}
	wg.Wait()
	writeJSON(w, 200, map[string]interface{}{"ok": true, "devices": out})
}

// handlePhoneScreen 远程操控：把手机截屏（已压成 JPEG）直接转给界面
func (s *Server) handlePhoneScreen(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	q := r.URL.Query()
	device := q.Get("device")
	wd := strings.TrimSpace(q.Get("w"))
	if wd == "" {
		wd = "720"
	}
	ql := strings.TrimSpace(q.Get("q"))
	if ql == "" {
		ql = "60"
	}
	if p, ok := s.pickPhoneFor(device); ok {
		raw, ctype, err := s.lanRaw(p, "/screen.jpg?w="+url.QueryEscape(wd)+"&q="+url.QueryEscape(ql), 3*time.Second)
		if err == nil && len(raw) > 0 {
			if ctype == "" {
				ctype = "image/jpeg"
			}
			w.Header().Set("Content-Type", ctype)
			w.Header().Set("Cache-Control", "no-store")
			_, _ = w.Write(raw)
			return
		}
	}
	// 跨网：内网连不上，让手机把截图编成 base64 经中转送回来
	if m, ok := s.wanCtl(device, "screen", map[string]interface{}{"w": wd, "q": ql}, 8*time.Second); ok && m != nil {
		if raw, err := base64.StdEncoding.DecodeString(str(m["b64"])); err == nil && len(raw) > 0 {
			w.Header().Set("Content-Type", "image/jpeg")
			w.Header().Set("Cache-Control", "no-store")
			_, _ = w.Write(raw)
			return
		}
	}
	http.Error(w, "screen failed", 502)
}

// handlePhoneCastStart 电脑端点了「控制」：让手机把系统投屏授权弹窗拉起来
func (s *Server) handlePhoneCastStart(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	device := r.URL.Query().Get("device")
	if p, ok := s.pickPhoneFor(device); ok {
		if m, err := s.lanGet(p, "/cast/request", 5*time.Second); err == nil && m != nil {
			writeJSON(w, 200, m)
			return
		}
	}
	if m, ok := s.wanCtl(device, "caststart", nil, 8*time.Second); ok && m != nil {
		writeJSON(w, 200, m)
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机没响应（内网和中转都没通）"})
}

// handlePhoneCastState 手机有没有在投屏、已经多久没出帧
func (s *Server) handlePhoneCastState(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	device := r.URL.Query().Get("device")
	if p, ok := s.pickPhoneFor(device); ok {
		if m, err := s.lanGet(p, "/cast/state", 2*time.Second); err == nil && m != nil {
			writeJSON(w, 200, m)
			return
		}
	}
	if m, ok := s.wanCtl(device, "caststate", nil, 6*time.Second); ok && m != nil {
		writeJSON(w, 200, m)
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "running": false, "error": "手机没响应（内网和中转都没通）"})
}

// handlePhoneCastMJPEG 把手机的投屏流原样转发给浏览器（multipart/x-mixed-replace）
func (s *Server) handlePhoneCastMJPEG(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	device := r.URL.Query().Get("device")
	p, ok := s.pickPhoneFor(device)
	if !ok {
		// 跨网：手机把帧推上来，这边转成 multipart 给 img
		s.wanCastStream(w, r, device, false)
		return
	}
	req, err := http.NewRequest("GET", p.base()+"/castmjpg", nil)
	if err != nil {
		http.Error(w, "bad request", 500)
		return
	}
	cli := &http.Client{Timeout: 0} // 流式，不能设总超时
	resp, err := cli.Do(req)
	if err != nil {
		http.Error(w, "cast unavailable", 502)
		return
	}
	defer resp.Body.Close()
	w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=slframe")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(200)
	flusher, _ := w.(http.Flusher)
	buf := make([]byte, 64<<10)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
		}
		if rerr != nil {
			return
		}
	}
}

// handlePhoneCastH264 把手机的 H.264 裸流转发给浏览器（每帧 4 字节长度前缀）
func (s *Server) handlePhoneCastH264(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	device := r.URL.Query().Get("device")
	p, ok := s.pickPhoneFor(device)
	if !ok {
		// 跨网：H.264 帧由手机推上来，这里原样吐给浏览器的解码器
		s.wanCastStream(w, r, device, true)
		return
	}
	req, err := http.NewRequest("GET", p.base()+"/casth264", nil)
	if err != nil {
		http.Error(w, "bad request", 500)
		return
	}
	cli := &http.Client{Timeout: 0}
	resp, err := cli.Do(req)
	if err != nil {
		http.Error(w, "cast unavailable", 502)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		http.Error(w, "cast unavailable", 502)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(200)
	flusher, _ := w.(http.Flusher)
	buf := make([]byte, 64<<10)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
		}
		if rerr != nil {
			return
		}
	}
}

// handlePhoneCtrl 远程操控：点按 / 滑动 / 三大金刚键
func (s *Server) handlePhoneCtrl(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	q := r.URL.Query()
	device := q.Get("device")
	act := q.Get("act")
	var path string
	switch act {
	case "tap":
		path = "/tap?x=" + url.QueryEscape(q.Get("x")) + "&y=" + url.QueryEscape(q.Get("y")) +
			"&cw=" + url.QueryEscape(q.Get("cw")) + "&ch=" + url.QueryEscape(q.Get("ch"))
	case "swipe":
		path = "/swipe?x1=" + url.QueryEscape(q.Get("x1")) + "&y1=" + url.QueryEscape(q.Get("y1")) +
			"&x2=" + url.QueryEscape(q.Get("x2")) + "&y2=" + url.QueryEscape(q.Get("y2")) +
			"&ms=" + url.QueryEscape(q.Get("ms")) +
			"&cw=" + url.QueryEscape(q.Get("cw")) + "&ch=" + url.QueryEscape(q.Get("ch"))
	case "key":
		path = "/key?name=" + url.QueryEscape(q.Get("name"))
	case "text":
		path = "/text?t=" + url.QueryEscape(q.Get("t")) +
			"&del=" + url.QueryEscape(q.Get("del")) + "&enter=" + url.QueryEscape(q.Get("enter")) +
			"&probe=" + url.QueryEscape(q.Get("probe"))
	default:
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "不支持的操作"})
		return
	}
	p, lanOK := s.pickPhoneFor(device)
	if lanOK {
		if m, err := s.lanGet(p, path, 5*time.Second); err == nil && m != nil {
			writeJSON(w, 200, m)
			return
		}
	}
	// 跨网：同一条指令改成经中转发给手机
	extra := map[string]interface{}{}
	for _, k := range []string{"x", "y", "x1", "y1", "x2", "y2", "cw", "ch", "ms", "del"} {
		if v := q.Get(k); v != "" {
			if n, err := strconv.Atoi(v); err == nil {
				extra[k] = n
			}
		}
	}
	for _, k := range []string{"name", "t", "probe"} {
		if v := q.Get(k); v != "" {
			extra[k] = v
		}
	}
	if enter := q.Get("enter"); enter == "1" || enter == "true" {
		extra["enter"] = true
	}
	if m, ok := s.wanCtl(device, act, extra, 10*time.Second); ok && m != nil {
		writeJSON(w, 200, m)
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机没响应（内网和中转都没通）"})
}

// phoneDevices 可选设备：先列内网在线的，再补上只在快速照里出现过的
func (s *Server) phoneDevices() []map[string]interface{} {
	out := []map[string]interface{}{}
	seen := map[string]bool{}
	for _, p := range s.finder.List() {
		if p.ID == "" || seen[p.ID] {
			continue
		}
		seen[p.ID] = true
		out = append(out, map[string]interface{}{
			"id": p.ID, "name": p.Name, "online": true, "mode": "lan",
		})
	}
	for _, sn := range s.snapshotDevices() {
		id := str(sn["id"])
		if id == "" || seen[id] {
			continue
		}
		seen[id] = true
		out = append(out, map[string]interface{}{
			"id": id, "name": id, "online": false, "mode": "wan", "updated": sn["updated"],
		})
	}
	return out
}

// phoneData 统一取数：能内网就内网，不行用上传的快照，都没有就说清楚
func (s *Server) phoneData(w http.ResponseWriter, r *http.Request, lanPath string, snap func(*PhoneSnapshot) []map[string]interface{}, key string) {
	lastErr := ""
	// 指定了设备就只认那一台：读不到也不拿别的手机顶，免得三台数据串在一起
	if dev := r.URL.Query().Get("device"); dev != "" {
		if p, ok := s.pickPhoneFor(dev); ok {
			if m, err := s.lanGet(p, lanPath, 6*time.Second); err == nil {
				m["mode"] = "lan"
				m["phone"] = p.Name
				m["device"] = dev
				writeJSON(w, 200, m)
				return
			} else {
				lastErr = err.Error()
			}
		}
		if snap != nil {
			if sn := s.getSnapshotOf(dev); sn != nil {
				items := snap(sn)
				if items == nil {
					items = []map[string]interface{}{}
				}
				writeJSON(w, 200, map[string]interface{}{
					"ok": true, "mode": "wan", "device": dev, "items": items,
					"note": "这台手机不在同一 Wi-Fi，这里是它上传的最近一批" + key,
				})
				return
			}
		}
		if lastErr == "" {
			lastErr = "这台手机既不在内网，也没上传过数据"
		}
		writeJSON(w, 200, map[string]interface{}{
			"ok": false, "mode": "none", "device": dev, "error": lastErr,
		})
		return
	}
	if p, ok := s.livePhone(); ok {
		m, err := s.lanGet(p, lanPath, 6*time.Second)
		if err == nil {
			m["mode"] = "lan"
			m["phone"] = p.Name
			writeJSON(w, 200, m)
			return
		}
		lastErr = err.Error()
	} else if p, found := s.finder.Best(s.cfg.Room); found {
		// 手机在发现列表里，但刚才的连通性检查没过 —— 再试一次，把真正的原因说出来
		if _, err := s.lanGet(p, lanPath, 6*time.Second); err != nil {
			lastErr = err.Error()
		}
	}
	if snap != nil {
		if sn := s.remoteSnapshot(); sn != nil {
			items := snap(sn)
			if items == nil {
				items = []map[string]interface{}{}
			}
			writeJSON(w, 200, map[string]interface{}{
				"ok": true, "mode": "wan", "items": items,
				"note": "手机不在同一个 Wi-Fi，这里是手机上传的最近一批" + key,
			})
			return
		}
	}
	msg := "没找到手机：同一个 Wi-Fi 会自动发现；在外面就让采集端把地址填成中转服务器地址"
	if lastErr != "" {
		msg = "找到手机了但读不出来：" + lastErr
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": false, "mode": "none", "error": msg,
	})
}

func (s *Server) handlePhoneSMS(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	limit := r.URL.Query().Get("limit")
	if limit == "" {
		limit = "80"
	}
	s.phoneData(w, r, "/sms?limit="+url.QueryEscape(limit),
		func(sn *PhoneSnapshot) []map[string]interface{} { return sn.SMS }, "短信")
}
func (s *Server) handlePhoneCalls(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	limit := r.URL.Query().Get("limit")
	if limit == "" {
		limit = "80"
	}
	s.phoneData(w, r, "/calls?limit="+url.QueryEscape(limit),
		func(sn *PhoneSnapshot) []map[string]interface{} { return sn.Calls }, "通话记录")
}
func (s *Server) handlePhoneContacts(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if p, ok := s.pickPhoneFor(r.URL.Query().Get("device")); ok {
		if m, err := s.lanGet(p, "/contacts", 6*time.Second); err == nil {
			m["mode"] = "lan"
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": false, "mode": "wan", "error": "通讯录要同一个 Wi-Fi 才能读",
	})
}

func (s *Server) handlePhoneFiles(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if p, ok := s.pickPhoneFor(r.URL.Query().Get("device")); ok {
		if m, err := s.lanGet(p, "/files?path="+url.QueryEscape(r.URL.Query().Get("path")), 6*time.Second); err == nil {
			m["mode"] = "lan"
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": false, "mode": "wan",
		"error": "浏览手机文件要同一个 Wi-Fi，外网只同步短信、通话和相册列表",
	})
}

// handlePhoneNotifs 手机上的通知列表（电脑端展示 + 直接回复）
func (s *Server) handlePhoneNotifs(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	ph, ok := s.pickPhoneFor(r.URL.Query().Get("device"))
	if !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机不在同一个 Wi-Fi"})
		return
	}
	if m, err := s.lanGet(ph, "/notifs?limit=60", 8*time.Second); err == nil {
		writeJSON(w, 200, m)
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "error": s.phoneFailReason()})
}

// handlePhoneReply 在电脑端直接回复：通知（微信/QQ 等）或短信
func (s *Server) handlePhoneReply(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Kind string `json:"kind"` // notice / sms
		Key  string `json:"key"`
		To   string `json:"to"`
		Text string `json:"text"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.Text) == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少回复内容"})
		return
	}
	path := "/notif-reply"
	if body.Kind == "sms" {
		path = "/sms-send"
	}
	payload, _ := json.Marshal(map[string]string{"key": body.Key, "to": body.To, "text": body.Text})
	ph, ok := s.pickPhoneFor(r.URL.Query().Get("device"))
	if ok {
		if m, err := s.lanPost(ph, path, payload, 20*time.Second); err == nil {
			if v, _ := m["ok"].(bool); v {
				writeJSON(w, 200, m)
				return
			}
			writeJSON(w, 200, m)
			return
		}
	}
	if rid := s.phoneRelayID(); rid != "" {
		action := "gwNotifReply"
		if body.Kind == "sms" {
			action = "gwSmsSend"
		}
		if m, ok2 := s.callRemote(map[string]interface{}{
			"action": action, "to": rid, "key": body.Key, "num": body.To, "text": body.Text,
		}, 30*time.Second); ok2 {
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "error": s.phoneFailReason()})
}

// handlePhoneUpload 手机外网上传快照
func (s *Server) handlePhoneUpload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	// 图片/文件：直接把字节扔进手机（界面上传走的也是这个口）
	if ct := r.Header.Get("Content-Type"); !strings.Contains(ct, "application/json") {
		s.handlePhoneFileUpload(w, r)
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 8<<20))
	if err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "读取失败"})
		return
	}
	var probe struct {
		Token string `json:"token"`
	}
	_ = json.Unmarshal(raw, &probe)
	if s.cfg.Token != "" && probe.Token != s.cfg.Token {
		writeJSON(w, 401, map[string]interface{}{"ok": false, "error": "密钥不对"})
		return
	}
	if err := s.saveSnapshot(raw); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "格式不对"})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true})
}

// remoteSnapshot 本机没有快照时，去中转把手机上传的那份取回来
func (s *Server) remoteSnapshot() *PhoneSnapshot {
	if snap := s.getSnapshot(); snap != nil {
		return snap
	}
	base := s.relayHTTP()
	if base == "" {
		return nil
	}
	q := ""
	if s.cfg.Token != "" {
		q = "?token=" + url.QueryEscape(s.cfg.Token)
	}
	cli := &http.Client{Timeout: 3 * time.Second}
	resp, err := cli.Get(base + "/api/phone/wan" + q)
	if err != nil {
		return nil
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if err != nil {
		return nil
	}
	var env struct {
		OK   bool           `json:"ok"`
		Snap *PhoneSnapshot `json:"snap"`
	}
	if json.Unmarshal(raw, &env) != nil || !env.OK || env.Snap == nil {
		return nil
	}
	s.snapMu.Lock()
	s.snap = env.Snap
	s.snapMu.Unlock()
	return env.Snap
}

// handlePhoneWan 给别的电脑取快照用
func (s *Server) handlePhoneWan(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	snap := s.getSnapshot()
	if snap == nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "还没有手机上传的数据"})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "snap": snap})
}

// handlePhoneCalendar 手机日历
func (s *Server) handlePhoneCalendar(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if p, ok := s.livePhone(); ok {
		days := r.URL.Query().Get("days")
		if days == "" {
			days = "60"
		}
		if m, err := s.lanGet(p, "/calendar?days="+url.QueryEscape(days), 6*time.Second); err == nil {
			m["mode"] = "lan"
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": false, "mode": "wan", "items": []interface{}{},
		"error": "读日历要同一个 Wi-Fi，手机不在线",
	})
}

// handlePhoneCalendarAdd 电脑端点加号新建日程，写进手机日历
func (s *Server) handlePhoneCalendarAdd(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	p, ok := s.livePhone()
	if !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机不在同一个 Wi-Fi，加不了日程"})
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil || len(raw) == 0 {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "没收到内容"})
		return
	}
	m, err := s.lanPost(p, "/calendar-add", raw, 10*time.Second)
	if err != nil {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": "没写进手机：" + err.Error()})
		return
	}
	m["mode"] = "lan"
	writeJSON(w, 200, m)
}

// handlePhoneWeather 手机天气：当前位置 + 用户加的城市
func (s *Server) handlePhoneWeather(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if p, ok := s.livePhone(); ok {
		if m, err := s.lanGet(p, "/weather", 20*time.Second); err == nil {
			m["mode"] = "lan"
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": false, "items": []interface{}{}, "mode": "wan",
		"error": "读天气要同一个 Wi-Fi，手机不在线",
	})
}

// handlePhoneWeatherSearch 搜城市
func (s *Server) handlePhoneWeatherSearch(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	p, ok := s.livePhone()
	if !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "items": []interface{}{}, "error": "手机不在线"})
		return
	}
	m, err := s.lanGet(p, "/weather/search?q="+url.QueryEscape(r.URL.Query().Get("q")), 12*time.Second)
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "items": []interface{}{}, "error": "搜索失败"})
		return
	}
	writeJSON(w, 200, m)
}

// handlePhoneWeatherCity 加城市 / 删城市
func (s *Server) handlePhoneWeatherCity(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	p, ok := s.livePhone()
	if !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机不在线"})
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil || len(raw) == 0 {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "没收到内容"})
		return
	}
	m, err := s.lanPost(p, "/weather/city", raw, 12*time.Second)
	if err != nil {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": "没写到手机：" + err.Error()})
		return
	}
	writeJSON(w, 200, m)
}
