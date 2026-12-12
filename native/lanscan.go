package main

// 局域网发现：同一网段里跑着电脑端(或手机端)的设备，房间号和加密码一致才互相可见。
// 协议（UDP 8688 广播）：
//   STEPLINK2|<ip>|<port>|<name>|<room>|<role>|<tokenHash>
// role: desktop / mobile / bridge

import (
	"encoding/json"
	"log"
	"net"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
)

// LanPeer 局域网里发现的一台设备
type LanPeer struct {
	ID       string `json:"id"`
	IP       string `json:"ip"`
	Port     int    `json:"port"`
	Name     string `json:"name"`
	Room     string `json:"room"`
	Role     string `json:"role"`
	SelfID   string `json:"selfId"` // 对方的设备 id，跨设备派任务要用它
	LastSeen int64  `json:"lastSeen"`
	Self     bool   `json:"self"`
	Kind     string `json:"kind"` // 电脑 / 手机
}

func (p LanPeer) key() string {
	return p.IP + ":" + strconv.Itoa(p.Port)
}

// base 内网直连用的地址
func (p LanPeer) base() string {
	return "http://" + net.JoinHostPort(p.IP, strconv.Itoa(p.Port))
}

// LanFinder 收发广播、维护局域网设备表
type LanFinder struct {
	mu       sync.RWMutex
	peers    map[string]LanPeer
	room     string
	token    string
	selfIP   string
	selfPt   int
	selfName string
	selfID   string
	conn     *net.UDPConn

	phones *PhoneFinder // 复用旧手机广播解析，兼容老版本采集端
}

func newLanFinder(room, token, name string, port int) *LanFinder {
	if name == "" {
		name = "电脑端"
	}
	return &LanFinder{peers: map[string]LanPeer{}, room: room, token: token, selfPt: port, selfName: name}
}

// start 广播发现已经关掉：这里只把手机发现器接进来。
// 设备地址改由「中转端下发」「上次连通的地址」「手动填写」三种方式得到，
// 不再每 5 秒往 10.0.0.1 发广播、也不再守着 8688 收广播。
func (f *LanFinder) start(phones *PhoneFinder) {
	f.phones = phones
	log.Printf("[局域网] 已关闭 UDP 广播发现（不再广播、不再监听 8688）")
}

// List 还在广播的设备（15 秒内）
func (f *LanFinder) List() []LanPeer {
	f.mu.RLock()
	defer f.mu.RUnlock()
	now := nowMs()
	out := make([]LanPeer, 0, len(f.peers))
	for _, p := range f.peers {
		if now-p.LastSeen < 15000 {
			out = append(out, p)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Self != out[j].Self {
			return out[i].Self
		}
		return out[i].Name < out[j].Name
	})
	return out
}

// setSelf 记住自己的地址，好把广播里的自己标出来
func (f *LanFinder) setSelf(ip string, port int) {
	f.mu.Lock()
	f.selfIP = ip
	f.selfPt = port
	f.mu.Unlock()
}

// setID 把自己设备 id 也广播出去，别人才能直接派任务过来
func (f *LanFinder) setID(id string) {
	f.mu.Lock()
	f.selfID = id
	f.mu.Unlock()
}

// BySelfID 按对方设备 id 找到局域网里的它（优先走内网直连）
func (f *LanFinder) BySelfID(id string) (LanPeer, bool) {
	if id == "" {
		return LanPeer{}, false
	}
	for _, p := range f.List() {
		if p.Self {
			continue
		}
		if p.SelfID == id || p.ID == id {
			return p, true
		}
	}
	return LanPeer{}, false
}

// handleLanPeers 给前端用
func (s *Server) handleLanPeers(w http.ResponseWriter, r *http.Request) {
	if !isLocalRequest(r) && !s.checkToken(w, r) {
		return
	}
	list := s.lan.List()
	// 老版采集端只发 STEPLINK1，也一并合并进来
	for _, ph := range s.finder.List() {
		if s.cfg.Room != "" && ph.Room != "" && !strings.EqualFold(ph.Room, s.cfg.Room) {
			continue
		}
		dup := false
		for _, p := range list {
			if p.IP == ph.IP && p.Port == ph.Port {
				dup = true
				break
			}
		}
		if dup {
			continue
		}
		list = append(list, LanPeer{
			ID: "phone:" + ph.IP, IP: ph.IP, Port: ph.Port, Name: ph.Name,
			Room: ph.Room, Role: "mobile", Kind: "手机", LastSeen: ph.LastSeen,
		})
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok":    true,
		"room":  s.cfg.Room,
		"token": s.cfg.Token != "",
		"peers": list,
	})
}

// localIP 本机在局域网里的地址
func localIP() string {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return ""
	}
	for _, a := range addrs {
		if ipn, ok := a.(*net.IPNet); ok && !ipn.IP.IsLoopback() {
			if v4 := ipn.IP.To4(); v4 != nil {
				return v4.String()
			}
		}
	}
	return ""
}


var _ = json.Marshal
