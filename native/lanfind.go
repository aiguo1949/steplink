package main

// 局域网自动发现：手机端每 8 秒往 10.0.0.1:8688 广播一次自己的地址，
// 电脑端收到就知道「同一 Wi-Fi 下有一台手机」，于是优先走内网直连；
// 收不到（不在同一 Wi-Fi）就退回中转上报的数据。

import (
	"encoding/json"
	"log"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

// PhoneLAN 一台被发现的手机
type PhoneLAN struct {
	ID       string `json:"id"`
	IP       string `json:"ip"`
	Port     int    `json:"port"`
	Name     string `json:"name"`
	Room     string `json:"room"`
	LastSeen int64  `json:"lastSeen"`
}

func (p PhoneLAN) base() string {
	return "http://" + net.JoinHostPort(p.IP, strconv.Itoa(p.Port))
}

// PhoneFinder 局域网里发现的手机
type PhoneFinder struct {
	mu     sync.RWMutex
	phones map[string]PhoneLAN // key: ip:port
}

func newPhoneFinder() *PhoneFinder {
	return &PhoneFinder{phones: map[string]PhoneLAN{}}
}

// ---- 记住上次连上的手机：广播被路由器挡了也能直接连 ----

type savedPhone struct {
	IP   string `json:"ip"`
	Port int    `json:"port"`
	Ts   int64  `json:"ts"`
}

func lastPhoneFile() string {
	return filepath.Join(userConfigDir(), "phone-last.json")
}

// saveLastPhone 记下这次连通的地址，下次启动先用它试
func saveLastPhone(ip string, port int) {
	if ip == "" || port <= 0 {
		return
	}
	if fi, err := os.Stat(lastPhoneFile()); err == nil {
		if b, err2 := os.ReadFile(lastPhoneFile()); err2 == nil {
			var old savedPhone
			if json.Unmarshal(b, &old) == nil && old.IP == ip && old.Port == port && fi.ModTime().After(time.Now().Add(-10*time.Minute)) {
				return
			}
		}
	}
	_ = os.MkdirAll(userConfigDir(), 0o755)
	if b, err := json.Marshal(savedPhone{IP: ip, Port: port, Ts: nowMs()}); err == nil {
		_ = os.WriteFile(lastPhoneFile(), b, 0o644)
	}
}

// loadLastPhone 取出上次连通的地址
func loadLastPhone() (PhoneLAN, bool) {
	b, err := os.ReadFile(lastPhoneFile())
	if err != nil {
		return PhoneLAN{}, false
	}
	var sp savedPhone
	if json.Unmarshal(b, &sp) != nil || sp.IP == "" || sp.Port <= 0 {
		return PhoneLAN{}, false
	}
	return PhoneLAN{IP: sp.IP, Port: sp.Port, LastSeen: nowMs()}, true
}

func (f *PhoneFinder) put(p PhoneLAN) {
	key := p.IP + ":" + strconv.Itoa(p.Port)
	f.mu.Lock()
	_, existed := f.phones[key]
	f.phones[key] = p
	f.mu.Unlock()
	if !existed {
		log.Printf("[内网发现] 手机 %s 在 %s", p.Name, key)
	}
}

// List 所有还在广播的手机（60 秒内有心跳）
func (f *PhoneFinder) List() []PhoneLAN {
	f.mu.RLock()
	defer f.mu.RUnlock()
	now := nowMs()
	out := make([]PhoneLAN, 0, len(f.phones))
	for _, p := range f.phones {
		// 15 秒没心跳就当它不在了：手机切到 5G 后不会再广播，
	// 原来留 180 秒会让电脑端一直以为还走内网，派任务先白等一次内网超时
	if now-p.LastSeen < 15000 {
			out = append(out, p)
		}
	}
	return out
}

// Best 挑一台最近还在广播的手机
func (f *PhoneFinder) Best(room string) (PhoneLAN, bool) {
	var best PhoneLAN
	found := false
	for _, p := range f.List() {
		if room != "" && p.Room != "" && !strings.EqualFold(p.Room, room) {
			continue
		}
		if !found || p.LastSeen > best.LastSeen {
			best = p
			found = true
		}
	}
	return best, found
}

/* ---------------- 外网：手机主动上传的快照 ---------------- */

// PhoneSnapshot 手机在外网上传过来的数据快照
type PhoneSnapshot struct {
	Device   string                   `json:"device"`
	Updated  int64                    `json:"updated"`
	SMS      []map[string]interface{} `json:"sms"`
	Calls    []map[string]interface{} `json:"calls"`
	Media    []map[string]interface{} `json:"media"`
	Files    []map[string]interface{} `json:"files"`
	FileName string                   `json:"-"`
}

func (s *Server) saveSnapshot(body []byte) error {
	var snap PhoneSnapshot
	if err := json.Unmarshal(body, &snap); err != nil {
		return err
	}
	snap.Updated = nowMs()
	s.snapMu.Lock()
	s.snap = &snap
	if s.snaps == nil {
		s.snaps = map[string]*PhoneSnapshot{}
	}
	key := snap.Device
	if key == "" {
		key = "_unknown"
	}
	cp := snap
	s.snaps[key] = &cp
	s.snapMu.Unlock()
	return nil
}

// getSnapshotOf 取指定设备上传的快照；device 为空就取最近那一份
func (s *Server) getSnapshotOf(device string) *PhoneSnapshot {
	s.snapMu.RLock()
	defer s.snapMu.RUnlock()
	if device != "" {
		if sn, ok := s.snaps[device]; ok && sn != nil {
			cp := *sn
			return &cp
		}
		return nil
	}
	if s.snap == nil {
		return nil
	}
	cp := *s.snap
	return &cp
}

// snapshotDevices 有快照的设备清单（给界面挑设备用）
func (s *Server) snapshotDevices() []map[string]interface{} {
	s.snapMu.RLock()
	defer s.snapMu.RUnlock()
	out := []map[string]interface{}{}
	for k, v := range s.snaps {
		if v == nil || k == "_unknown" {
			continue
		}
		out = append(out, map[string]interface{}{"id": k, "updated": v.Updated})
	}
	return out
}

// pickPhoneFor 按设备挑内网地址：先认 id，再认名字
func (s *Server) pickPhoneFor(device string) (PhoneLAN, bool) {
	if device == "" {
		return s.pickPhone()
	}
	byName := PhoneLAN{}
	hasName := false
	for _, p := range s.finder.List() {
		if p.ID == device {
			if _, err := s.lanGet(p, "/ping", 1200*time.Millisecond); err == nil {
				return p, true
			}
		}
		if !hasName && p.Name == device {
			byName = p
			hasName = true
		}
	}
	if hasName {
		if _, err := s.lanGet(byName, "/ping", 1200*time.Millisecond); err == nil {
			return byName, true
		}
	}
	return PhoneLAN{}, false
}

func (s *Server) getSnapshot() *PhoneSnapshot {
	s.snapMu.RLock()
	defer s.snapMu.RUnlock()
	if s.snap == nil {
		return nil
	}
	cp := *s.snap
	return &cp
}

// phoneMode 当前该走哪条路：有内网手机就 lan，否则 wan
func (s *Server) phoneMode() (string, PhoneLAN) {
	if p, ok := s.finder.Best(s.cfg.Room); ok {
		return "lan", p
	}
	if s.getSnapshot() != nil {
		return "wan", PhoneLAN{}
	}
	return "none", PhoneLAN{}
}

var _ = time.Second

// learnPhoneAddr 中转把手机的内网地址带过来了：记下来，直接用它连，
// 手机就不用一直广播，电脑也不用一直扫网段
func (s *Server) learnPhoneAddr(list []map[string]interface{}) {
	// 已知的地址不再重复打日志：中转每隔几秒推一次设备表，否则控制台会被刷屏
	known := map[string]bool{}
	for _, p := range s.finder.List() {
		known[p.IP+":"+strconv.Itoa(p.Port)] = true
	}
	for _, p := range list {
		if str(p["role"]) != "mobile" {
			continue
		}
		lan := str(p["lan"])
		if lan == "" {
			continue
		}
		host, portStr, err := net.SplitHostPort(lan)
		if err != nil {
			continue
		}
		port, _ := strconv.Atoi(portStr)
		if host == "" || port <= 0 {
			continue
		}
		key := host + ":" + strconv.Itoa(port)
		s.finder.put(PhoneLAN{ID: str(p["id"]), IP: host, Port: port, Name: str(p["name"]), Room: s.cfg.Room, LastSeen: nowMs()})
		if known[key] {
			continue
		}
		known[key] = true
		cur, ok := loadLastPhone()
		if !ok || cur.IP != host || cur.Port != port {
			saveLastPhone(host, port)
		}
		log.Printf("[内网发现] %s 内网地址 %s", str(p["name"]), lan)
	}
}
