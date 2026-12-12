package main

// 极简 WebSocket（RFC6455）：服务端握手 + 帧读写 + 客户端连接。
// 只用标准库，保证编译出的 exe 不依赖任何运行时。

import (
	"bufio"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

const (
	opContinuation = 0x0
	opText         = 0x1
	opBinary       = 0x2
	opClose        = 0x8
	opPing         = 0x9
	opPong         = 0xA
)

// WS 一条 WebSocket 连接
type WS struct {
	conn     net.Conn
	br       *bufio.Reader
	isClient bool
	wmu      sync.Mutex
	closed   int32

	OnText  func(string)
	OnClose func()

	lastSeen int64 // 原子更新，纳秒
}

func nowNano() int64 { return time.Now().UnixNano() }

// Touch 刷新活跃时间
func (w *WS) Touch() { atomic.StoreInt64(&w.lastSeen, nowNano()) }

// Idle 距上次活动的时长
func (w *WS) Idle() time.Duration {
	return time.Duration(nowNano() - atomic.LoadInt64(&w.lastSeen))
}

// IsClosed 是否已关闭
func (w *WS) IsClosed() bool { return atomic.LoadInt32(&w.closed) == 1 }

func (w *WS) writeFrame(opcode byte, payload []byte, mask bool) error {
	if w.IsClosed() {
		return errors.New("closed")
	}
	header := make([]byte, 0, 14)
	b0 := byte(0x80 | opcode)
	var b1 byte
	n := len(payload)
	switch {
	case n < 126:
		b1 = byte(n)
		header = append(header, b0, b1)
	case n < 65536:
		b1 = 126
		header = append(header, b0, b1, byte(n>>8), byte(n))
	default:
		b1 = 127
		header = append(header, b0, b1)
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(n))
		header = append(header, ext[:]...)
	}

	var body []byte
	if mask {
		header[1] |= 0x80
		key := make([]byte, 4)
		if _, err := io.ReadFull(rand.Reader, key); err != nil {
			return err
		}
		body = make([]byte, n)
		for i := 0; i < n; i++ {
			body[i] = payload[i] ^ key[i%4]
		}
		header = append(header, key...)
	} else {
		body = payload
	}

	w.wmu.Lock()
	defer w.wmu.Unlock()
	if _, err := w.conn.Write(header); err != nil {
		return err
	}
	if n > 0 {
		if _, err := w.conn.Write(body); err != nil {
			return err
		}
	}
	return nil
}

// SendText 发送文本帧
func (w *WS) SendText(s string) error {
	err := w.writeFrame(opText, []byte(s), w.isClient)
	if err == nil {
		w.Touch()
	}
	return err
}

// Ping 心跳
func (w *WS) Ping() error { return w.writeFrame(opPing, nil, w.isClient) }

// Close 关闭连接
func (w *WS) Close() {
	if !atomic.CompareAndSwapInt32(&w.closed, 0, 1) {
		return
	}
	_ = w.writeFrame(opClose, nil, w.isClient)
	_ = w.conn.Close()
	if w.OnClose != nil {
		w.OnClose()
	}
}

func (w *WS) readLoop() {
	defer func() {
		if r := recover(); r != nil {
			// 忽略解析异常，直接走关闭流程
		}
		w.Close()
	}()
	w.Touch()
	var fragOp byte
	var frag []byte
	inFrag := false

	for {
		fin, opcode, payload, err := w.readFrame()
		if err != nil {
			return
		}
		w.Touch()
		switch opcode {
		case opClose:
			return
		case opPing:
			_ = w.writeFrame(opPong, payload, w.isClient)
			continue
		case opPong:
			continue
		case opContinuation:
			if !inFrag {
				continue
			}
			frag = append(frag, payload...)
			if len(frag) > 8*1024*1024 {
				return
			}
			if !fin {
				continue
			}
			payload = frag
			opcode = fragOp
			inFrag = false
			frag = nil
		default:
			if !fin {
				inFrag = true
				fragOp = opcode
				frag = append(frag[:0], payload...)
				continue
			}
		}
		if opcode == opText && w.OnText != nil {
			w.OnText(string(payload))
		}
	}
}

func (w *WS) readFrame() (fin bool, opcode byte, payload []byte, err error) {
	h := make([]byte, 2)
	if _, err = io.ReadFull(w.br, h); err != nil {
		return
	}
	fin = h[0]&0x80 != 0
	opcode = h[0] & 0x0f
	masked := h[1]&0x80 != 0
	length := int64(h[1] & 0x7f)

	switch length {
	case 126:
		ext := make([]byte, 2)
		if _, err = io.ReadFull(w.br, ext); err != nil {
			return
		}
		length = int64(binary.BigEndian.Uint16(ext))
	case 127:
		ext := make([]byte, 8)
		if _, err = io.ReadFull(w.br, ext); err != nil {
			return
		}
		length = int64(binary.BigEndian.Uint64(ext))
	}
	if length < 0 || length > 8*1024*1024 {
		err = errors.New("frame too large")
		return
	}

	var key []byte
	if masked {
		key = make([]byte, 4)
		if _, err = io.ReadFull(w.br, key); err != nil {
			return
		}
	}
	payload = make([]byte, length)
	if length > 0 {
		if _, err = io.ReadFull(w.br, payload); err != nil {
			return
		}
	}
	if masked {
		for i := int64(0); i < length; i++ {
			payload[i] ^= key[i%4]
		}
	}
	return
}

// Upgrade 把普通 HTTP 请求升级成 WebSocket
func Upgrade(w http.ResponseWriter, r *http.Request) (*WS, error) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		http.Error(w, "expected websocket", http.StatusBadRequest)
		return nil, errors.New("not websocket")
	}
	key := r.Header.Get("Sec-WebSocket-Key")
	if key == "" {
		http.Error(w, "missing key", http.StatusBadRequest)
		return nil, errors.New("missing key")
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "no hijack", http.StatusInternalServerError)
		return nil, errors.New("no hijacker")
	}
	conn, brw, err := hj.Hijack()
	if err != nil {
		return nil, err
	}
	sum := sha1.Sum([]byte(key + wsGUID))
	accept := base64.StdEncoding.EncodeToString(sum[:])
	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
	if _, err := conn.Write([]byte(resp)); err != nil {
		_ = conn.Close()
		return nil, err
	}
	ws := &WS{conn: conn, br: brw.Reader, isClient: false}
	ws.Touch()
	go ws.readLoop()
	return ws, nil
}

// Dial 作为客户端连接 WebSocket（支持 ws / wss）
func Dial(rawURL string, timeout time.Duration) (*WS, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	host := u.Host
	if !strings.Contains(host, ":") {
		if u.Scheme == "wss" {
			host += ":443"
		} else {
			host += ":80"
		}
	}
	path := u.RequestURI()
	var conn net.Conn
	if u.Scheme == "wss" {
		conn, err = tls.DialWithDialer(&net.Dialer{Timeout: timeout}, "tcp", host, &tls.Config{
			ServerName: u.Hostname(),
		})
	} else {
		conn, err = net.DialTimeout("tcp", host, timeout)
	}
	if err != nil {
		return nil, err
	}

	keyBytes := make([]byte, 16)
	_, _ = io.ReadFull(rand.Reader, keyBytes)
	key := base64.StdEncoding.EncodeToString(keyBytes)
	req := fmt.Sprintf("GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n",
		path, u.Host, key)
	if _, err := conn.Write([]byte(req)); err != nil {
		_ = conn.Close()
		return nil, err
	}

	br := bufio.NewReader(conn)
	resp, err := http.ReadResponse(br, nil)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	if resp.StatusCode != 101 {
		_ = conn.Close()
		return nil, fmt.Errorf("握手失败 HTTP %d", resp.StatusCode)
	}
	ws := &WS{conn: conn, br: br, isClient: true}
	ws.Touch()
	go ws.readLoop()
	return ws, nil
}
