package main

// HTTP 服务、WebSocket 协议处理、外网中转桥接

import (
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"log"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Config 运行参数
type Config struct {
	DeviceID string
	Mode     string
	Port     int
	Room     string
	Name     string
	Token    string
	Relay    string
	DataDir  string
	Open     bool

	HistoryMax int    // 每个房间保留的消息条数
	MaxFileMB  int    // 单文件上限（MB），0 表示不限
	Executor   string // 任务怎么执行：amoo / brain / openclaw（空=本地规则）
	BrainKey   string // 大脑模型 key
	BrainBase  string // 模型接口地址
	BrainModel string // 模型名
	AutoStart  bool   // 开机自启
	ReadOnly   bool   // 只读模式：电脑端也不轮询手机
	RelayHost  string // 中转服务器地址（设置页里填）
	RelayPort  int    // 中转服务器端口

	ConfigPath string // 配置文件实际位置，设置页保存时就写这里
}

// Server 服务主体
type Server struct {
	cfg      Config
	hub      *Hub
	started  time.Time
	mu       sync.Mutex
	bridge   *WS
	bridgeUp bool
	webFS    fs.FS
	agent    *Agent
	shell    *Shell
	brain    *Brain
	uiConns  int32 // 本机界面页面的 WS 连接数，用来判断窗口有没有关
	tasks    *TaskStore

	selfID     string
	live       *liveStore
	events     *sseHub
	mediaMu    sync.Mutex
	mediaWait  map[string]chan []byte
	finder     *PhoneFinder
	phoneMu    sync.Mutex
	lastGood   PhoneLAN // 上次连通的手机地址：断了直接照它重连，不再重新发现
	taskMu     sync.Mutex                          // 手机任务清单缓存：前端 5 秒轮询一次，别每次都去问手机
	taskCache  map[string]*phoneTasksCacheEntry    // 按设备分开缓存，切手机不能串
	snap       *PhoneSnapshot            // 最近上报的那一份（老逻辑还在用）
	snaps      map[string]*PhoneSnapshot // 按设备分开存，三台手机各看各的
	snapMu     sync.RWMutex
	dm         *DMStore
	lanMu      sync.Mutex
	lanOK      bool
	lanAt      int64
	phoneErr   string
	devTable   *deviceTable
	rpcMu      sync.Mutex
	rpcWait    map[string]chan map[string]interface{}
	fileTo     sync.Map // 文件 id -> 私聊目标设备 id
	lan        *LanFinder
	settingsMu sync.RWMutex
	remote     []DeviceInfo
	remoteMu   sync.Mutex
	rlog       *relayLog
	phInfo     map[string]interface{}
	phInfoMu   sync.Mutex
	phInfoAt   int64
	hiddenMu   sync.Mutex
	hiddenMap  map[string]bool
	taskDup    *dedupGuard // 派任务幂等：同一句话连发多帧只认第一帧
	usageCache map[string]interface{}
	usageAt    int64
	bridgeLoop bool
}

func newServer(cfg Config, webFS fs.FS) *Server {
	// 传输层 v1：消息缓存与媒体目录，和手机端同一套命名规则
	InitLink2(filepath.Join(cfg.DataDir, "link2"))
	s := &Server{
		cfg:      cfg,
		hub:      NewHub(cfg.DataDir),
		started:  time.Now(),
		agent:    NewAgent(),
		shell:    NewShell(),
		brain:    NewBrain(cfg.DataDir),
		tasks:    NewTaskStore(cfg.DataDir),
		selfID:   cfg.DeviceID,
		devTable: newDeviceTable(),
		rlog:     newRelayLog(),
		rpcWait:  map[string]chan map[string]interface{}{},
		finder:   newPhoneFinder(),
		dm:       newDMStore(cfg.DataDir),
		taskDup:  newDedupGuard(),
		lan:      newLanFinder(cfg.Room, cfg.Token, cfg.Name, cfg.Port),
	}
	s.webFS = webFS
	s.agent.shell = s.shell
	s.brain.agent = s.agent
	s.brain.shell = s.shell
	s.brain.getCfg = func() (string, string, string) {
		s.settingsMu.RLock()
		defer s.settingsMu.RUnlock()
		return s.cfg.BrainBase, s.cfg.BrainKey, s.cfg.BrainModel
	}
	s.agent.brain = s.brain
	// 任务一变就推送，界面不用轮询
	s.tasks.OnChange = func() { s.notifyTasks(s.selfID) }
	return s
}

// isBridgeUp 外网通道是否连着
func (s *Server) isBridgeUp() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.bridgeUp
}

func (s *Server) setBridge(w *WS) {
	s.mu.Lock()
	s.bridge = w
	s.bridgeUp = w != nil
	s.mu.Unlock()
}

func (s *Server) pushToBridge(payload interface{}) {
	s.mu.Lock()
	b := s.bridge
	s.mu.Unlock()
	if b == nil || b.IsClosed() {
		return
	}
	if raw, err := json.Marshal(payload); err == nil {
		_ = b.SendText(string(raw))
	}
}

// sendToRoomBridge 中转模式下，把指令直接送到房间里的电脑端
func (s *Server) sendToRoomBridge(room *Room, payload interface{}) bool {
	if room == nil {
		return false
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return false
	}
	sent := false
	for _, m := range room.membersSnapshot() {
		if m.Role == "bridge" && m.ws != nil && !m.ws.IsClosed() {
			_ = m.ws.SendText(string(raw))
			sent = true
		}
	}
	return sent
}

func (s *Server) lanIPs() []string {
	var out []string
	ifaces, err := net.Interfaces()
	if err != nil {
		return out
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			if ipnet, ok := a.(*net.IPNet); ok && ipnet.IP.To4() != nil {
				out = append(out, ipnet.IP.String())
			}
		}
	}
	return out
}

// Handler 路由入口
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/ws", s.handleWS)
	mux.HandleFunc("/api/info", s.handleInfo)
	mux.HandleFunc("/api/status", s.handleStatus)
	mux.HandleFunc("/api/update/check", s.handleUpdateCheck)
	mux.HandleFunc("/api/update/apply", s.handleUpdateApply)
	mux.HandleFunc("/api/config", s.handleConfigGet)
	mux.HandleFunc("/api/quit", s.handleQuit)
	mux.HandleFunc("/api/health", s.handleHealth)
	mux.HandleFunc("/api/ui/ping", s.handleUiPing)
	mux.HandleFunc("/api/ingest", s.handleIngest)
	mux.HandleFunc("/api/agent", s.handleAgentHTTP)
	mux.HandleFunc("/api/shell/run", s.handleShellRun)
	mux.HandleFunc("/api/shell/job", s.handleShellJob)
	mux.HandleFunc("/api/shell/jobs", s.handleShellJobs)
	mux.HandleFunc("/api/shell/stop", s.handleShellStop)
	mux.HandleFunc("/api/brain/chat", s.handleBrainChat)
	mux.HandleFunc("/api/brain/status", s.handleBrainStatus)
	mux.HandleFunc("/api/brain/reset", s.handleBrainReset)
	mux.HandleFunc("/api/agent/log", s.handleAgentLog)
	mux.HandleFunc("/api/fs/list", s.handleFsList)
	mux.HandleFunc("/api/fs/download", s.handleFsDownload)
	mux.HandleFunc("/api/fs/upload", s.handleFsUpload)
	mux.HandleFunc("/api/fs/", s.handleFsOp)
	mux.HandleFunc("/api/space", s.handleSpace)
	mux.HandleFunc("/api/dupes", s.handleDupes)
	mux.HandleFunc("/api/clip", s.handleClip)
	mux.HandleFunc("/api/export", s.handleExport)
	mux.HandleFunc("/api/devices", s.handleDevices)
	mux.HandleFunc("/api/history", s.handleHistory)
	mux.HandleFunc("/api/send", s.handleChatSend)
	mux.HandleFunc("/api/lan", s.handleLanPeers)
	mux.HandleFunc("/api/relay/log", s.handleRelayLog)
	mux.HandleFunc("/api/settings", s.handleSettings)
	mux.HandleFunc("/api/phone/status", s.handlePhoneStatus)
	mux.HandleFunc("/api/phone/overview", s.handlePhoneOverview)
	mux.HandleFunc("/api/phone/screen.jpg", s.handlePhoneScreen)
	mux.HandleFunc("/api/phone/cast/state", s.handlePhoneCastState)
	mux.HandleFunc("/api/phone/cast/start", s.handlePhoneCastStart)
	mux.HandleFunc("/api/phone/castmjpg", s.handlePhoneCastMJPEG)
	mux.HandleFunc("/api/phone/casth264", s.handlePhoneCastH264)
	mux.HandleFunc("/api/phone/ctrl", s.handlePhoneCtrl)
	mux.HandleFunc("/api/phone/media", s.handlePhoneMedia)
	mux.HandleFunc("/api/phone/thumb", s.handlePhoneThumb)
	mux.HandleFunc("/api/phone/calendar", s.handlePhoneCalendar)
	mux.HandleFunc("/api/phone/drop", s.handlePhoneDrop)
	mux.HandleFunc("/api/phone/calendar/add", s.handlePhoneCalendarAdd)
	mux.HandleFunc("/api/phone/weather", s.handlePhoneWeather)
	mux.HandleFunc("/api/phone/weather/search", s.handlePhoneWeatherSearch)
	mux.HandleFunc("/api/phone/weather/city", s.handlePhoneWeatherCity)
	mux.HandleFunc("/api/phone/mediafile", s.handlePhoneMediaFile)
	mux.HandleFunc("/api/phone/file", s.handlePhoneFile)
	mux.HandleFunc("/api/phone/zip", s.handlePhoneZip)
	mux.HandleFunc("/api/phone/fs/delete", s.handlePhoneFsDelete)
	mux.HandleFunc("/api/phone/fs/copy", s.handlePhoneFsCopy)
	mux.HandleFunc("/api/phone/fs/move", s.handlePhoneFsMove)
	mux.HandleFunc("/api/phone/notifs", s.handlePhoneNotifs)
	mux.HandleFunc("/api/phone/stream", s.handlePhoneStream)
	mux.HandleFunc("/api/remote/shell", s.handleRemoteShell)
	mux.HandleFunc("/api/remote/fetch", s.handleRemoteFetch)
	mux.HandleFunc("/api/remote/put", s.handleRemotePut)
	mux.HandleFunc("/api/phone/reply", s.handlePhoneReply)
	mux.HandleFunc("/api/phone/files", s.handlePhoneFiles)
	mux.HandleFunc("/api/phone/sms", s.handlePhoneSMS)
	mux.HandleFunc("/api/phone/calls", s.handlePhoneCalls)
	mux.HandleFunc("/api/phone/contacts", s.handlePhoneContacts)
	mux.HandleFunc("/api/phone/upload", s.handlePhoneUpload)
	mux.HandleFunc("/api/phone/wan", s.handlePhoneWan)
	mux.HandleFunc("/api/tasks", s.handleTasks)
	mux.HandleFunc("/api/tasks/update", s.handleTaskUpdate)
	mux.HandleFunc("/api/tasks/exec", s.handleTaskExecResult)
	mux.HandleFunc("/api/tasks/delete", s.handleTaskDelete)
	mux.HandleFunc("/api/phone-info", s.handlePhoneInfo)
	mux.HandleFunc("/api/amoo-usage", s.handleAmooUsage)
	mux.HandleFunc("/api/open-url", s.handleOpenURL)
	mux.HandleFunc("/api/studio", s.handleStudio)
	mux.HandleFunc("/api/live", func(w http.ResponseWriter, r *http.Request) {
		if !s.checkToken(w, r) {
			return
		}
		writeJSON(w, 200, s.liveStatus())
	})
	mux.HandleFunc("/api/events", s.handleEvents)
	mux.HandleFunc("/api/link2/media", s.handleLink2Media)
	mux.HandleFunc("/api/openclaw/status", s.handleOclawStatus)
	mux.HandleFunc("/api/openclaw/install", s.handleOclawInstall)
	mux.HandleFunc("/api/openclaw/start", s.handleOclawStart)
	mux.HandleFunc("/api/openclaw/stop", s.handleOclawStop)
	mux.HandleFunc("/api/openclaw/bind", s.handleOclawBind)
	mux.HandleFunc("/api/openclaw/config", s.handleOclawOpenConfig)
	mux.HandleFunc("/api/cache/info", s.handleCacheInfo)
	mux.HandleFunc("/api/cache/clean", s.handleCacheClean)
	mux.HandleFunc("/api/cache/open", s.handleCacheOpen)
	mux.HandleFunc("/api/abort", s.handleAbort)
	mux.HandleFunc("/api/queue", s.handleQueue)
	mux.HandleFunc("/api/queue/cancel", s.handleQueueCancel)
	mux.HandleFunc("/api/tasks/log", s.handleTaskLog)
	mux.HandleFunc("/api/tasks/history", s.handleTaskHistory)
	mux.HandleFunc("/api/tasks/reload", s.handleTasksReload)
	mux.HandleFunc("/api/tasks/sync", s.handleTasksSync)
	mux.HandleFunc("/", s.handleStatic)
	return mux
}

// isLocalRequest 请求是不是来自本机（本机界面 = 控制台，不再校验加密码）
func isLocalRequest(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = strings.Trim(r.RemoteAddr, "[]")
	}
	host = strings.TrimSpace(host)
	return host == "127.0.0.1" || host == "::1" || host == "localhost" || host == ""
}

// handleQuit 从界面上点「停止运行」时用；只允许本机调用
func (s *Server) handleQuit(w http.ResponseWriter, r *http.Request) {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil || (host != "127.0.0.1" && host != "::1") {
		writeJSON(w, 403, map[string]interface{}{"ok": false, "error": "只能在本机操作"})
		return
	}
	// 先把响应完整写回去并冲刷掉，别让界面一直等着
	body := []byte(`{"ok":true}`)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Content-Length", strconv.Itoa(len(body)))
	w.Header().Set("Connection", "close")
	w.WriteHeader(200)
	_, _ = w.Write(body)
	if f, ok := w.(http.Flusher); ok {
		f.Flush()
	}
	// 再把界面窗口和进程一起收掉
	go func() {
		time.Sleep(400 * time.Millisecond)
		killUIWindow()
		time.Sleep(300 * time.Millisecond)
		os.Exit(0)
	}()
}

// handleUiPing 界面活着就在打这个接口，用来判断窗口有没有被关掉
func (s *Server) handleUiPing(w http.ResponseWriter, r *http.Request) {
	markUiPing()
	writeJSON(w, 200, map[string]interface{}{"ok": true})
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, map[string]interface{}{"ok": true, "version": version, "pid": os.Getpid()})
}

// handleStatus 一眼看清现在的情况：房间、在线设备、桥接状态。
// 中转端没有界面，出问题时先看这个，不用翻日志。
func (s *Server) handleStatus(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	bridgeUp := s.bridgeUp
	s.mu.Unlock()

	roomCode := s.cfg.Room
	rawRooms := s.hub.Stats()
	rooms := make([]map[string]interface{}, 0, len(rawRooms))
	for _, r := range rawRooms {
		if code, _ := r["room"].(string); code == "" {
			continue // 空名房间是历史残留，不往界面送
		}
		rooms = append(rooms, r)
	}

	var phones interface{} = s.finder.List()
	if s.cfg.Mode == "relay" {
		// 中转模式下没人做局域网广播，finder 永远是空的；
		// 在线手机要从活跃房间推出来，否则界面一直显示 0 台手机、房间为空
		best, bestPeers := "", 0
		for _, r := range rooms {
			code, _ := r["room"].(string)
			if n, ok := r["peers"].(int); ok && n > bestPeers {
				best, bestPeers = code, n
			}
		}
		if roomCode == "" {
			roomCode = best
		}
		if roomCode != "" {
			found := make([]map[string]interface{}, 0, 4)
			for _, p := range s.hub.Room(roomCode).Peers() {
				if role, _ := p["role"].(string); role == "phone" || role == "mobile" {
					found = append(found, p)
				}
			}
			phones = found
		}
	}

	writeJSON(w, 200, map[string]interface{}{
		"ok":      true,
		"version": version,
		"mode":    s.cfg.Mode,
		"room":    roomCode,
		"bridge":  bridgeUp,
		"rooms":   rooms,
		"phones":  phones,
		"nowMs":   nowMs(),
	})
}

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	ips := s.lanIPs()
	lan := make([]string, 0, len(ips))
	mob := make([]string, 0, len(ips))
	for _, ip := range ips {
		lan = append(lan, fmt.Sprintf("http://%s:%d", ip, s.cfg.Port))
		mob = append(mob, fmt.Sprintf("http://%s:%d/m?room=%s", ip, s.cfg.Port, s.cfg.Room))
	}
	s.mu.Lock()
	bridgeUp := s.bridgeUp
	s.mu.Unlock()

	writeJSON(w, 200, map[string]interface{}{
		"version":      version,
		"mode":         s.cfg.Mode,
		"room":         s.cfg.Room,
		"selfId":       s.selfID,
		"name":         s.cfg.Name,
		"port":         s.cfg.Port,
		"lanUrls":      lan,
		"mobileUrls":   mob,
		"relay":        s.cfg.Relay,
		"tokenOn":      s.cfg.Token != "",
		"bridgeOnline": bridgeUp,
		"rooms":        s.hub.Stats(),
		"uptime":       int(time.Since(s.started).Seconds()),
	})
}

// handleConfigGet 只读展示当前生效的配置，方便用户核对
func (s *Server) handleConfigGet(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, map[string]interface{}{
		"mode":    s.cfg.Mode,
		"port":    s.cfg.Port,
		"room":    s.cfg.Room,
		"relay":   s.cfg.Relay,
		"tokenOn": s.cfg.Token != "",
		"name":    s.cfg.Name,
	})
}

func (s *Server) handleStatic(w http.ResponseWriter, r *http.Request) {
	name := strings.TrimPrefix(r.URL.Path, "/")
	if name == "" {
		// 中转端有自己的界面：只看端口和在线设备，不显示电脑端那套功能
		if s.cfg.Mode == "relay" {
			name = "relay.html"
		} else {
			name = "index.html"
		}
	}
	// 浏览器总会来要 favicon，没这个东西控制台每次都报一条 404，
	// 会把真正的报错淹掉，干脆空着回掉
	if name == "favicon.ico" {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if name == "m" || name == "m/" {
		name = "mobile.html"
	}
	if name == "tool" || name == "tool/" {
		name = "tool.html"
	}
	if strings.Contains(name, "..") {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	f, err := s.webFS.Open(name)
	if err != nil {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || st.IsDir() {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	seeker, ok := f.(io.ReadSeeker)
	if !ok {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	// 界面资源一律不缓存：中转端换版本后刷新就能拿到新界面，不会还停在旧的
	w.Header().Set("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
	w.Header().Set("Pragma", "no-cache")
	w.Header().Set("Expires", "0")

	// 页面里引用的 css/js 带上版本号：光靠响应头不够，浏览器里挂着的旧页面
	// 会把 /relay.js 从缓存里拿出来用，版本变了引用不变就还是老界面。
	if strings.HasSuffix(name, ".html") {
		if raw, err := io.ReadAll(io.LimitReader(f, 2<<20)); err == nil {
			body := string(raw)
			// 页面自带版本号，刷新后哨兵才能拿它跟服务器比
			body = strings.Replace(body, "<head>", "<head><meta name=\"sl-ver\" content=\""+version+"\">", 1)
			body = strings.ReplaceAll(body, "\"/app.css\"", "\"/app.css?v="+version+"\"")
			body = strings.ReplaceAll(body, "\"/relay.js\"", "\"/relay.js?v="+version+"\"")
			body = strings.ReplaceAll(body, "\"/desk.js\"", "\"/desk.js?v="+version+"\"")
			body = strings.ReplaceAll(body, "\"/style.css\"", "\"/style.css?v="+version+"\"")
			w.Header().Set("Content-Length", strconv.Itoa(len(body)))
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = io.WriteString(w, body)
			return
		}
	}
	http.ServeContent(w, r, name, st.ModTime(), seeker)
}

func writeJSON(w http.ResponseWriter, code int, v interface{}) {
	b, _ := json.Marshal(v)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Access-Control-Allow-Origin", "*")
	// 接口一律不缓存：否则界面轮询拿到的是浏览器缓存里的旧数据
	w.Header().Set("Cache-Control", "no-store, no-cache, must-revalidate")
	w.Header().Set("Pragma", "no-cache")
	w.WriteHeader(code)
	w.Write(b)
}

// handleIngest 手机采集端上报通知
func (s *Server) handleIngest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "method_not_allowed"})
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 4*1024*1024))
	if err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "read_failed"})
		return
	}
	var body struct {
		Room   string `json:"room"`
		Token  string `json:"token"`
		Device string `json:"device"`
		Items  []struct {
			Key     string `json:"key"`
			Pkg     string `json:"pkg"`
			App     string `json:"app"`
			Conv    string `json:"conv"`
			Title   string `json:"title"`
			Text    string `json:"text"`
			Ts      int64  `json:"ts"`
			Ongoing bool   `json:"ongoing"`
		} `json:"items"`
	}
	if err := json.Unmarshal(raw, &body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "bad_json"})
		return
	}
	if s.cfg.Token != "" && body.Token != s.cfg.Token {
		writeJSON(w, 401, map[string]interface{}{"ok": false, "error": "bad_token", "message": "配对密钥不对"})
		return
	}
	code := sanitizeRoom(body.Room)
	if code == "" {
		code = s.cfg.Room
	}
	if code == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "no_room", "message": "缺少房间号"})
		return
	}
	room := s.hub.Room(code)
	device := body.Device
	if device == "" {
		device = "我的手机"
	}
	if len(device) > 32 {
		device = device[:32]
	}

	accepted := 0
	for _, it := range body.Items {
		if it.Text == "" && it.Title == "" {
			continue
		}
		ts := it.Ts
		if ts <= 0 {
			ts = nowMs()
		}
		msg := map[string]interface{}{
			"t":     "msg",
			"kind":  "notice",
			"id":    "n" + shortID(10, msgChars),
			"ts":    ts,
			"from":  map[string]interface{}{"id": "collector-" + device, "role": "mobile", "name": device},
			"key":   clip(it.Key, 200),
			"app":   clip(it.App, 24),
			"pkg":   clip(it.Pkg, 64),
			"conv":  clip(it.Conv, 40),
			"title": clip(it.Title, 200),
			"body":  clip(it.Text, 2000),
		}
		room.Push(msg)
		room.Broadcast(msg, nil)
		s.pushToBridge(msg)
		accepted++
	}
	log.Printf("[上报] %s %s %d 条通知，房间在线 %d", code, device, accepted, room.Count())
	writeJSON(w, 200, map[string]interface{}{"ok": true, "accepted": accepted, "peers": room.Count()})
}

func clip(s string, n int) string {
	if len(s) > n {
		return s[:n]
	}
	return s
}

func sanitizeRoom(code string) string {
	code = strings.ToUpper(strings.TrimSpace(code))
	var b strings.Builder
	for _, c := range code {
		if (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') {
			b.WriteRune(c)
		}
	}
	out := b.String()
	if len(out) > 12 {
		out = out[:12]
	}
	return out
}

type connState struct {
	s      *Server
	ws     *WS
	room   *Room
	member *Member
	hello  bool
	local  bool // 来自本机（界面自己的连接），不再校验加密码
}

func (s *Server) handleWS(w http.ResponseWriter, r *http.Request) {
	ws, err := Upgrade(w, r)
	if err != nil {
		return
	}
	st := &connState{s: s, ws: ws, local: isLocalRequest(r)}
	if st.local {
		atomic.AddInt32(&s.uiConns, 1)
	}

	// 10 秒内不打招呼就断开
	timer := time.AfterFunc(10*time.Second, func() {
		if !st.hello {
			ws.Close()
		}
	})

	ws.OnText = func(raw string) { st.onText(raw) }
	ws.OnClose = func() {
		timer.Stop()
		if st.local {
			// 界面窗口关了：没有本机页面连着就退出程序（中转端不参与，它要常驻）
			// 内嵌窗口的构建（电脑端、Windows 上的中转端）：窗口关了程序就退出，和电脑端一致
			if atomic.AddInt32(&s.uiConns, -1) <= 0 && (s.cfg.Mode != "relay" || nativeShell) {
				time.AfterFunc(1500*time.Millisecond, func() {
					if atomic.LoadInt32(&s.uiConns) <= 0 {
						log.Printf("界面已关闭，退出程序")
						killUIWindow()
						os.Exit(0)
					}
				})
			}
		}
		if st.room != nil && st.member != nil {
			st.room.Remove(ws)
			if st.member.Role == "bridge" {
				st.s.devTable.removeIf(st.member.ID, st.ws)
				st.s.broadcastDevices(st.room)
			}
			st.room.Broadcast(st.room.Presence(), nil)
			st.s.pushPeersToBridge(st.room)
			st.s.rlog.add("offline", "设备 "+st.member.Name+" 断开（房间 "+st.room.Code+"）")
			log.Printf("[离线] %s %s 剩%d", st.room.Code, st.member.Name, st.room.Count())
		}
	}
}

func (st *connState) send(v interface{}) {
	if b, err := json.Marshal(v); err == nil {
		_ = st.ws.SendText(string(b))
	}
}

func (st *connState) onText(raw string) {
	var msg map[string]interface{}
	if err := json.Unmarshal([]byte(raw), &msg); err != nil {
		return
	}
	typ, _ := msg["t"].(string)

	if typ == "hello" {
		if st.hello {
			return
		}
		token, _ := msg["token"].(string)
		// 本机界面就是控制台：跟 HTTP 那边一样免密钥，否则自己的页面会被自己踢掉
		// 中转端自己设了密钥就按中转的校验；没设就交给房间自己仲裁（第一台设备定密钥）
		if !st.local && st.s.cfg.Token != "" && token != st.s.cfg.Token {
			st.send(map[string]interface{}{"t": "error", "code": "bad_token", "message": "配对密钥不对"})
			st.ws.Close()
			return
		}
		code := sanitizeRoom(str(msg["room"]))
		if code == "" {
			code = st.s.cfg.Room
		}
		if code == "" {
			code = "PUBLIC" // 中转端没限定房间时，没填房间的客户端统一进这里
		}
		st.room = st.s.hub.Room(code)
		role := str(msg["role"])
		if role == "" {
			role = "mobile"
		}
		// 房间级密钥：电脑端填了密钥，手机必须填一样的
		if !st.local && st.s.cfg.Token == "" && !st.room.claimKey(token, role) {
			st.send(map[string]interface{}{"t": "error", "code": "bad_token", "message": "配对密钥不对"})
			st.ws.Close()
			return
		}
		id := str(msg["id"])
		if id == "" {
			// 电脑端用固定身份，刷新页面也不会换人；手机才临时生成
			if role == "mobile" {
				id = shortID(8, msgChars)
			} else {
				id = st.s.cfg.DeviceID
			}
		}
		name := str(msg["name"])
		if name == "" {
			if role == "bridge" {
				name = "外网通道"
			} else {
				name = "未命名设备"
			}
		}
		st.member = st.room.Add(st.ws, id, role, name)
		if lan := str(msg["lan"]); lan != "" {
			st.member.Lan = lan
		}
		st.hello = true

		st.send(map[string]interface{}{
			"t":          "welcome",
			"room":       st.room.Code,
			"self":       st.member.peerInfo(),
			"peers":      st.room.Peers(),
			"history":    st.room.History(120),
			"serverTime": nowMs(),
			"version":    version,
		})
		// 连进来的人也发一份，省得它等下一次变动才知道房间里有谁
		st.room.Broadcast(st.room.Presence(), nil)
		st.s.pushPeersToBridge(st.room)
		if role == "bridge" {
			// 中转侧登记这台电脑，供其它设备派任务
			st.s.devTable.put(id, name, st.ws)
		}
		st.s.broadcastDevices(st.room)
		roleCN := "设备"
		switch role {
		case "bridge":
			roleCN = "电脑"
		case "mobile":
			roleCN = "手机"
		}
		st.s.rlog.add("online", roleCN+" "+name+" 连上（房间 "+st.room.Code+"）")
		log.Printf("[在线] %s %s %s 共%d", st.room.Code, role, name, st.room.Count())
		return
	}

	if !st.hello || st.room == nil {
		return
	}

	switch typ {
	case "task":
		// 只记派出去的，回执不记（否则日志里一半是空标题的回执）
		if to := str(msg["to"]); to != "" && str(msg["action"]) != "result" {
			st.s.rlog.add("task", st.member.Name+" 派任务给 "+to+"："+clip(str(msg["title"]), 24))
		}
		st.s.handleTaskRPC(msg)
		return
	case "msg":
		if to := str(msg["to"]); to != "" && st.member.Role != "bridge" {
			// 私聊经中转时只投给目标
			to = st.s.resolveDirectID(st.room, to, str(msg["toName"]))
			out := st.s.cloneDirect(st.member, msg, to)
			st.s.dm.push(st.member.ID, to, out)
			st.room.SendTo([]string{to, st.member.ID}, out)
			st.s.pushToBridge(map[string]interface{}{
				"t": "msg", "kind": str(msg["kind"]), "body": str(msg["body"]),
				"to": to, "from": out["from"],
			})
			st.s.rlog.add("msg", st.member.Name+" → 私聊 "+clip(str(msg["body"]), 30))
			return
		}
		if st.member.Role == "bridge" {
			// 电脑端发出来的消息：补上 from，别让对面认不出是谁
			if _, ok := msg["from"]; !ok {
				msg["from"] = map[string]interface{}{
					"id": st.member.ID, "role": "desktop", "name": st.member.Name,
				}
			}
			if to := str(msg["to"]); to != "" {
				// 私聊只送到目标那一台，别广播给房间里其他人
				to = st.s.resolveDirectID(st.room, to, str(msg["toName"]))
				msg["to"] = to
				if str(msg["id"]) == "" {
					msg["id"] = shortID(10, msgChars)
				}
				if _, ok := msg["ts"]; !ok {
					msg["ts"] = nowMs()
				}
				msg["dm"] = true
				st.s.dm.push(st.member.ID, to, msg)
				st.room.SendTo([]string{to, st.member.ID}, msg)
				st.s.rlog.add("msg", st.member.Name+" → 私聊 "+clip(str(msg["body"]), 30))
				return
			}
			st.room.Push(msg)
			st.room.Broadcast(msg, st.ws)
			return
		}
		if to := str(msg["to"]); to != "" && to != st.member.ID {
			// 私聊：只送到对方和自己
			st.s.sendDirect(st.room, st.member, msg, to)
			return
		}
		out := st.room.TextMessage(st.member, str(msg["kind"]), str(msg["body"]))
		st.room.Push(out)
		n := st.room.Broadcast(out, nil) // 回显给发送方，前端按 id 去重
		st.s.pushToBridge(out)
		st.s.rlog.add("msg", st.member.Name+" 发消息到 "+st.room.Code+"（"+strconv.Itoa(n)+" 台收到）")
		if n <= 1 {
			body := str(msg["body"])
			if len(body) > 24 {
				body = body[:24]
			}
			log.Printf("[离线暂存] %s %s %s", st.room.Code, str(msg["kind"]), body)
		}
	case "file":
		phase := str(msg["phase"])
		fid := str(msg["id"])
		// 私聊文件：begin 时记下目标，后续分片只发给这条线的两个人
		var directTo string
		if phase == "begin" {
			if lim := st.s.cfg.MaxFileMB; lim > 0 {
				if sz, ok := msg["size"].(float64); ok && sz > float64(lim)*1024*1024 {
					st.send(map[string]interface{}{
						"t": "error", "code": "file_too_large",
						"message": fmt.Sprintf("单个文件不能超过 %d MB", lim),
					})
					return
				}
			}
			if to := str(msg["to"]); to != "" {
				st.s.fileTo.Store(fid, to)
			}
		}
		if v, ok := st.s.fileTo.Load(fid); ok {
			directTo = str(v)
		}
		if phase == "end" {
			st.s.fileTo.Delete(fid)
		}
		if phase == "begin" {
			meta := map[string]interface{}{
				"t":      "file",
				"phase":  "begin",
				"id":     str(msg["id"]),
				"ts":     nowMs(),
				"from":   map[string]interface{}{"id": st.member.ID, "role": st.member.Role, "name": st.member.Name},
				"name":   str(msg["name"]),
				"size":   msg["size"],
				"mime":   str(msg["mime"]),
				"chunks": msg["chunks"],
			}
			if directTo != "" {
				meta["to"] = directTo
				meta["dm"] = true
				st.s.dm.push(st.member.ID, directTo, meta)
				st.room.SendTo([]string{directTo, st.member.ID}, meta)
				st.s.pushToBridge(meta)
				return
			}
			st.room.Push(meta)
			st.room.Broadcast(meta, nil)
			st.s.pushToBridge(meta)
			return
		}
		msg["from"] = map[string]interface{}{"id": st.member.ID, "role": st.member.Role, "name": st.member.Name}
		if directTo != "" {
			msg["to"] = directTo
			msg["dm"] = true
			st.room.SendTo([]string{directTo, st.member.ID}, msg)
			st.s.pushToBridge(msg)
			return
		}
		st.room.Broadcast(msg, nil)
		st.s.pushToBridge(msg)
	case "agent":
		body := str(msg["body"])
		if strings.TrimSpace(body) == "" {
			return
		}
		// 带 task 的是任务详情里的对话：只在任务面板显示，不进聊天、不记聊天历史
		taskID := str(msg["task"])
		if taskID == "" {
			echo := st.room.TextMessage(st.member, "text", body)
			st.room.Push(echo)
			st.room.Broadcast(echo, nil)
			st.s.pushToBridge(echo)
		}
		if st.s.cfg.Mode == "relay" {
			// 中转不执行任何电脑操作，把指令原样转给电脑端
			fwd := map[string]interface{}{
				"t":      "agent",
				"body":   body,
				"caller": st.member.ID,
			}
			if taskID != "" {
				fwd["task"] = taskID
			}
			ok := st.s.sendToRoomBridge(st.room, fwd)
			if !ok {
				miss := agentReply(AgentResult{OK: false, Op: "route", Text: "电脑端还没连上中转，指令没法送到。等电脑那边显示「外网通道已连接」再试。"})
				if taskID != "" {
					miss["task"] = taskID
					st.room.Broadcast(miss, nil)
					return
				}
				st.room.Push(miss)
				st.room.Broadcast(miss, nil)
			}
			return
		}
		member, roomRef := st.member, st.room
		go func() {
			// 任务执行出 panic 不能把整个服务带走
			defer func() {
				if r := recover(); r != nil {
					log.Printf("[任务] 执行异常：%v", r)
				}
			}()
			res := st.s.runAgentTask(body, member.ID, "phone")
			reply := agentReply(res)
			if taskID != "" {
				// 任务详情对话：只广播给界面按 task 归位，不写聊天历史
				reply["task"] = taskID
				roomRef.Broadcast(reply, nil)
				st.s.pushToBridge(reply)
			} else {
				roomRef.Push(reply)
				roomRef.Broadcast(reply, nil)
				st.s.pushToBridge(reply)
			}
			log.Printf("[电脑操作] %s %s -> %v", roomRef.Code, body, res.OK)
		}()
	case "tasks-changed":
		// 谁的任务变了，就带着设备 id 转给所有人，界面立刻刷新
		if dev := str(msg["device"]); dev != "" && dev != st.member.ID {
			// 来自别的设备：转发给本机界面和通道
		}
		st.room.Broadcast(msg, st.ws)
		st.s.pushToBridge(msg)
		return
	case "peers":
		list := normalizePeers(msg["peers"])
		st.room.SetVirtual(st.member.ID, list)
		st.room.Broadcast(st.room.Presence(), nil)
	case "typing", "read":
		msg["from"] = map[string]interface{}{"id": st.member.ID, "role": st.member.Role, "name": st.member.Name}
		st.room.Broadcast(msg, st.ws)
	case "addr":
		// 手机换网 / IP 变了就重报一次：空值也要覆盖，
		// 否则手机切到 5G 后电脑端还在照旧地址连内网，任务会一直卡在“思考中”
		if st.member != nil {
			st.member.Lan = str(msg["lan"])
			st.room.Broadcast(st.room.Presence(), nil)
		}
	case "ping":
		st.send(map[string]interface{}{"t": "pong", "ts": nowMs()})
	}
}

// normalizePeers 把 JSON 里的设备数组转成结构体
func normalizePeers(v interface{}) []map[string]interface{} {
	arr, ok := v.([]interface{})
	if !ok {
		return nil
	}
	out := make([]map[string]interface{}, 0, len(arr))
	for _, it := range arr {
		m, ok := it.(map[string]interface{})
		if !ok {
			continue
		}
		it2 := map[string]interface{}{
			"id":    str(m["id"]),
			"role":  str(m["role"]),
			"name":  str(m["name"]),
			"since": m["since"],
			"via":   "relay",
		}
		if lan := str(m["lan"]); lan != "" {
			it2["lan"] = lan
		}
		out = append(out, it2)
	}
	return out
}

func str(v interface{}) string {
	if v == nil {
		return ""
	}
	if s, ok := v.(string); ok {
		return s
	}
	return fmt.Sprintf("%v", v)
}

// 心跳：清理假死连接
func (s *Server) heartbeat() {
	t := time.NewTicker(25 * time.Second)
	defer t.Stop()
	for range t.C {
		for _, st := range s.hub.allRooms() {
			for _, m := range st.membersSnapshot() {
				if m.ws.Idle() > 75*time.Second {
					m.ws.Close()
				} else {
					_ = m.ws.Ping()
				}
			}
		}
	}
}

// relayURL 当前生效的中转地址（设置页改了立刻生效）
func (s *Server) relayURL() string {
	s.settingsMu.RLock()
	defer s.settingsMu.RUnlock()
	return strings.TrimSpace(s.cfg.Relay)
}

// reloadRelay 设置页改完中转地址后调用：断开旧连接，让重连循环用新地址
func (s *Server) reloadRelay() {
	s.mu.Lock()
	w := s.bridge
	s.mu.Unlock()
	if w != nil && !w.IsClosed() {
		w.Close()
	}
}

// startBridge 外网穿透：本机连公网中转
// startBridgeOnce 保证外网重连循环只起一份
func (s *Server) startBridgeOnce() {
	s.mu.Lock()
	if s.bridgeLoop {
		s.mu.Unlock()
		return
	}
	s.bridgeLoop = true
	s.mu.Unlock()
	s.startBridge()
}

func (s *Server) startBridge() {
	go func() {
		retry := 1
		for {
			url := s.relayURL()
			if url == "" {
				// 设置里把中转地址清空了：等着，别空转
				time.Sleep(2 * time.Second)
				continue
			}
			if !strings.HasSuffix(url, "/ws") {
				url = strings.TrimRight(url, "/") + "/ws"
			}
			log.Printf("[外网通道] 连接 %s", url)
			ws, err := Dial(url, 12*time.Second)
			if err != nil {
				log.Printf("[外网通道] 连接失败：%v，%d 秒后重试", err, retry)
				time.Sleep(time.Duration(retry) * time.Second)
				retry *= 2
				if retry > 10 {
					retry = 10
				}
				continue
			}
			retry = 1
			s.setBridge(ws)
			log.Printf("[外网通道] 已连接")

			helloMsg := mustJSON(map[string]interface{}{
				"t":     "hello",
				"role":  "bridge",
				"room":  s.cfg.Room,
				"token": s.cfg.Token,
				"name":  s.cfg.Name,
				"id":    s.cfg.DeviceID,
			})

			done := make(chan struct{})
			ws.OnText = func(raw string) {
				var m map[string]interface{}
				if json.Unmarshal([]byte(raw), &m) != nil {
					return
				}
				typ := str(m["t"])
				if typ == "presence" {
					list := normalizePeers(m["peers"])
					s.learnPhoneAddr(list)
					room := s.hub.Room(s.cfg.Room)
					// 用本机设备号做 key：同房间多台电脑各自登记，不会互相覆盖
					room.SetVirtual("bridge:"+s.cfg.DeviceID, list)
					room.Broadcast(room.Presence(), nil)
					return
				}
				if typ == "devices" {
					s.applyRemoteDevices(m)
					return
				}
				if typ == "tasks-changed" {
					if room := s.hub.Room(s.cfg.Room); room != nil {
						room.Broadcast(m, nil)
					}
					return
				}
				if typ == "task" {
					s.handleTaskRPC(m)
					return
				}
				if typ == "welcome" {
					// 中转刚把房间里的设备一次性给过来。以前这里直接丢掉，
					// 只能等下一次 presence 广播，所以刚启动会空等十几秒。
					list := normalizePeers(m["peers"])
					s.learnPhoneAddr(list)
					room := s.hub.Room(s.cfg.Room)
					if room != nil && list != nil {
						room.SetVirtual("bridge:"+s.cfg.DeviceID, list)
						room.Broadcast(room.Presence(), nil)
					}
					return
				}
				if typ == "pong" {
					return
				}
				if typ == "error" {
					log.Printf("[外网通道] 中转拒绝：%s", str(m["message"]))
					return
				}
				room := s.hub.Room(s.cfg.Room)
				if typ == "agent" {
					// 手机在外网，指令由这台电脑执行
					body := str(m["body"])
					caller := "relay:" + str(m["caller"])
					taskID := str(m["task"])
					if strings.TrimSpace(body) == "" {
						return
					}
					go func() {
						res := s.runAgentTask(body, caller, "phone")
						reply := agentReply(res)
						if taskID != "" {
							reply["task"] = taskID
							room.Broadcast(reply, nil)
							s.pushToBridge(reply)
						} else {
							room.Push(reply)
							room.Broadcast(reply, nil)
							s.pushToBridge(reply)
						}
						log.Printf("[电脑操作/外网] %s -> %v", body, res.OK)
					}()
					return
				}
				if typ == "msg" {
					// 私聊：落到本机的私聊存档，不进公共历史
					if to := str(m["to"]); to != "" {
						from := ""
						if f, ok := m["from"].(map[string]interface{}); ok {
							from = str(f["id"])
						}
						if from != "" {
							s.dm.push(from, s.selfID, m)
						}
						room.Broadcast(m, nil)
						return
					}
					room.Push(m)
				}
				room.Broadcast(m, nil)
			}
			var closeOnce sync.Once
			ws.OnClose = func() { closeOnce.Do(func() { close(done) }) }

			// 先挂好 OnText 再打招呼，否则中转回得快时首批消息会丢
			_ = ws.SendText(helloMsg)

			<-done
			s.setBridge(nil)
			log.Printf("[外网通道] 断开，1 秒后重连")
			time.Sleep(time.Second)
		}
	}()
}

// pushPeersToBridge 把本方直连设备列表告诉中转，让外网设备能看到
func (s *Server) pushPeersToBridge(room *Room) {
	if s.cfg.Mode != "bridge" || room == nil {
		return
	}
	b := s.bridge
	if b == nil {
		return
	}
	list := room.LocalPeers()
	_ = b.SendText(mustJSON(map[string]interface{}{
		"t":     "peers",
		"room":  s.cfg.Room,
		"peers": list,
	}))
}

func mustJSON(v interface{}) string {
	b, _ := json.Marshal(v)
	return string(b)
}

// Start 启动服务
func (s *Server) Start() error {
	srv := &http.Server{
		Addr:              fmt.Sprintf("0.0.0.0:%d", s.cfg.Port),
		Handler:           s.Handler(),
		ReadHeaderTimeout: 15 * time.Second,
		// 只加空闲超时：读写超时不能设，否则大文件传一半会被掐断
		IdleTimeout: 120 * time.Second,
	}
	if err := os.MkdirAll(s.cfg.DataDir, 0o755); err != nil {
		log.Printf("存档目录创建失败：%v", err)
	}
	go s.heartbeat()
	// 局域网发现已关闭：不再监听 8688、不再收广播、不再扫网段。
	// 手机地址只从中转端下发、上次连通的地址、手动填写这三处来。
	if s.cfg.Mode != "relay" {
		s.lan.setSelf(localIP(), s.cfg.Port)
		s.lan.setID(s.selfID)
		s.lan.start(s.finder)
	}
	if s.cfg.Mode != "relay" && s.relayURL() != "" {
		s.startBridgeOnce()
	}
	return srv.ListenAndServe()
}

// handleOpenURL 用独立窗口打开一个网址（嵌不进 iframe 的页面用这个）
// handleStudio 内嵌浏览器（studio stepx）的显示、定位、隐藏
func (s *Server) handleStudio(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	q := r.URL.Query()
	switch strings.TrimSpace(q.Get("mode")) {
	case "hide":
		studioHideWin()
		writeJSON(w, 200, map[string]interface{}{"ok": true})
		return
	case "reload":
		studioReloadWin()
		writeJSON(w, 200, map[string]interface{}{"ok": true})
		return
	}
	atoi := func(k string) int { v, _ := strconv.Atoi(strings.TrimSpace(q.Get(k))); return v }
	if ok := studioShowAt(atoi("x"), atoi("y"), atoi("w"), atoi("h")); !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "fallback": true})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true})
}

func (s *Server) handleOpenURL(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	u := strings.TrimSpace(r.URL.Query().Get("u"))
	if u == "" || !(strings.HasPrefix(u, "http://") || strings.HasPrefix(u, "https://")) {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "网址不对"})
		return
	}
	go openBrowser(u)
	writeJSON(w, 200, map[string]interface{}{"ok": true})
}

// handlePhoneInfo 首页状态标签用：手机名字、电量、局域网地址、存储
func (s *Server) handlePhoneInfo(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	s.phInfoMu.Lock()
	cached := s.phInfo
	fresh := nowMs()-s.phInfoAt < 5000
	s.phInfoMu.Unlock()
	if fresh && cached != nil {
		writeJSON(w, 200, cached)
		return
	}
	out := map[string]interface{}{"ok": false, "error": "手机没连上"}
	var m map[string]interface{}
	if p, ok := s.livePhone(); ok {
		if got, err := s.lanGet(p, "/ping", 4*time.Second); err == nil {
			m = got
		}
	}
	if m == nil {
		// 内网直连不通就走中转
		if id := s.phoneRelayID(); id != "" {
			if got, ok := s.callRemote(map[string]interface{}{"action": "gwPing", "to": id}, 12*time.Second); ok {
				if info, ok2 := got["info"].(map[string]interface{}); ok2 {
					m = info
				}
			}
		}
	}
	if m != nil {
		out = map[string]interface{}{
			"ok":           true,
			"name":         str(m["name"]),
			"ip":           str(m["ip"]),
			"addr":         str(m["addr"]),
			"battery":      m["battery"],
			"charging":     m["charging"],
			"storageTotal": m["storageTotal"],
			"storageFree":  m["storageFree"],
			"model":        str(m["model"]),
		}
		s.phInfoMu.Lock()
		s.phInfo = out
		s.phInfoAt = nowMs()
		s.phInfoMu.Unlock()
	}
	writeJSON(w, 200, out)
}

// handleAmooUsage Amoo 的 token 用量（输入 / 输出 / 缓存），15 秒缓存
func (s *Server) handleAmooUsage(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	s.phInfoMu.Lock()
	if s.usageCache != nil && nowMs()-s.usageAt < 15000 {
		cached := s.usageCache
		s.phInfoMu.Unlock()
		writeJSON(w, 200, cached)
		return
	}
	s.phInfoMu.Unlock()
	out := map[string]interface{}{"ok": false, "error": "手机没连上"}
	var m map[string]interface{}
	if p, ok := s.livePhone(); ok {
		if got, err := s.lanGet(p, "/amoo-usage?limit=40", 8*time.Second); err == nil {
			m = got
		}
	}
	if m == nil {
		if id := s.phoneRelayID(); id != "" {
			if got, ok := s.callRemote(map[string]interface{}{"action": "gwUsage", "to": id, "limit": 40}, 20*time.Second); ok {
				if u, ok2 := got["usage"].(map[string]interface{}); ok2 {
					m = u
				}
			}
		}
	}
	if m != nil {
		out = m
		s.phInfoMu.Lock()
		s.usageCache = m
		s.usageAt = nowMs()
		s.phInfoMu.Unlock()
	}
	writeJSON(w, 200, out)
}

/* ---------------- 传输层 v1：按 hash 取原图 / 文件 ---------------- */

func mimeOfName(name string) string {
	ext := ""
	if i := strings.LastIndex(name, "."); i >= 0 {
		ext = strings.ToLower(name[i:])
	}
	switch ext {
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".png":
		return "image/png"
	case ".gif":
		return "image/gif"
	case ".webp":
		return "image/webp"
	case ".pdf":
		return "application/pdf"
	case ".txt", ".md":
		return "text/plain; charset=utf-8"
	case ".mp4":
		return "video/mp4"
	case ".mp3":
		return "audio/mpeg"
	}
	if t := mime.TypeByExtension(ext); t != "" {
		return t
	}
	return "application/octet-stream"
}

// handleLink2Media 取一份原图/原文件。
// 电脑本地有就直接给；没有就当场向手机要，要到了落本地再给。
func (s *Server) handleLink2Media(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	q := r.URL.Query()
	kind := q.Get("kind")
	hash := q.Get("hash")
	name := q.Get("name")
	if kind == "" {
		kind = FFile
	}
	if hash == "" {
		http.Error(w, "缺少 hash", 400)
		return
	}
	lm := linkMedia()
	if data, err := lm.Read(kind, hash, name); err == nil && len(data) > 0 {
		w.Header().Set("Content-Type", mimeOfName(name))
		w.Header().Set("Cache-Control", "private, max-age=86400")
		_, _ = w.Write(data)
		return
	}
	// 本地还没有：先内网直连要一份，不行再走中转（外网）
	data, err := s.fetchMediaFromPhone(kind, hash, name, 15*time.Second)
	if err != nil || len(data) == 0 {
		data = s.pullMediaViaRelay(kind, hash, name)
	}
	if len(data) == 0 {
		http.Error(w, "not-ready", http.StatusNotFound)
		return
	}
	if _, err := lm.Save(kind, hash, name, data); err != nil {
		http.Error(w, "保存失败", 500)
		return
	}
	w.Header().Set("Content-Type", mimeOfName(name))
	w.Header().Set("Cache-Control", "private, max-age=86400")
	_, _ = w.Write(data)
}

// fetchMediaFromPhone 内网直连手机取原图/原文件。
// 手机不在线或超时就返回错误，界面会提示稍后再点。
// 走 HTTP 而不是消息通道：大文件不该挤在实时帧里。
func (s *Server) fetchMediaFromPhone(kind, hash, name string, timeout time.Duration) ([]byte, error) {
	p, ok := s.pickPhone()
	if !ok || p.IP == "" {
		return nil, fmt.Errorf("手机不在线")
	}
	q := url.Values{}
	q.Set("kind", kind)
	q.Set("hash", hash)
	q.Set("name", name)
	u := "http://" + net.JoinHostPort(p.IP, strconv.Itoa(p.Port)) + "/l2-media?" + q.Encode()
	client := &http.Client{Timeout: timeout}
	resp, err := client.Get(u)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("手机返回 %d", resp.StatusCode)
	}
	if resp.ContentLength > 64*1024*1024 {
		return nil, fmt.Errorf("文件太大")
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64*1024*1024))
}
