package main

// 缓存管理：两端的图片/文件缓存多大、按日期清掉、直接打开目录。
// 直接传输（收到就拉原图）之后，缓存会稳定增长，必须让人能自己看、自己清。

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"log"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// cacheRoots 电脑端要管的缓存目录：link2 的图片/文件、按手机路径拉回来的 media、缩略图
func (s *Server) cacheRoots() []string {
	var out []string
	if lm := linkMedia(); lm != nil {
		out = append(out, filepath.Join(lm.base, "images"), filepath.Join(lm.base, "files"))
	}
	out = append(out, s.mediaDir())
	if s.cfg.DataDir != "" {
		out = append(out, filepath.Join(s.cfg.DataDir, "thumbs"))
	}
	return out
}

type cacheFile struct {
	Path    string `json:"path"`
	Name    string `json:"name"`
	Kind    string `json:"kind"` // 图片 / 文件
	Size    int64  `json:"size"`
	ModTime int64  `json:"mtime"`
	Day     string `json:"day"` // 2026-11-13
}

func (s *Server) cacheFiles() []cacheFile {
	var out []cacheFile
	for _, root := range s.cacheRoots() {
		kind := "文件"
		if strings.HasSuffix(root, string(os.PathSeparator)+"images") || strings.HasSuffix(root, "thumbs") {
			kind = "图片"
		}
		_ = filepath.Walk(root, func(p string, fi os.FileInfo, err error) error {
			if err != nil || fi == nil || fi.IsDir() {
				return nil
			}
			if strings.HasSuffix(p, ".tmp") {
				return nil
			}
			out = append(out, cacheFile{
				Path: p, Name: fi.Name(), Kind: kind, Size: fi.Size(),
				ModTime: fi.ModTime().UnixMilli(),
				Day:     fi.ModTime().Format("2006-01-02"),
			})
			return nil
		})
	}
	return out
}

// GET /api/cache/info  缓存总览：总数、总大小、按天分组
func (s *Server) handleCacheInfo(w http.ResponseWriter, r *http.Request) {
	files := s.cacheFiles()
	var total int64
	byDay := map[string]*struct {
		Count int   `json:"count"`
		Size  int64 `json:"size"`
	}{}
	for _, f := range files {
		total += f.Size
		b := byDay[f.Day]
		if b == nil {
			b = &struct {
				Count int   `json:"count"`
				Size  int64 `json:"size"`
			}{}
			byDay[f.Day] = b
		}
		b.Count++
		b.Size += f.Size
	}
	days := make([]string, 0, len(byDay))
	for d := range byDay {
		days = append(days, d)
	}
	sort.Sort(sort.Reverse(sort.StringSlice(days)))
	dayRows := make([]map[string]interface{}, 0, len(days))
	for _, d := range days {
		dayRows = append(dayRows, map[string]interface{}{
			"day": d, "count": byDay[d].Count, "size": byDay[d].Size,
		})
	}
	roots := s.cacheRoots()
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "count": len(files), "size": total,
		"dirs": roots, "days": dayRows,
	})
}

// POST /api/cache/clean  {"before":"2026-11-10"} 或 {"dates":["2026-11-10",...]}
// before 表示「这天及更早的都清掉」；dates 表示只清这几天。
func (s *Server) handleCacheClean(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Before string   `json:"before"`
		Dates  []string `json:"dates"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	before := strings.TrimSpace(body.Before)
	only := map[string]bool{}
	for _, d := range body.Dates {
		if d = strings.TrimSpace(d); d != "" {
			only[d] = true
		}
	}
	if before == "" && len(only) == 0 {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "要指定日期：before 或 dates"})
		return
	}
	removed, freed := 0, int64(0)
	for _, f := range s.cacheFiles() {
		hit := false
		if before != "" && f.Day <= before {
			hit = true
		}
		if only[f.Day] {
			hit = true
		}
		if !hit {
			continue
		}
		if err := os.Remove(f.Path); err == nil {
			removed++
			freed += f.Size
		}
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "removed": removed, "freed": freed,
	})
}

// POST /api/cache/open  直接打开缓存目录（资源管理器），方便手动清
func (s *Server) handleCacheOpen(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	dir := s.mediaDir()
	if lm := linkMedia(); lm != nil {
		dir = filepath.Join(lm.base, "images")
	}
	_ = os.MkdirAll(dir, 0o755)
	err := exec.Command("explorer", dir).Start()
	if err != nil {
		// 非 Windows（本地调试）就报个明确的话，别静默失败
		writeJSON(w, 200, map[string]interface{}{
			"ok": false, "dir": dir, "error": "这台机器打不开文件管理器：" + err.Error(),
		})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "dir": dir})
}

// ---- 直接传输：收到带附件的消息就把原文件拉到本地 ----

var prefetchMu sync.Mutex
var prefetching = map[string]bool{}

// 同时最多拉 3 个附件：一次收到几十张图时不再一窝蜂抢带宽
var prefetchSlots = make(chan struct{}, 3)

// prefetchFiles 后台把手机上的原图/原文件拉到本地缓存。
// 用户要求「图片和文件都直接传输」，所以不再等点击才拉。
func (s *Server) prefetchFiles(files []interface{}) {
	for _, f := range files {
		o, ok := f.(map[string]interface{})
		if !ok {
			continue
		}
		kind := str(o["kind"])
		if kind == "" {
			kind = FFile
		}
		hash := str(o["hash"])
		name := str(o["name"])
		if hash == "" {
			continue
		}
		lm := linkMedia()
		if lm == nil || lm.Exists(kind, hash, name) {
			continue
		}
		id := kind + ":" + hash
		prefetchMu.Lock()
		if prefetching[id] {
			prefetchMu.Unlock()
			continue
		}
		prefetching[id] = true
		prefetchMu.Unlock()
		go func(kind, hash, name, id string) {
			defer func() {
				if r := recover(); r != nil {
					log.Printf("[附件预取] %s 出错：%v", id, r)
				}
			}()
			prefetchSlots <- struct{}{}
			defer func() {
				<-prefetchSlots
				prefetchMu.Lock()
				delete(prefetching, id)
				prefetchMu.Unlock()
			}()
			// 内网直连拿；拿不到（外网、手机不在同一局域网）就走中转分片拉
			data, err := s.fetchMediaFromPhone(kind, hash, name, 30*time.Second)
			if err != nil || len(data) == 0 {
				data = s.pullMediaViaRelay(kind, hash, name)
			}
			if len(data) == 0 {
				return
			}
			_, _ = linkMedia().Save(kind, hash, name, data)
		}(kind, hash, name, id)
	}
}

// pullMediaViaRelay 外网时经中转把手机上的原图/原文件分片拉回来。
// 手机不在线、中转没配就返回空，界面照旧可以点开再重试。
func (s *Server) pullMediaViaRelay(kind, hash, name string) []byte {
	id := s.phoneRelayID()
	if id == "" {
		return nil
	}
	var buf bytes.Buffer
	for i := 0; i < 20000; i++ {
		m, ok := s.callRemote(map[string]interface{}{
			"action": "gwMedia", "to": id, "kind": kind, "hash": hash, "name": name, "idx": i,
		}, 60*time.Second)
		if !ok {
			return nil
		}
		if v, _ := m["ok"].(bool); !v {
			return nil
		}
		d, _ := m["data"].(string)
		raw, err := base64.StdEncoding.DecodeString(d)
		if err != nil {
			return nil
		}
		buf.Write(raw)
		if done, _ := m["done"].(bool); done {
			break
		}
		if len(raw) == 0 {
			break
		}
	}
	if buf.Len() == 0 {
		return nil
	}
	return buf.Bytes()
}
