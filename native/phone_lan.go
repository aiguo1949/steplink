package main

// 手机相关接口按职责拆成四个文件：
//   phone_lan.go    内网通道与设备发现
//   phone_amoo.go   Amoo 会话、消息、队列
//   phone_media.go  媒体、文件收发与缓存
//   phone_data.go   相册/短信/通话/联系人/通知/天气/日历等数据接口

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// safeName 把相册 id 之类的值转成可以当文件名的字符串
func safeName(s string) string {
	var b strings.Builder
	for _, r := range s {
		if (r >= '0' && r <= '9') || (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || r == '-' || r == '_' {
			b.WriteRune(r)
		}
	}
	if b.Len() == 0 {
		return "x"
	}
	return b.String()
}

// errPhoneAuth 手机端要密钥但两边对不上
var errPhoneAuth = errors.New("手机端的加密码和电脑端不一致")

// withToken 给手机接口地址补上 token 参数
func withToken(u, tk string) string {
	if tk == "" {
		return u
	}
	sep := "?"
	if strings.Contains(u, "?") {
		sep = "&"
	}
	return u + sep + "token=" + url.QueryEscape(tk)
}

// getPhoneJSON 取一次，返回内容、状态码
var errPhoneBusy = errors.New("phone busy")

func getPhoneJSON(u string, timeout time.Duration) (map[string]interface{}, int, error) {
	cli := &http.Client{Timeout: timeout}
	resp, err := cli.Get(u)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
	if err != nil {
		return nil, resp.StatusCode, err
	}
	var m map[string]interface{}
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, resp.StatusCode, err
	}
	// 手机上在途请求太多会快速返回 503：这不算故障，等一两秒就好
	if resp.StatusCode == 503 {
		return m, 503, errPhoneBusy
	}
	return m, resp.StatusCode, nil
}

// lanGet 直连手机取一个 JSON。
// 手机上设了加密码就必须带 token，否则一律 401 —— 这里先带，再退一步不带（手机没设密码的情况）。
func (s *Server) lanGet(p PhoneLAN, path string, timeout time.Duration) (map[string]interface{}, error) {
	if tk := strings.TrimSpace(s.cfg.Token); tk != "" {
		m, code, err := getPhoneJSON(withToken(p.base()+path, tk), timeout)
		if err == nil && code == 200 {
			return m, nil
		}
		if code == 401 {
			return nil, errPhoneAuth
		}
		if err != nil {
			return nil, err
		}
	}
	m, code, err := getPhoneJSON(p.base()+path, timeout)
	if err != nil {
		return nil, err
	}
	if code == 401 {
		return nil, errPhoneAuth
	}
	return m, nil
}

// lanPost 直连手机提交一个 JSON
func (s *Server) lanPost(p PhoneLAN, path string, body []byte, timeout time.Duration) (map[string]interface{}, error) {
	cli := &http.Client{Timeout: timeout}
	req, err := http.NewRequest(http.MethodPost, p.base()+path, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if tk := s.cfg.Token; tk != "" {
		req.URL.RawQuery = "token=" + url.QueryEscape(tk)
	}
	resp, err := cli.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if err != nil {
		return nil, err
	}
	var m map[string]interface{}
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, err
	}
	return m, nil
}

// lanRaw 直连手机取原始字节（图片、文件原样拿回来）
func (s *Server) lanRaw(p PhoneLAN, path string, timeout time.Duration) ([]byte, string, error) {
	cli := &http.Client{Timeout: timeout}
	u := p.base() + path
	if tk := s.cfg.Token; tk != "" {
		sep := "&"
		if !strings.Contains(u, "?") {
			sep = "?"
		}
		u += sep + "token=" + url.QueryEscape(tk)
	}
	resp, err := cli.Get(u)
	if err != nil {
		return nil, "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, "", fmt.Errorf("手机端返回 %d", resp.StatusCode)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 512<<20))
	if err != nil {
		return nil, "", err
	}
	ct := resp.Header.Get("Content-Type")
	if ct == "" {
		ct = "application/octet-stream"
	}
	return raw, ct, nil
}

func intOf(v interface{}) int {
	switch n := v.(type) {
	case float64:
		return int(n)
	case int:
		return n
	}
	return 0
}

// phoneGwHistory 读某个 Amoo 会话的对话记录（走手机本机的 Amoo 通道，不读界面）
// phoneSync 增量：只取比 since 新的消息
// phoneRelayID 手机在房间里的设备号，内网走不通时靠它走中转
func (s *Server) phoneRelayID() string {
	room := s.hub.Room(s.cfg.Room)
	if room == nil {
		return ""
	}
	for _, p := range room.Peers() {
		if str(p["role"]) == "mobile" {
			if id := str(p["id"]); id != "" {
				return id
			}
		}
	}
	return ""
}

// livePhone 找到广播里的手机，并且真的能连上（结果缓存 10 秒，别每次请求都探）
func (s *Server) livePhone() (PhoneLAN, bool) {
	p, ok := s.pickPhone()
	if !ok {
		s.lanMu.Lock()
		s.lanOK = false
		s.phoneErr = "没发现这台手机，确认在同一 Wi-Fi"
		s.lanMu.Unlock()
		return PhoneLAN{}, false
	}
	s.lanMu.Lock()
	fresh := nowMs()-s.lanAt < 10000
	okCached := s.lanOK
	s.lanMu.Unlock()
	if fresh && okCached {
		return p, true
	}
	_, err := s.lanGet(p, "/ping", 1500*time.Millisecond)
	if err != nil {
		// 有些手机应答慢，再给一次机会
		_, err = s.lanGet(p, "/ping", 2500*time.Millisecond)
	}
	good := err == nil
	s.lanMu.Lock()
	s.lanOK = good
	s.lanAt = nowMs()
	if good {
		s.phoneErr = ""
	} else if errors.Is(err, errPhoneAuth) {
		s.phoneErr = "加密码和手机端不一致"
	} else if errors.Is(err, errPhoneBusy) {
		s.phoneErr = "手机忙（请求太多），一两秒后自动恢复"
	} else if isConnRefused(err) {
		// 手机侧服务正在重启（压测里被系统回收后会自愈），这会很快就恢复
		s.phoneErr = "手机服务重启中，稍等 2 秒"
	} else {
		s.phoneErr = "能看到手机但连不上，检查是不是刚锁屏或换了网"
	}
	s.lanMu.Unlock()
	return p, good
}

// isConnRefused 判断是不是"端口上没人监听"（服务正在重启的典型特征）
func isConnRefused(err error) bool {
	if err == nil {
		return false
	}
	t := strings.ToLower(err.Error())
	return strings.Contains(t, "connection refused") ||
		strings.Contains(t, "actively refused") ||
		strings.Contains(t, "connectex") ||
		strings.Contains(t, "no route to host")
}

// pickPhone 在所有正在广播的手机里挨个试，返回第一台真的能连上的
func (s *Server) pickPhone() (PhoneLAN, bool) {
	p, ok := s.pickPhoneInner()
	if ok {
		saveLastPhone(p.IP, p.Port)
	}
	return p, ok
}

func (s *Server) pickPhoneInner() (PhoneLAN, bool) {
	best, ok := s.finder.Best(s.cfg.Room)
	if !ok {
		// 广播没收到（两个路由器 / 中继模式会把广播挡掉）：
		// 直接拿上次连通的地址试一下，通就继续用
		if saved, okS := loadLastPhone(); okS {
			if _, err := s.lanGet(saved, "/ping", 1500*time.Millisecond); err == nil {
				s.finder.put(saved)
				log.Printf("[内网发现] 按上次的地址连上了手机 %s:%d", saved.IP, saved.Port)
				return saved, true
			}
		}
		return PhoneLAN{}, false
	}
	if _, err := s.lanGet(best, "/ping", 1500*time.Millisecond); err == nil {
		return best, true
	}
	var lastErr error
	for _, c := range s.finder.List() {
		if c.IP == best.IP && c.Port == best.Port {
			continue
		}
		if s.cfg.Room != "" && c.Room != "" && !strings.EqualFold(c.Room, s.cfg.Room) {
			continue
		}
		if _, err := s.lanGet(c, "/ping", 1200*time.Millisecond); err == nil {
			return c, true
		} else {
			lastErr = err
		}
	}
	if lastErr != nil {
		return best, true // 交给后面的正式探测给出准确原因
	}
	return best, true
}

// phoneFailReason 最近一次连不上手机的原因，给界面提示用
func (s *Server) phoneFailReason() string {
	s.lanMu.Lock()
	defer s.lanMu.Unlock()
	if s.phoneErr == "" {
		return "手机不在同一个 Wi-Fi，读不到任务"
	}
	return s.phoneErr
}

func lastSegment(p string) string {
	for i := len(p) - 1; i >= 0; i-- {
		if p[i] == '/' || p[i] == '\\' {
			return p[i+1:]
		}
	}
	return p
}

// relayHTTP 把 ws:// 中转地址换成 http://
func (s *Server) relayHTTP() string {
	r := s.cfg.Relay
	if r == "" || s.cfg.Mode == "relay" {
		return ""
	}
	r = strings.TrimPrefix(r, "ws://")
	r = strings.TrimPrefix(r, "wss://")
	r = strings.TrimSuffix(r, "/ws")
	r = strings.TrimRight(r, "/")
	return "http://" + r
}
