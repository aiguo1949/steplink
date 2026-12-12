package main

// 设备发现与跨机任务：中转服务器把连上来的每台电脑登记成设备，各端互相可见；
// 任务可以指定目标设备，由那台电脑执行并回执。

import (
	"encoding/base64"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// DeviceInfo 一台设备
type DeviceInfo struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Role      string `json:"role"` // self / desktop / phone
	Online    bool   `json:"online"`
	TaskCount int    `json:"taskCount"`
	Addr      string `json:"addr,omitempty"`
	Via       string `json:"via,omitempty"`     // lan / wan / both：这条设备走哪条路
	LanAddr   string `json:"lanAddr,omitempty"` // 内网地址，有就优先走它
	Note      string `json:"note,omitempty"`    // 连不上时的原因，给界面显示
	// Room 表示这台设备当前在房间/局域网里真的连着，可以收发聊天；
	// Online 只表示能不能直连读任务，两者不是一回事（外网手机能聊天、读不了任务）
	Room bool `json:"room,omitempty"`
}

// deviceTable 中转侧登记表：deviceID -> 连接
type deviceTable struct {
	mu   sync.Mutex
	conn map[string]*WS
	name map[string]string
}

func newDeviceTable() *deviceTable {
	return &deviceTable{conn: map[string]*WS{}, name: map[string]string{}}
}

func (d *deviceTable) put(id, name string, ws *WS) {
	if id == "" {
		return
	}
	d.mu.Lock()
	d.conn[id] = ws
	if name != "" {
		d.name[id] = name
	}
	d.mu.Unlock()
}

// removeIf 只删自己登记的那条，避免顶替连接时把新的记录删掉
func (d *deviceTable) removeIf(id string, ws *WS) {
	d.mu.Lock()
	if cur, ok := d.conn[id]; ok && cur == ws {
		delete(d.conn, id)
	}
	d.mu.Unlock()
}

func (d *deviceTable) remove(id string) {
	d.mu.Lock()
	delete(d.conn, id)
	d.mu.Unlock()
}

// list 当前在线设备
func (d *deviceTable) list() []DeviceInfo {
	d.mu.Lock()
	defer d.mu.Unlock()
	out := make([]DeviceInfo, 0, len(d.conn))
	for id, ws := range d.conn {
		if ws == nil || ws.IsClosed() {
			continue
		}
		name := d.name[id]
		if name == "" {
			name = id
		}
		out = append(out, DeviceInfo{ID: id, Name: name, Role: "desktop", Online: true})
	}
	return out
}

func (d *deviceTable) get(id string) *WS {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.conn[id]
}

// relayTask 中转收到任务 RPC：按目标设备转发
func (s *Server) relayTask(msg map[string]interface{}) {
	to := str(msg["to"])
	if to == "" {
		return
	}
	target := s.devTable.get(to)
	raw, err := json.Marshal(msg)
	if err != nil {
		return
	}
	if act := str(msg["action"]); act != "castframe" {
		log.Printf("[relayTask] to=%s devTable=%v action=%s", to, target != nil, act)
	}
	if target != nil && !target.IsClosed() {
		e := target.SendText(string(raw))
		log.Printf("[relayTask] sended devTable err=%v", e)
		return
	}
	// 不是电脑，那看房间里有没有这台手机（手机是直连中转的）
	for _, room := range s.hub.allRooms() {
		for _, ws := range room.memberWS(to) {
			if ws != nil && !ws.IsClosed() {
				e := ws.SendText(string(raw))
				log.Printf("[relayTask] sended err=%v", e)
				return
			}
		}
	}
	// id 对不上（电脑那边还拿着 phone:IP 这类临时 id）时，
	// 房间里只有一台手机就直接发给它，别让任务白丢
	if strings.HasPrefix(to, "phone:") || strings.HasPrefix(to, "lan:") {
		for _, room := range s.hub.allRooms() {
			var only *WS
			n := 0
			for _, m := range room.membersSnapshot() {
				if m.Role != "mobile" || m.ws == nil || m.ws.IsClosed() {
					continue
				}
				n++
				only = m.ws
			}
			if n == 1 && only != nil {
				_ = only.SendText(string(raw))
				return
			}
		}
	}
	s.replyTaskError(msg, "目标设备不在线")
}

// replyTaskError 把失败回给发起方
func (s *Server) replyTaskError(req map[string]interface{}, reason string) {
	back := map[string]interface{}{
		"t":      "task",
		"action": "result",
		"reqId":  str(req["reqId"]),
		"from":   s.selfID,
		"ok":     false,
		"error":  reason,
	}
	if from := str(req["from"]); from != "" {
		if ws := s.devTable.get(from); ws != nil && !ws.IsClosed() {
			if raw, err := json.Marshal(back); err == nil {
				_ = ws.SendText(string(raw))
			}
			return
		}
	}
	// 发起方就是本机（比如本机发起但走不通）
	s.deliverRPC(back)
}

// deliverRPC 交给等待中的调用方
func (s *Server) deliverRPC(m map[string]interface{}) {
	reqID := str(m["reqId"])
	if reqID == "" {
		return
	}
	s.rpcMu.Lock()
	ch, ok := s.rpcWait[reqID]
	if ok {
		delete(s.rpcWait, reqID)
	}
	s.rpcMu.Unlock()
	if ok {
		select {
		case ch <- m:
		default:
		}
	}
}

// handleTaskRPC 处理收到的任务消息（本机是执行方，或本机是回执接收方）
func (s *Server) handleTaskRPC(m map[string]interface{}) {
	action := str(m["action"])

	// 跨网投屏的帧：手机推上来的二进制帧
	// 中转端自己不看画面，按目标转给电脑；电脑端才真正分发
	if action == "castframe" {
		if s.cfg.Mode == "relay" {
			if to := str(m["to"]); to != "" && to != s.selfID {
				s.relayTask(m)
				return
			}
		}
		s.handleWanCastFrame(m)
		return
	}

	// 回执
	if action == "result" {
		to := str(m["to"])
		if s.cfg.Mode == "relay" && to != "" && to != s.selfID {
			if ws := s.devTable.get(to); ws != nil && !ws.IsClosed() {
				if raw, err := json.Marshal(m); err == nil {
					_ = ws.SendText(string(raw))
				}
				return
			}
			// 回执的收件人可能是手机：手机是房间成员、不在 devTable 里，
			// 只查设备表就会把回执丢掉（表现为“派任务没反应”）
			for _, room := range s.hub.allRooms() {
				for _, ws := range room.memberWS(to) {
					if ws != nil && !ws.IsClosed() {
						if raw, err := json.Marshal(m); err == nil {
							_ = ws.SendText(string(raw))
						}
						return
					}
				}
			}
			log.Printf("[任务回执] 目标 %s 不在线", to)
			return
		}
		s.deliverRPC(m)
		return
	}

	to := str(m["to"])
	if to != "" && to != s.selfID {
		// 不是给我执行的，转发（中转里会走 relayTask）
		if s.cfg.Mode == "relay" {
			s.relayTask(m)
		}
		return
	}

	switch action {
	// 远程执行一条命令：中转端/别的设备派过来，本机跑完把输出回执回去。
	// 这是给「远程把某台电脑当测试机用」开的通道，只在同房间+配对密钥下可用。
	case "shell":
		cmdline := strings.TrimSpace(str(m["cmd"]))
		if cmdline == "" {
			s.sendTaskResultErr(m, "命令为空")
			return
		}
		toSec := numOf(m["timeoutSec"])
		to := time.Duration(toSec) * time.Second
		if to <= 0 {
			to = 30 * time.Second
		}
		if to > 10*time.Minute {
			to = 10 * time.Minute
		}
		job, err := s.shell.Start(cmdline, str(m["cwd"]), to)
		if err != nil {
			s.sendTaskResultErr(m, err.Error())
			return
		}
		s.shell.Wait(job, to+5*time.Second)
		out, _ := job.Output(0)
		log.Printf("[远程命令] from=%s cmd=%s exit=%d", str(m["from"]), cmdline, job.Exit)
		s.sendTaskResult(m, map[string]interface{}{
			"output": out,
			"exit":   job.Exit,
			"status": job.Status,
			"cmd":    cmdline,
		})

	// 把本机某个文件读成 base64 回给远端：远端要看到截图/日志就靠它
	case "fetch":
		path := strings.TrimSpace(str(m["path"]))
		if path == "" {
			s.sendTaskResultErr(m, "没给文件路径")
			return
		}
		st, err := os.Stat(path)
		if err != nil {
			s.sendTaskResultErr(m, "读不到这个文件："+err.Error())
			return
		}
		if st.IsDir() {
			s.sendTaskResultErr(m, "这是个目录，不是文件")
			return
		}
		const maxFetch = 8 << 20
		if st.Size() > maxFetch {
			s.sendTaskResultErr(m, "文件超过 8MB，先压缩或裁剪再取")
			return
		}
		data, err := os.ReadFile(path)
		if err != nil {
			s.sendTaskResultErr(m, "读不出来："+err.Error())
			return
		}
		s.sendTaskResult(m, map[string]interface{}{
			"b64":  base64.StdEncoding.EncodeToString(data),
			"size": len(data),
			"path": path,
		})

	// 远端把文件写进来：推 APK、放测试脚本用
	case "put":
		path := strings.TrimSpace(str(m["path"]))
		if path == "" {
			s.sendTaskResultErr(m, "没给文件路径")
			return
		}
		data, err := base64.StdEncoding.DecodeString(str(m["b64"]))
		if err != nil {
			s.sendTaskResultErr(m, "内容不是合法的 base64")
			return
		}
		if len(data) > 32<<20 {
			s.sendTaskResultErr(m, "文件超过 32MB，先分卷再传")
			return
		}
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			s.sendTaskResultErr(m, "建目录失败："+err.Error())
			return
		}
		if err := os.WriteFile(path, data, 0o644); err != nil {
			s.sendTaskResultErr(m, "写文件失败："+err.Error())
			return
		}
		log.Printf("[远程写入] from=%s path=%s size=%d", str(m["from"]), path, len(data))
		s.sendTaskResult(m, map[string]interface{}{
			"path": path,
			"size": len(data),
		})

	case "list":
		tasks := s.tasks.List("")
		if tasks == nil {
			tasks = []*Task{}
		}
		s.sendTaskResult(m, map[string]interface{}{
			"tasks": tasks,
			"stats": s.tasks.Stats(),
		})

	case "create":
		// 归属记发起方：这条任务是在谁的列表里发的，就归谁，后面按它分组显示
		ownerDev := str(m["from"])
		if ownerDev == "" {
			ownerDev = s.selfID
		}
		title := str(m["title"])
		detail := strings.TrimSpace(str(m["detail"]))
		id := strings.TrimSpace(str(m["id"]))
		if title == "" && id == "" && detail == "" {
			s.sendTaskResultErr(m, "任务内容为空")
			return
		}
		if title == "" {
			// 只带正文没带标题：用正文首行起名，别再落一堆同名「未命名任务」
			if d := firstLine(detail); d != "" {
				title = clipRunes(d, 24)
			} else {
				title = "未命名任务"
			}
		}
		// 幂等：同一句话连发多帧（桌面端偶尔一次派 6 帧）只认第一帧，
		// 否则任务列表里会出现一串重复条目，跟会话对不上
		if s.taskDup.seen("rpc|"+str(m["to"])+"|"+id+"|"+title+"|"+detail, 3*time.Second) {
			log.Printf("[远程任务] 重复派发已忽略：%s", clipRunes(title, 24))
			return
		}
		// 带着 id 过来 = 接着同一条任务继续聊，别又新建一条
		var t *Task
		if id != "" {
			t = s.tasks.Get(id)
		}
		if t == nil {
			t = s.tasks.Upsert(&Task{
				Title:       title,
				Detail:      detail,
				Source:      "remote",
				Status:      "pending",
				OwnerDevice: ownerDev,
			})
		} else {
			title = t.Title
			if detail == "" {
				detail = title
			}
			s.tasks.Upsert(&Task{ID: t.ID, Title: title, Detail: detail, Source: "remote", Status: "pending"})
		}
		// 这一句先记进对话，执行完再把结果记一条
		s.tasks.AppendTurn(t.ID, TaskTurn{Who: "me", Text: detail})
		s.notifyTasks(s.selfID)
		taskID, taskTitle, say := t.ID, title, detail
		byAmoo := str(m["by"]) == "amoo"
		go func() {
			defer func() {
				if r := recover(); r != nil {
					log.Printf("[任务] %s 执行异常：%v", taskID, r)
					s.tasks.AppendTurn(taskID, TaskTurn{Who: "amoo", Text: "执行时出错，已中止"})
					s.tasks.SetStatus(taskID, "done")
					s.notifyTasks(s.selfID)
				}
			}()
			if say == "" {
				say = taskTitle
			}
			res := s.runTaskText(taskID, say, byAmoo)
			status := "done"
			if !res.OK {
				status = "pending"
			}
			out := res.Text
			s.tasks.Upsert(&Task{
				ID:     taskID,
				Title:  taskTitle,
				Detail: out,
				Status: status,
				Source: "remote",
			})
			okFlag := res.OK
			s.tasks.AppendTurn(taskID, TaskTurn{Who: "amoo", Text: out, OK: &okFlag})
			s.notifyTasks(s.selfID)
			s.sendTaskResult(m, map[string]interface{}{
				"task":   s.tasks.Get(taskID),
				"result": out,
				"ok":     res.OK,
			})
			log.Printf("[远程任务] %s -> %v %s", taskTitle, res.OK, out)
		}()

	case "update":
		id := str(m["id"])
		status := str(m["status"])
		task, ok := s.tasks.SetStatus(id, status)
		if !ok {
			s.sendTaskResultErr(m, "没有这条任务")
			return
		}
		s.notifyTasks(s.selfID)
		s.sendTaskResult(m, map[string]interface{}{
			"task": task, "tasks": s.tasks.List(""), "stats": s.tasks.Stats(),
		})

	case "edit":
		// 远端改名 / 置顶：两边改的是同一条，改完把最新清单回过去
		id := str(m["id"])
		var task *Task
		ok := false
		if t, hit := m["title"]; hit && str(t) != "" {
			task, ok = s.tasks.SetTitle(id, str(t))
		}
		if !ok {
			if p, hit := m["pinned"]; hit {
				if b, isb := p.(bool); isb {
					task, ok = s.tasks.SetPinned(id, b)
				} else {
					task, ok = s.tasks.SetPinned(id, str(p) == "true")
				}
			}
		}
		if !ok {
			if task == nil {
				task = s.tasks.Get(id)
			}
			if task == nil {
				s.sendTaskResultErr(m, "没有这条任务")
				return
			}
		}
		s.notifyTasks(s.selfID)
		s.sendTaskResult(m, map[string]interface{}{
			"task": task, "tasks": s.tasks.List(""), "stats": s.tasks.Stats(),
		})

	case "delete":
		if !s.tasks.Delete(str(m["id"])) {
			s.sendTaskResultErr(m, "没有这条任务")
			return
		}
		s.notifyTasks(s.selfID)
		s.sendTaskResult(m, map[string]interface{}{
			"deleted": str(m["id"]), "tasks": s.tasks.List(""), "stats": s.tasks.Stats(),
		})

	default:
		s.sendTaskResultErr(m, "未知动作")
	}
}

func (s *Server) sendTaskResult(req map[string]interface{}, data map[string]interface{}) {
	back := map[string]interface{}{
		"t":      "task",
		"action": "result",
		"reqId":  str(req["reqId"]),
		"from":   s.selfID,
		"ok":     true,
	}
	for k, v := range data {
		back[k] = v
	}
	s.routeBack(req, back)
}

func (s *Server) sendTaskResultErr(req map[string]interface{}, reason string) {
	back := map[string]interface{}{
		"t":      "task",
		"action": "result",
		"reqId":  str(req["reqId"]),
		"from":   s.selfID,
		"ok":     false,
		"error":  reason,
	}
	s.routeBack(req, back)
}

// routeBack 回执发给发起方：本机直收，远程经中转
func (s *Server) routeBack(req map[string]interface{}, back map[string]interface{}) {
	from := str(req["from"])
	back["to"] = from
	if from == "" || from == s.selfID {
		s.deliverRPC(back)
		return
	}
	if s.cfg.Mode == "relay" {
		if ws := s.devTable.get(from); ws != nil && !ws.IsClosed() {
			if raw, err := json.Marshal(back); err == nil {
				_ = ws.SendText(string(raw))
			}
			return
		}
	}
	// bridge 模式：经自己的外网通道回给中转
	s.pushToBridge(back)
}

// callRemote 发起一次跨机调用，等回执
// lanRPC 同一个局域网里就直接用内网 HTTP 派活，不用绕中转
func (s *Server) lanRPC(peer LanPeer, action string, payload map[string]interface{}, timeout time.Duration) (map[string]interface{}, bool) {
	cli := &http.Client{Timeout: timeout}
	target := peer.SelfID
	if target == "" {
		target = peer.ID
	}
	tk := ""
	if s.cfg.Token != "" {
		tk = "&token=" + url.QueryEscape(s.cfg.Token)
	}
	var req *http.Request
	var err error
	switch action {
	case "list":
		req, err = http.NewRequest(http.MethodGet, peer.base()+"/api/tasks?device="+url.QueryEscape(target)+tk, nil)
	case "create":
		b, _ := json.Marshal(map[string]interface{}{
			"device": target,
			"title":  str(payload["title"]),
			"detail": str(payload["detail"]),
			"source": "remote",
		})
		u := peer.base() + "/api/tasks"
		if tk != "" {
			u += "?" + strings.TrimPrefix(tk, "&")
		}
		req, err = http.NewRequest(http.MethodPost, u, strings.NewReader(string(b)))
		if req != nil {
			req.Header.Set("Content-Type", "application/json")
		}
	case "update", "delete":
		path := "/api/tasks/update"
		if action == "delete" {
			path = "/api/tasks/delete"
		}
		b, _ := json.Marshal(map[string]interface{}{
			"device": target,
			"id":     str(payload["id"]),
			"status": str(payload["status"]),
		})
		u := peer.base() + path
		if tk != "" {
			u += "?" + strings.TrimPrefix(tk, "&")
		}
		req, err = http.NewRequest(http.MethodPost, u, strings.NewReader(string(b)))
		if req != nil {
			req.Header.Set("Content-Type", "application/json")
		}
	default:
		return nil, false
	}
	if err != nil || req == nil {
		return nil, false
	}
	resp, err := cli.Do(req)
	if err != nil {
		return nil, false
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if err != nil {
		return nil, false
	}
	var m map[string]interface{}
	if json.Unmarshal(raw, &m) != nil {
		return nil, false
	}
	if v, _ := m["ok"].(bool); !v {
		return m, false
	}
	return m, true
}

// resolveDeviceID 设备列表里的 id 有时是 phone:IP 这种局域网虚拟 id，
// 房间里真正连着的手机是它自己的设备 id，这里换回去，任务才发得到。
func (s *Server) resolveDeviceID(id string) string {
	if id == "" {
		return id
	}
	var room *Room
	if s.cfg.Mode == "relay" {
		// 中转端不限定房间：手机上线的房间未必是自己那个
		for _, r := range s.hub.allRooms() {
			for _, p := range r.Peers() {
				if str(p["id"]) == id {
					return id
				}
			}
		}
		return id
	}
	room = s.hub.Room(s.cfg.Room)
	if room == nil {
		return id
	}
	peers := room.Peers()
	for _, p := range peers {
		if str(p["id"]) == id {
			return id
		}
	}
	if strings.HasPrefix(id, "phone:") || strings.HasPrefix(id, "lan:") {
		// 只按 IP/地址临时拼出来的 id，换成这台手机真正连上来的设备号
		var mobile []string
		for _, p := range peers {
			if str(p["role"]) == "mobile" && str(p["id"]) != "" {
				mobile = append(mobile, str(p["id"]))
			}
		}
		if len(mobile) == 1 {
			return mobile[0]
		}
	}
	return id
}

func (s *Server) callRemote(payload map[string]interface{}, timeout time.Duration) (map[string]interface{}, bool) {
	if to := str(payload["to"]); to != "" {
		payload["to"] = s.resolveDeviceID(to)
	}
	reqID := shortID(12, msgChars)
	payload["reqId"] = reqID
	payload["from"] = s.selfID
	payload["t"] = "task"

	ch := make(chan map[string]interface{}, 1)
	s.rpcMu.Lock()
	s.rpcWait[reqID] = ch
	s.rpcMu.Unlock()

	// 同一个局域网优先内网直连，连不上再退回中转/穿透通道
	// （排查问题时可设环境变量 STEPLINK_LAN=off 强制只走中转）
	if s.cfg.Mode != "relay" && os.Getenv("STEPLINK_LAN") != "off" {
		if peer, ok := s.lan.BySelfID(str(payload["to"])); ok {
			// 内网这一跳只等一小会儿：地址过期时不能把整次调用卡满，抢在中转之前失败
			lanTO := timeout
			if lanTO > 2*time.Second {
				lanTO = 2 * time.Second
			}
			if m, done := s.lanRPC(peer, str(payload["action"]), payload, lanTO); done {
				s.rpcMu.Lock()
				delete(s.rpcWait, reqID)
				s.rpcMu.Unlock()
				return m, true
			}
		}
	}
	if s.cfg.Mode == "relay" {
		s.relayTask(payload)
	} else {
		// 手机/电脑已经连着本机房间（内网 ws）时，直接发给它，别绕到中转去
		sent := 0
		if room := s.hub.Room(s.cfg.Room); room != nil {
			sent = room.SendTo([]string{str(payload["to"])}, payload)
		}
		if sent == 0 {
			s.pushToBridge(payload)
		}
	}

	select {
	case m := <-ch:
		return m, true
	case <-time.After(timeout):
		s.rpcMu.Lock()
		delete(s.rpcWait, reqID)
		s.rpcMu.Unlock()
		return nil, false
	}
}

// applyRemoteDevices 中转广播过来的设备清单
func (s *Server) applyRemoteDevices(m map[string]interface{}) {
	list := []DeviceInfo{}
	if arr, ok := m["devices"].([]interface{}); ok {
		for _, it := range arr {
			mp, ok := it.(map[string]interface{})
			if !ok {
				continue
			}
			id := str(mp["id"])
			if id == "" || id == s.selfID {
				continue
			}
			d := DeviceInfo{ID: id, Name: str(mp["name"]), Role: "desktop", Online: true}
			if d.Name == "" {
				d.Name = id
			}
			if v, ok := mp["online"].(bool); ok {
				d.Online = v
			}
			list = append(list, d)
		}
	}
	s.remoteMu.Lock()
	s.remote = list
	s.remoteMu.Unlock()
}

// RemoteDevices 当前已知的其它电脑
func (s *Server) RemoteDevices() []DeviceInfo {
	s.remoteMu.Lock()
	defer s.remoteMu.Unlock()
	out := make([]DeviceInfo, len(s.remote))
	copy(out, s.remote)
	return out
}

// broadcastDevices 中转把设备清单推给所有连接
// notifyTasks 任务有变化时立刻通知所有相关设备，界面据此刷新（不轮询）
func (s *Server) notifyTasks(device string) {
	if device == "" {
		device = s.selfID
	}
	payload := map[string]interface{}{"t": "tasks-changed", "device": device}
	raw, err := json.Marshal(payload)
	if err != nil {
		return
	}
	// 本机界面（没起 hub 的场景下跳过，别在这里空指针）
	if s.hub != nil {
		if room := s.hub.Room(s.cfg.Room); room != nil {
			room.Broadcast(payload, nil)
		}
	}
	// 中转：同一个房间的手机和其它电脑
	if s.cfg.Mode == "relay" && s.hub != nil {
		for _, room := range s.hub.allRooms() {
			room.Broadcast(payload, nil)
		}
	} else {
		s.pushToBridge(payload)
	}
	_ = raw
}

func (s *Server) broadcastDevices(room *Room) {
	if s.cfg.Mode != "relay" || room == nil {
		return
	}
	room.Broadcast(map[string]interface{}{
		"t":       "devices",
		"devices": s.devTable.list(),
	}, nil)
}
