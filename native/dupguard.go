package main

// 去重与文本小工具
//
// 背景：桌面端同一句话偶尔会连发多帧（同一秒能到 6 帧），
// 每个帧都当一次新任务入队，任务列表就冒出一堆重复条目，
// 跟真实会话对不上。这里按「内容指纹 + 时间窗」做幂等，
// 只留第一帧，后面的直接丢掉。

import (
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

type dedupGuard struct {
	mu   sync.Mutex
	last map[string]int64 // 指纹 -> 上次放行时间(ms)
}

func newDedupGuard() *dedupGuard {
	return &dedupGuard{last: map[string]int64{}}
}

// seen 返回 true 表示窗口内已经放行过同样的指纹，本次应丢弃
func (d *dedupGuard) seen(key string, window time.Duration) bool {
	if d == nil || strings.TrimSpace(key) == "" || window <= 0 {
		return false
	}
	now := nowMs()
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.last == nil {
		d.last = map[string]int64{}
	}
	if at, ok := d.last[key]; ok && now-at < window.Milliseconds() {
		d.last[key] = now // 顺延，避免连发结束后又补一刀
		return true
	}
	d.last[key] = now
	// 顺手清理过期项，别让 map 一直涨
	if len(d.last) > 512 {
		cut := now - int64(10*time.Minute/time.Millisecond)
		for k, v := range d.last {
			if v < cut {
				delete(d.last, k)
			}
		}
	}
	return false
}

// clipRunes 按字符截断，别把中文切成半个字
func clipRunes(s string, n int) string {
	s = strings.TrimSpace(s)
	if n <= 0 || utf8.RuneCountInString(s) <= n {
		return s
	}
	r := []rune(s)
	return strings.TrimSpace(string(r[:n]))
}

// firstLine 取第一行，用来给没有标题的任务起个名字
func firstLine(s string) string {
	s = strings.TrimSpace(s)
	if i := strings.IndexAny(s, "\r\n"); i >= 0 {
		s = s[:i]
	}
	return strings.TrimSpace(s)
}
