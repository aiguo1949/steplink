package main

// /api/devices 与跨机任务接口：给三级菜单用
//   GET  /api/devices                     设备列表（本机 / 手机 / 中转上的其它电脑）
//   GET  /api/tasks?device=ID             指定设备的任务
//   POST /api/tasks   {device,title,...}  给指定设备派任务
//   POST /api/tasks/update {device,id,status}
//   POST /api/tasks/delete {device,id}

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// handleDevices 设备列表
// 同一台设备如果内网外网都连着，合成一条，标记 both，并且内网地址优先。
func (s *Server) handleDevices(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	// 手机来问清单时会把自己的名字带上，别把它自己列进去
	selfName := strings.TrimSpace(r.URL.Query().Get("self"))

	var out []DeviceInfo

	add := func(d DeviceInfo) {
		for i := range out {
			if out[i].ID == d.ID {
				mergeDev(&out[i], d)
				return
			}
			// 同一台设备内网外网各一条时 id 不一样（内网可能是 lan:ip:port 或 phone:IP），
			// 名字一样就当成同一台，合成一条
			nameSame := strings.EqualFold(strings.TrimSpace(out[i].Name), strings.TrimSpace(d.Name)) &&
				strings.TrimSpace(d.Name) != ""
			// 手机常常只有一条带名字、另一条还是 phone:IP（名字没上报），
			// 角色都是手机且其中一条没名字时也当成同一台，避免设备栏里冒出两个我
			blankPhone := out[i].Role == "phone" && d.Role == "phone" &&
				(strings.TrimSpace(out[i].Name) == "" || strings.TrimSpace(d.Name) == "")
			if (nameSame || blankPhone) && sameRoleKind(out[i].Role, d.Role) {
				mergeDev(&out[i], d)
				return
			}
		}
		out = append(out, d)
	}

	// 本机
	if s.cfg.Mode != "relay" {
		add(DeviceInfo{
			ID: s.selfID, Name: s.cfg.Name, Role: "self",
			Online: true, Via: "lan", Room: true,
		})
	}

	// 手机到底能不能连上（10 秒缓存，不会每次刷新都打一遍）
	var phoneOK bool
	var phoneWhy string
	if s.cfg.Mode != "relay" {
		_, phoneOK = s.livePhone()
		if !phoneOK {
			phoneWhy = s.phoneFailReason()
		}
	}

	// 手机：局域网里发现的（内网）
	if s.cfg.Mode != "relay" {
		for _, ph := range s.finder.List() {
			if s.cfg.Room != "" && ph.Room != "" && !strings.EqualFold(ph.Room, s.cfg.Room) {
				continue
			}
			if selfName != "" && strings.EqualFold(strings.TrimSpace(ph.Name), selfName) {
				continue
			}
			// 这台手机同时还连着中转/房间通道时，用它的真实设备号，
			// 别用临时拼的 phone:IP，否则点开任务会读不到
			id := "phone:" + ph.IP
			if s.cfg.Mode != "relay" {
				if room := s.hub.Room(s.cfg.Room); room != nil {
					for _, p := range room.Peers() {
						if str(p["role"]) != "mobile" {
							continue
						}
						if strings.EqualFold(strings.TrimSpace(str(p["name"])), strings.TrimSpace(ph.Name)) {
							if rid := str(p["id"]); rid != "" {
								id = rid
							}
							break
						}
					}
				}
			}
			add(DeviceInfo{
				ID: id, Name: ph.Name, Role: "phone", Online: phoneOK, Room: true,
				Addr:    ph.IP + ":" + strconv.Itoa(ph.Port),
				LanAddr: ph.IP + ":" + strconv.Itoa(ph.Port),
				Via:     "lan", Note: phoneWhy,
			})
		}
	}

	// 同一局域网里发现的其它电脑（内网）
	if s.cfg.Mode != "relay" {
		for _, p := range s.lan.List() {
			if p.Self || p.Role == "mobile" {
				continue
			}
			id := p.SelfID
			if id == "" {
				id = p.ID
			}
			add(DeviceInfo{
				ID: id, Name: p.Name, Role: "desktop", Online: true, Room: true,
				Addr: p.key(), LanAddr: p.key(), Via: "lan",
			})
		}
	}

	// 房间里 role=mobile 的成员（走中转/房间通道，算外网那条）。
	// 中转端自己不限定房间，可能有多个房间，全都看一遍。
	var rooms []*Room
	if s.cfg.Mode == "relay" {
		rooms = s.hub.allRooms()
	} else if r := s.hub.Room(s.cfg.Room); r != nil {
		rooms = []*Room{r}
	}
	for _, room := range rooms {
		for _, p := range room.Peers() {
			if str(p["role"]) == "mobile" {
				if selfName != "" && strings.EqualFold(strings.TrimSpace(str(p["name"])), selfName) {
					continue
				}
				// 房间通道能通（手机连中转、电脑连中转）就算在线，
				// 内网直连额外更快，但读任务走房间通道也读得到
				online := phoneOK
				note := phoneWhy
				if s.cfg.Mode == "relay" || s.isBridgeUp() {
					online = true
					note = ""
				}
				if !online && note == "" {
					note = "只在离线通道看到，读任务要同一 Wi-Fi"
				}
				add(DeviceInfo{
					ID: str(p["id"]), Name: str(p["name"]), Role: "phone", Online: online, Via: "wan", Room: true,
					Note: note,
				})
			}
		}
	}

	// 中转端：接到自己身上的电脑
	if s.cfg.Mode == "relay" {
		for _, d := range s.devTable.list() {
			if d.ID == s.selfID {
				continue
			}
			d.Via = "wan"
			d.Room = true
			add(d)
		}
	}

	// 中转推过来的设备清单（外网）。
	// 外网通道断了就不算数，免得内网设备一直标着"内外网"。
	for _, d := range s.RemoteDevices() {
		if s.cfg.Mode == "bridge" && !s.isBridgeUp() {
			continue
		}
		if d.ID == s.selfID {
			continue
		}
		if d.Via == "" {
			d.Via = "wan"
		}
		d.Room = true
		add(d)
	}

	for i := range out {
		if strings.TrimSpace(out[i].Name) != "" {
			continue
		}
		switch out[i].Role {
		case "phone":
			out[i].Name = "我的手机"
		case "self":
			out[i].Name = "本机"
		default:
			out[i].Name = "电脑"
		}
	}

	writeJSON(w, 200, map[string]interface{}{
		"ok":      true,
		"devices": out,
		"selfId":  s.selfID,
		"mode":    s.cfg.Mode,
	})
}

// mergeDev 两条记录合成一条：内网外网都有就标 both，内网地址优先
// sameRoleKind 角色归一类：电脑（本机/别的电脑）和手机分开算
func sameRoleKind(a, b string) bool {
	phone := func(r string) bool { return r == "phone" }
	return phone(a) == phone(b)
}

func mergeDev(dst *DeviceInfo, src DeviceInfo) {
	if strings.TrimSpace(dst.Name) == "" && strings.TrimSpace(src.Name) != "" {
		dst.Name = src.Name
	}
	// 只要有一条通道通着就算在线：别让「内网探测失败」把在中转上活着的手机标成离线
	if src.Online && !dst.Online {
		dst.Online = true
	}
	if dst.Online {
		dst.Note = ""
	}
	if dst.Note == "" && !dst.Online && src.Note != "" {
		dst.Note = src.Note
	}
	// 稳定的设备 id 优先（pc-xxx），临时拼出来的 lan:ip:port 不要占着
	if strings.HasPrefix(dst.ID, "lan:") && !strings.HasPrefix(src.ID, "lan:") && src.ID != "" {
		dst.ID = src.ID
	}
	if src.Via == "lan" {
		// 内网那条更值得保留 id（手机的内网 id 是 phone:IP，直连才走得通）
		dst.Via = "both"
		if src.LanAddr != "" {
			dst.LanAddr = src.LanAddr
		}
		if src.Addr != "" {
			dst.Addr = src.Addr
		}
		if src.Role != "" {
			dst.Role = src.Role
		}
		if src.Name != "" {
			dst.Name = src.Name
		}
		return
	}
	if dst.Via == "lan" {
		dst.Via = "both"
		return
	}
	if dst.Via == "" {
		dst.Via = "wan"
	}
	if dst.LanAddr != "" {
		dst.Via = "both"
	}
}

// handleTasksByDevice 读某个设备的任务
func (s *Server) handleTasksByDevice(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	device := r.URL.Query().Get("device")
	if s.isPhone(device) {
		// 手机自己的任务清单优先：直连手机读 /tasks
		if m, ok := s.phoneTasksCached(device); ok {
			if arr, ok2 := m["tasks"].([]interface{}); ok2 {
				m["tasks"] = s.filterHiddenTasks(arr)
			}
			m["device"] = device
			m["phone"] = true
			m["from"] = "phone"
			writeJSON(w, 200, m)
			return
		}
		// 同一 Wi-Fi 走不通，就试外网通道（手机直连中转时走这条）
		if m, ok := s.callRemote(map[string]interface{}{"action": "list", "to": device}, 8*time.Second); ok {
			if v, _ := m["ok"].(bool); v {
				writeJSON(w, 200, map[string]interface{}{
					"ok": true, "tasks": m["tasks"], "stats": m["stats"],
					"device": device, "phone": true, "from": "relay",
				})
				return
			}
		}
		// 还没读到：换手机的稳定设备号再试一次（内网地址当 id 时中转认不出来）
		if alt := s.stablePhoneId(device); alt != "" && alt != device {
			if m, ok := s.callRemote(map[string]interface{}{"action": "list", "to": alt}, 8*time.Second); ok {
				if v, _ := m["ok"].(bool); v {
					writeJSON(w, 200, map[string]interface{}{
						"ok": true, "tasks": m["tasks"], "stats": m["stats"],
						"device": alt, "phone": true, "from": "relay",
					})
					return
				}
			}
		}
		// 连不上手机就不再拿电脑端的旧副本糊弄，直接说清楚
		writeJSON(w, 200, map[string]interface{}{
			"ok":      false,
			"tasks":   []*Task{},
			"stats":   map[string]int{"pending": 0, "doing": 0, "done": 0, "total": 0},
			"device":  device,
			"phone":   true,
			"offline": true,
			"error":   s.phoneFailReason(),
		})
		return
	}
	if device == "" || device == s.selfID {
		list := s.tasks.List(r.URL.Query().Get("status"))
		if list == nil {
			list = []*Task{}
		}
		writeJSON(w, 200, map[string]interface{}{"ok": true, "tasks": list, "stats": s.tasks.Stats(), "device": s.selfID})
		return
	}
	m, ok := s.callRemote(map[string]interface{}{
		"action": "list",
		"to":     device,
	}, 4*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "那台设备没响应，可能不在线"})
		return
	}
	if v, _ := m["ok"].(bool); !v {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": str(m["error"])})
		return
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok":     true,
		"tasks":  m["tasks"],
		"stats":  m["stats"],
		"device": device,
	})
}

// lastTurnSameText 任务最后一条对话是不是这句：前端有时候已经记过了，别再写第二遍
func lastTurnSameText(t *Task, text string) bool {
	if t == nil || len(t.Log) == 0 {
		return false
	}
	return strings.TrimSpace(t.Log[len(t.Log)-1].Text) == strings.TrimSpace(text)
}

// postTaskToDevice 派任务到某台设备
func (s *Server) postTaskToDevice(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	var body struct {
		Device string `json:"device"`
		ID     string `json:"id"`
		Title  string `json:"title"`
		Detail string `json:"detail"`
		By     string `json:"by"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	// 接着已有任务说话时可以只带 id + 正文；只带正文没标题也放行，
	// 标题由收任务那端取正文首行生成（以前这里直接 400，前端反复重试就成了连发多帧）
	if strings.TrimSpace(body.Title) == "" && strings.TrimSpace(body.ID) == "" &&
		strings.TrimSpace(body.Detail) == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "任务内容不能为空"})
		return
	}
	if s.isPhone(body.Device) {
		// 手机是执行面，任务也只在手机那一份：直接让它当场执行，结果写回同一条任务
		text := strings.TrimSpace(body.Detail)
		if text == "" {
			text = strings.TrimSpace(body.Title)
		}
		// 附件在电脑上、要发给手机看：先传到手机，再把路径换掉
		text = s.transferAttachments(text)
		// 新建任务：在 Amoo 里开一个新会话，和手机端「+」完全一样
		if strings.TrimSpace(body.ID) == "" {
			// 建在手机设备下：这是手机任务，手机端也得看得见，不标「电脑发起」
			if key, ok := s.phoneNewAmoo(text, false); ok {
				writeJSON(w, 200, map[string]interface{}{
					"ok": true, "device": body.Device, "phone": true,
					"id": "amoo:" + key, "task": map[string]interface{}{
						"id": "amoo:" + key, "key": key, "title": body.Title,
						"source": "amoo", "status": "pending",
					},
				})
				return
			}
			writeJSON(w, 200, map[string]interface{}{
				"ok": false, "device": body.Device, "phone": true,
				"error": "手机连不上，建不了任务",
			})
			return
		}
		// Amoo 里的会话：直接通过网关把话发进那个会话，交给 Amoo 接着做
		if strings.HasPrefix(body.ID, "amoo:") {
			key := strings.TrimPrefix(body.ID, "amoo:")
			if m, ok := s.phoneGwSend(key, text); ok {
				m["device"] = body.Device
				m["phone"] = true
				writeJSON(w, 200, m)
				return
			}
			writeJSON(w, 200, map[string]interface{}{
				"ok": false, "device": body.Device, "phone": true,
				"error": "没能把话送进 Amoo 会话，手机上的 Amoo 网关可能没开",
			})
			return
		}
		if m, ok := s.phoneRun(map[string]interface{}{
			"op": "run", "id": body.ID, "text": text,
			"title": body.Title, "detail": body.Detail,
		}, 25*time.Second); ok {
			m["device"] = body.Device
			m["phone"] = true
			writeJSON(w, 200, m)
			return
		}
		// 手机只是不在同一 Wi-Fi（或没开执行能力）时，才退一步只登记
		if m, ok := s.phoneTaskOp(map[string]interface{}{
			"op": "upsert", "id": body.ID, "title": body.Title, "detail": body.Detail,
		}); ok {
			writeJSON(w, 200, m)
			return
		}
		// 内网走不通：走外网通道，让手机在中转这条线上执行
		if m, ok := s.callRemote(map[string]interface{}{
			"action": "run", "to": body.Device, "id": body.ID,
			"text": text, "title": body.Title, "detail": body.Detail,
		}, 30*time.Second); ok {
			if v, _ := m["ok"].(bool); v {
				m["device"] = body.Device
				m["phone"] = true
				m["from"] = "relay"
				writeJSON(w, 200, m)
				return
			}
		}
		writeJSON(w, 200, map[string]interface{}{
			"ok": false, "device": body.Device, "phone": true,
			"error": "手机连不上：同一 Wi-Fi 直连和中转通道都没通，检查手机端是否在线",
		})
		return
	}
	if body.Device == "" || body.Device == s.selfID {
		// 建在本机就当场做，做完带着结果返回（和远程派任务一个体验）
		text := strings.TrimSpace(body.Detail)
		if text == "" {
			text = strings.TrimSpace(body.Title)
		}
		// 统一交给云端：在 Amoo 里开一个会话把话发过去，云端接手后再回来操作本机。
		// 这样在电脑端新建任务就等于「当面交给 Amoo」，不用再另外提醒一句。
		if strings.TrimSpace(body.ID) == "" && s.cfg.Mode != "relay" {
			// 先在本地建任务再发云端：本地不建，任务就全跑到手机那边的会话里，
			// 这台电脑的任务列表反而是空的（2026-11-11 用户反馈）
			nt := s.tasks.Upsert(&Task{
				Title:       body.Title,
				Detail:      text,
				Source:      "desktop",
				Status:      "pending",
				OwnerDevice: s.selfID,
			})
			s.tasks.AppendTurn(nt.ID, TaskTurn{Who: "me", Text: text})
			if key, ok := s.ensureAmooSession(nt.ID, text); ok {
				if cur := s.tasks.Get(nt.ID); cur != nil {
					nt = cur
				}
				s.notifyTasks(s.selfID)
				writeJSON(w, 200, map[string]interface{}{
					"ok":     true,
					"device": s.selfID,
					"id":     nt.ID,
					"task":   nt,
					"key":    key,
				})
				return
			}
			// 发不出去：本地这条留着并标未送达，别让人以为已经交给 Amoo 了
			s.tasks.AppendTurn(nt.ID, TaskTurn{Who: "amoo", Text: "手机不在线，这条没发出去"})
			s.notifyTasks(s.selfID)
			writeJSON(w, 200, map[string]interface{}{
				"ok":     false,
				"device": s.selfID,
				"id":     nt.ID,
				"task":   s.tasks.Get(nt.ID),
				"error":  "手机不在线，消息没发出去",
			})
			return
		}
		// 接着已有 Amoo 会话说话：直接送进那个会话
		if strings.HasPrefix(strings.TrimSpace(body.ID), "amoo:") && s.cfg.Mode != "relay" {
			key := strings.TrimPrefix(strings.TrimSpace(body.ID), "amoo:")
			if m, ok := s.phoneGwSend(key, text); ok {
				m["device"] = s.selfID
				writeJSON(w, 200, m)
				return
			}
		}
		// 带着 id 过来就是「接着这条任务说」，不能再新建一条。
		// 以前这里 Upsert 没把 id 传进去，每次都新开一条，旧任务里却被写进一句气泡，
		// 界面上就变成「同一句话既进了旧任务又多了个新任务」。
		if id := strings.TrimSpace(body.ID); id != "" && s.cfg.Mode != "relay" {
			if cur := s.tasks.Get(id); cur != nil {
				// 前端可能已经把这句话记进对话了，重复的不再写一遍
				if !lastTurnSameText(cur, text) {
					s.tasks.AppendTurn(id, TaskTurn{Who: "me", Text: text})
				}
				done := s.execTaskSync(id, cur.Title, text, body.By == "amoo")
				writeJSON(w, 200, map[string]interface{}{
					"ok": true, "device": s.selfID, "id": id,
					"task": done, "stats": s.tasks.Stats(),
				})
				return
			}
		}
		t := s.tasks.Upsert(&Task{Title: body.Title, Detail: body.Detail, Source: "desktop", OwnerDevice: s.selfID})
		done := s.execTaskSync(t.ID, t.Title, text, body.By == "amoo")
		writeJSON(w, 200, map[string]interface{}{"ok": true, "task": done, "stats": s.tasks.Stats()})
		return
	}
	payload := map[string]interface{}{
		"action": "create",
		"to":     body.Device,
		"title":  body.Title,
		"detail": body.Detail,
	}
	// 带着 id 过去：对方就接在同一条任务后面，不会又新建一条
	if strings.TrimSpace(body.ID) != "" {
		payload["id"] = strings.TrimSpace(body.ID)
	}
	if strings.TrimSpace(body.By) != "" {
		payload["by"] = strings.TrimSpace(body.By)
	}
	m, ok := s.callRemote(payload, 20*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "那台设备没响应，可能不在线"})
		return
	}
	writeJSON(w, 200, m)
}

// taskOpToDevice 更新/删除远程任务
// isPhone 判断这个 id 是不是一台手机
func (s *Server) isPhone(id string) bool {
	if id == "" || id == s.selfID {
		return false
	}
	// 电脑端只看自己那个房间；中转端不限定房间，手机上线的房间可能不是自建的那个
	var rooms []*Room
	if s.cfg.Mode == "relay" {
		rooms = s.hub.allRooms()
	} else if r := s.hub.Room(s.cfg.Room); r != nil {
		rooms = []*Room{r}
	}
	for _, room := range rooms {
		for _, p := range room.Peers() {
			if str(p["id"]) == id && str(p["role"]) == "mobile" {
				return true
			}
		}
	}
	// 局域网里发现的手机
	if strings.HasPrefix(id, "phone:") {
		for _, ph := range s.finder.List() {
			if "phone:"+ph.IP == id {
				return true
			}
		}
	}
	return false
}

// taskOpToDeviceJSON 内部调用版
func (s *Server) taskOpToDeviceJSON(w http.ResponseWriter, device, id, status string) {
	action := "delete"
	if status != "" {
		action = "update"
	}
	m, ok := s.callRemote(map[string]interface{}{
		"action": action,
		"to":     device,
		"id":     id,
		"status": status,
	}, 5*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "那台设备没响应"})
		return
	}
	writeJSON(w, 200, m)
}

func (s *Server) taskOpToDevice(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	var body struct {
		Device string `json:"device"`
		ID     string `json:"id"`
		Status string `json:"status"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.ID == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少任务 id"})
		return
	}
	action := "delete"
	if body.Status != "" {
		action = "update"
	}
	if body.Device == "" || body.Device == s.selfID {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "本机任务请用 /api/tasks/update"})
		return
	}
	if s.isPhone(body.Device) {
		payload := map[string]interface{}{"id": body.ID}
		if body.Status != "" {
			payload["op"] = "status"
			payload["status"] = body.Status
		} else {
			payload["op"] = "delete"
		}
		if m, ok := s.phoneTaskOp(payload); ok {
			writeJSON(w, 200, m)
			return
		}
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "手机没连上，改不了这条"})
		return
	}
	m, ok := s.callRemote(map[string]interface{}{
		"action": action,
		"to":     body.Device,
		"id":     body.ID,
		"status": body.Status,
	}, 5*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "那台设备没响应"})
		return
	}
	writeJSON(w, 200, m)
}

// stablePhoneId 把 phone:IP 这种临时 id 换成手机真正的设备号
func (s *Server) stablePhoneId(id string) string {
	if !strings.HasPrefix(id, "phone:") {
		return ""
	}
	ip := strings.TrimPrefix(id, "phone:")
	name := ""
	for _, ph := range s.finder.List() {
		if ph.IP == ip {
			name = ph.Name
			break
		}
	}
	if name == "" {
		return ""
	}
	if room := s.hub.Room(s.cfg.Room); room != nil {
		for _, p := range room.Peers() {
			if str(p["role"]) != "mobile" {
				continue
			}
			if strings.EqualFold(strings.TrimSpace(str(p["name"])), strings.TrimSpace(name)) {
				if pid := str(p["id"]); pid != "" {
					return pid
				}
			}
		}
	}
	return ""
}

// handleRemoteShell 让某台在线设备执行一条命令并把输出带回来。
// 中转端上直接调这个，就能把家里那台电脑当测试机用（装环境、跑脚本、看结果）。
func (s *Server) handleRemoteShell(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		To         string `json:"to"`
		Cmd        string `json:"cmd"`
		Cwd        string `json:"cwd"`
		TimeoutSec int    `json:"timeoutSec"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	to := strings.TrimSpace(body.To)
	cmdline := strings.TrimSpace(body.Cmd)
	if to == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "没指定哪台设备"})
		return
	}
	if cmdline == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "命令不能为空"})
		return
	}
	sec := body.TimeoutSec
	if sec <= 0 {
		sec = 60
	}
	if sec > 600 {
		sec = 600
	}
	m, ok := s.callRemote(map[string]interface{}{
		"action":     "shell",
		"to":         to,
		"cmd":        cmdline,
		"cwd":        body.Cwd,
		"timeoutSec": sec,
	}, time.Duration(sec+20)*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "那台设备没响应（可能不在线，或版本太旧没有这个功能）"})
		return
	}
	if v, ok2 := m["ok"].(bool); ok2 && !v {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": str(m["error"])})
		return
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok":     true,
		"device": to,
		"output": str(m["output"]),
		"exit":   m["exit"],
		"status": str(m["status"]),
	})
}

// handleRemoteFetch 从某台设备取一个文件，回 base64（截图、日志、测试报告都走这个）
func (s *Server) handleRemoteFetch(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		To   string `json:"to"`
		Path string `json:"path"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	if strings.TrimSpace(body.To) == "" || strings.TrimSpace(body.Path) == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "要指定设备和文件路径"})
		return
	}
	m, ok := s.callRemote(map[string]interface{}{
		"action": "fetch",
		"to":     body.To,
		"path":   body.Path,
	}, 60*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "那台设备没响应（可能不在线，或版本太旧）"})
		return
	}
	if v, ok2 := m["ok"].(bool); ok2 && !v {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": str(m["error"])})
		return
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok":     true,
		"device": body.To,
		"path":   str(m["path"]),
		"size":   m["size"],
		"b64":    str(m["b64"]),
	})
}

// handleRemotePut 把文件写到某台设备上（推 APK、放脚本用）
func (s *Server) handleRemotePut(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		To   string `json:"to"`
		Path string `json:"path"`
		B64  string `json:"b64"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	if strings.TrimSpace(body.To) == "" || strings.TrimSpace(body.Path) == "" || body.B64 == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "要指定设备、路径和内容"})
		return
	}
	m, ok := s.callRemote(map[string]interface{}{
		"action": "put",
		"to":     body.To,
		"path":   body.Path,
		"b64":    body.B64,
	}, 120*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "那台设备没响应（可能不在线，或版本太旧）"})
		return
	}
	if v, ok2 := m["ok"].(bool); ok2 && !v {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": str(m["error"])})
		return
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok":     true,
		"device": body.To,
		"path":   str(m["path"]),
		"size":   m["size"],
	})
}
