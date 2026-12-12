package main

// 中转端的通讯日志：只放在内存里，最多留 300 条，重启就清空。
// 记的是「谁连上来了、谁走了、谁给谁转了什么」，不记内容正文。

import (
	"net/http"
	"strconv"
	"sync"
	"time"
)

const relayLogMax = 300

type relayLogItem struct {
	Seq  int64  `json:"seq"`
	TS   int64  `json:"ts"`
	Kind string `json:"kind"` // online / offline / msg / task / file / warn
	Text string `json:"text"`
}

type relayLog struct {
	mu    sync.Mutex
	seq   int64
	items []relayLogItem
}

func newRelayLog() *relayLog { return &relayLog{} }

func (l *relayLog) add(kind, text string) {
	if l == nil {
		return
	}
	l.mu.Lock()
	l.seq++
	it := relayLogItem{Seq: l.seq, TS: time.Now().UnixMilli(), Kind: kind, Text: text}
	l.items = append(l.items, it)
	if len(l.items) > relayLogMax {
		l.items = l.items[len(l.items)-relayLogMax:]
	}
	l.mu.Unlock()
}

// since 之后的条目；since<=0 时给最后 100 条
func (l *relayLog) list(since int64) []relayLogItem {
	l.mu.Lock()
	defer l.mu.Unlock()
	if since <= 0 {
		start := len(l.items) - 100
		if start < 0 {
			start = 0
		}
		out := make([]relayLogItem, len(l.items)-start)
		copy(out, l.items[start:])
		return out
	}
	out := make([]relayLogItem, 0, 32)
	for _, it := range l.items {
		if it.Seq > since {
			out = append(out, it)
		}
	}
	return out
}

func (l *relayLog) lastSeq() int64 {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.seq
}

// handleRelayLog GET /api/relay/log?since=N
func (s *Server) handleRelayLog(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	since, _ := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
	writeJSON(w, 200, map[string]interface{}{
		"ok":    true,
		"items": s.rlog.list(since),
		"last":  s.rlog.lastSeq(),
	})
}
