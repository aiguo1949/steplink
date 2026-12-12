package main

// phone_wan.go 跨网远程操控
//
// 手机和电脑不在同一个 Wi-Fi 时，内网直连那套（8687）完全走不通，
// 只能借中转房间的长连接：控制指令是一条几百字节的 task 消息，
// 画面是手机把编码好的帧一条条推过来，这边再转给浏览器。
//
// 谁在等画面由 wanSubscribe/wanPush 管：没人看就直接丢帧，绝不堵住长连接。

import (
	"encoding/base64"
	"io"
	"net/http"
	"strconv"
	"sync"
	"sync/atomic"
	"time"
)

// wanFrame 手机推来的一帧：H=true 是 H.264 裸 NAL，false 是 JPEG
type wanFrame struct {
	H bool
	D []byte
}

var (
	wanMu   sync.Mutex
	wanSubs = map[string]map[int64]chan wanFrame{}
	wanSeq  int64
)

// wanSubscribe 登记一个等着看画面的窗口，返回取消函数
func (s *Server) wanSubscribe(key string, buf int) (int64, chan wanFrame, func()) {
	id := atomic.AddInt64(&wanSeq, 1)
	ch := make(chan wanFrame, buf)
	wanMu.Lock()
	m := wanSubs[key]
	if m == nil {
		m = map[int64]chan wanFrame{}
		wanSubs[key] = m
	}
	m[id] = ch
	wanMu.Unlock()
	return id, ch, func() {
		wanMu.Lock()
		if mm := wanSubs[key]; mm != nil {
			delete(mm, id)
			if len(mm) == 0 {
				delete(wanSubs, key)
			}
		}
		wanMu.Unlock()
	}
}

// wanPush 把手机推来的帧分发给所有在看的窗口
func (s *Server) wanPush(key string, f wanFrame) {
	wanMu.Lock()
	targets := make([]chan wanFrame, 0, len(wanSubs[key]))
	for _, ch := range wanSubs[key] {
		targets = append(targets, ch)
	}
	wanMu.Unlock()
	for _, ch := range targets {
		select {
		case ch <- f:
		default: // 窗口跟不上就丢这一帧，不能让发送端卡住
		}
	}
}

func (s *Server) wanWatching(key string) bool {
	wanMu.Lock()
	defer wanMu.Unlock()
	return len(wanSubs[key]) > 0
}

// wanKey 订阅用的键：必须和发给手机的 to 一致，手机推帧时原样带回来
func (s *Server) wanKey(device string) string {
	if k := s.resolveDeviceID(device); k != "" {
		return k
	}
	return device
}

// wanCtl 在中转通道上让手机做一件事
func (s *Server) wanCtl(device, op string, extra map[string]interface{}, timeout time.Duration) (map[string]interface{}, bool) {
	payload := map[string]interface{}{"action": "ctl", "op": op}
	if device != "" {
		payload["to"] = device
	}
	for k, v := range extra {
		payload[k] = v
	}
	return s.callRemote(payload, timeout)
}

// handleWanCastFrame 手机推上来的一帧（在 handleTaskRPC 里调用）
func (s *Server) handleWanCastFrame(m map[string]interface{}) {
	b64 := str(m["d"])
	if b64 == "" {
		return
	}
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(raw) == 0 {
		return
	}
	isH := false
	if b, ok := m["h"].(bool); ok {
		isH = b
	}
	s.wanPush(str(m["from"]), wanFrame{H: isH, D: raw})
}

// wanCastStream 跨网投屏：先等第一帧判断是 H.264 还是 JPEG，再把帧吐给浏览器
func (s *Server) wanCastStream(w http.ResponseWriter, r *http.Request, device string, wantH264 bool) {
	key := s.wanKey(device)
	if key == "" {
		http.Error(w, "no phone", 404)
		return
	}
	_, ch, cancel := s.wanSubscribe(key, 72)
	defer cancel()

	askFrames := func(on bool) {
		extra := map[string]interface{}{"on": on}
		_, _ = s.wanCtl(key, "castframes", extra, 6*time.Second)
	}
	// 手机可能还没开投屏，先请一次；然后再让它开始推帧
	_, _ = s.wanCtl(key, "caststart", nil, 6*time.Second)
	go askFrames(true)
	defer func() { go askFrames(false) }()

	var first wanFrame
	select {
	case first = <-ch:
	case <-time.After(10 * time.Second):
		http.Error(w, "cast unavailable", 502)
		return
	case <-r.Context().Done():
		return
	}

	if first.H {
		if !wantH264 {
			// 浏览器这边要 JPEG 的挂不上，让界面自己退回截图模式
			http.Error(w, "cast unavailable", 502)
			return
		}
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Steplink-Mode", "h264-wan")
		w.WriteHeader(200)
		flusher, _ := w.(http.Flusher)
		writeFrame := func(f wanFrame) bool {
			if _, err := w.Write(f.D); err != nil {
				return false
			}
			if flusher != nil {
				flusher.Flush()
			}
			return true
		}
		if !writeFrame(first) {
			return
		}
		for {
			select {
			case f := <-ch:
				if !f.H {
					continue
				}
				if !writeFrame(f) {
					return
				}
			case <-r.Context().Done():
				return
			}
		}
	}

	// 手机只能用 JPEG 推：按 multipart 给 img 用
	w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=slframe")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Steplink-Mode", "mjpeg-wan")
	w.WriteHeader(200)
	flusher, _ := w.(http.Flusher)
	writeJpg := func(f wanFrame) bool {
		if f.H {
			return true
		}
		if _, err := io.WriteString(w, "--slframe\r\nContent-Type: image/jpeg\r\nContent-Length: "+
			strconv.Itoa(len(f.D))+"\r\n\r\n"); err != nil {
			return false
		}
		if _, err := w.Write(f.D); err != nil {
			return false
		}
		if _, err := io.WriteString(w, "\r\n"); err != nil {
			return false
		}
		if flusher != nil {
			flusher.Flush()
		}
		return true
	}
	if !writeJpg(first) {
		return
	}
	for {
		select {
		case f := <-ch:
			if !writeJpg(f) {
				return
			}
		case <-r.Context().Done():
			return
		}
	}
}
