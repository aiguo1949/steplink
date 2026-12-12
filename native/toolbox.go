package main

// 工具箱：文件管理、空间分析、重复文件、剪贴板历史、会话导出。
// 全部复用 Agent 的目录边界与越权校验，保证和「电脑操作」同一套安全规则。

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// ToolEntry 目录里的一项
type ToolEntry struct {
	Name    string `json:"name"`
	Path    string `json:"path"`
	IsDir   bool   `json:"isDir"`
	Size    int64  `json:"size"`
	ModTime int64  `json:"mtime"`
}

// fsRoots 返回可浏览的根目录（别名 + 绝对路径）
func (s *Server) fsRoots() []map[string]interface{} {
	out := []map[string]interface{}{}
	seen := map[string]bool{}
	for _, r := range s.agent.roots() {
		if seen[r.path] {
			continue
		}
		seen[r.path] = true
		label := r.names[0]
		out = append(out, map[string]interface{}{"name": label, "path": r.path})
	}
	return out
}

// displayPath 把绝对路径换回「桌面/xxx」这种好读的形式
func (a *Agent) displayPath(p string) string {
	for _, r := range a.roots() {
		cr := filepath.Clean(r.path)
		cp := filepath.Clean(p)
		if cp == cr {
			return r.names[0]
		}
		if strings.HasPrefix(cp, cr+string(os.PathSeparator)) {
			rel := strings.TrimPrefix(cp, cr+string(os.PathSeparator))
			return filepath.ToSlash(filepath.Join(r.names[0], rel))
		}
	}
	return p
}

// resolveUserPath 把「桌面/某目录」或绝对路径解析成受控的绝对路径
func (a *Agent) resolveUserPath(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" || s == "/" {
		return a.home, nil
	}
	if u, err := url.PathUnescape(s); err == nil {
		s = u
	}
	p, err := a.resolve(s)
	if err != nil {
		return "", err
	}
	p = filepath.Clean(p)
	if err := a.guard(p); err != nil {
		return "", err
	}
	return p, nil
}

func (s *Server) handleFsList(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	raw := r.URL.Query().Get("path")
	target, err := s.agent.resolveUserPath(raw)
	if err != nil {
		writeJSON(w, 403, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	fi, err := os.Stat(target)
	if err != nil {
		writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "找不到这个位置"})
		return
	}
	if !fi.IsDir() {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "这是个文件，不是目录"})
		return
	}
	ents, err := os.ReadDir(target)
	if err != nil {
		writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "读取失败：" + err.Error()})
		return
	}
	list := make([]ToolEntry, 0, len(ents))
	for _, e := range ents {
		info, err := e.Info()
		if err != nil || info == nil {
			continue
		}
		abs := filepath.Join(target, e.Name())
		list = append(list, ToolEntry{
			Name:    e.Name(),
			Path:    s.agent.displayPath(abs),
			IsDir:   e.IsDir(),
			Size:    info.Size(),
			ModTime: info.ModTime().UnixNano() / 1e6,
		})
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].IsDir != list[j].IsDir {
			return list[i].IsDir
		}
		return strings.ToLower(list[i].Name) < strings.ToLower(list[j].Name)
	})

	parent := ""
	if dp := s.agent.displayPath(target); dp != "" && !strings.Contains(dp, string(os.PathSeparator)) && !filepath.IsAbs(dp) {
		parent = "" // 已经在根上
	} else if filepath.Clean(target) != filepath.Clean(s.agent.home) {
		parent = s.agent.displayPath(filepath.Dir(target))
	}

	writeJSON(w, 200, map[string]interface{}{
		"ok":      true,
		"path":    s.agent.displayPath(target),
		"entries": list,
		"parent":  parent,
		"roots":   s.fsRoots(),
	})
}

func (s *Server) handleFsDownload(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	target, err := s.agent.resolveUserPath(r.URL.Query().Get("path"))
	if err != nil {
		http.Error(w, err.Error(), http.StatusForbidden)
		return
	}
	fi, err := os.Stat(target)
	if err != nil || fi.IsDir() {
		http.Error(w, "找不到这个文件", http.StatusNotFound)
		return
	}
	f, err := os.Open(target)
	if err != nil {
		http.Error(w, "打不开："+err.Error(), http.StatusInternalServerError)
		return
	}
	defer f.Close()
	if r.URL.Query().Get("inline") != "" {
		// inline=1：给界面上直接显示用（缩略图/查看原图），图片按真实类型返回、不当附件下载
		w.Header().Set("Content-Type", inlineMime(target))
		w.Header().Set("Content-Disposition", "inline")
		w.Header().Set("Cache-Control", "max-age=60")
	} else {
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Content-Disposition", "attachment; filename*=UTF-8''"+url.PathEscape(filepath.Base(target)))
	}
	http.ServeContent(w, r, filepath.Base(target), fi.ModTime(), f)
}

func (s *Server) handleFsUpload(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	dir, err := s.agent.resolveUserPath(r.URL.Query().Get("path"))
	if err != nil {
		writeJSON(w, 403, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	if fi, e := os.Stat(dir); e != nil || !fi.IsDir() {
		// 目标目录不存在就建出来（如「图片」「下载」），省得附件上传失败
		if e := os.MkdirAll(dir, 0o755); e != nil {
			writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "目标目录不存在且无法创建"})
			return
		}
	}
	name := r.URL.Query().Get("name")
	if name == "" {
		name = r.Header.Get("X-Filename")
	}
	if name == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少文件名"})
		return
	}
	name = filepath.Base(name)
	if strings.Contains(name, "..") || name == "." || name == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "文件名不合法"})
		return
	}
	dst := filepath.Join(dir, name)
	if err := s.agent.guard(dst); err != nil {
		writeJSON(w, 403, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	f, err := os.Create(dst)
	if err != nil {
		writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "写入失败：" + err.Error()})
		return
	}
	defer f.Close()
	n, err := io.Copy(f, io.LimitReader(r.Body, 2*1024*1024*1024))
	if err != nil {
		writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "传输中断：" + err.Error()})
		return
	}
	s.agent.record("upload", dst, "ok")
	writeJSON(w, 200, map[string]interface{}{"ok": true, "path": s.agent.displayPath(dst), "size": n})
}

type fsOpReq struct {
	Path    string `json:"path"`
	To      string `json:"to"`
	Confirm bool   `json:"confirm"`
}

func (s *Server) handleFsOp(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	op := strings.TrimPrefix(r.URL.Path, "/api/fs/")
	var req fsOpReq
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	target, err := s.agent.resolveUserPath(req.Path)
	if err != nil {
		writeJSON(w, 403, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}

	switch op {
	case "mkdir":
		if fi, e := os.Stat(target); e == nil && fi.IsDir() {
			writeJSON(w, 200, map[string]interface{}{"ok": true, "path": s.agent.displayPath(target), "note": "目录已存在"})
			return
		}
		if err := os.MkdirAll(target, 0o755); err != nil {
			writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "创建失败：" + err.Error()})
			return
		}
		s.agent.record("mkdir", target, "ok")
		writeJSON(w, 200, map[string]interface{}{"ok": true, "path": s.agent.displayPath(target)})

	case "rename":
		to := strings.TrimSpace(req.To)
		if to == "" || strings.Contains(to, "..") {
			writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "新名字不合法"})
			return
		}
		dst := filepath.Join(filepath.Dir(target), filepath.Base(to))
		if err := s.agent.guard(dst); err != nil {
			writeJSON(w, 403, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		if err := os.Rename(target, dst); err != nil {
			writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "重命名失败：" + err.Error()})
			return
		}
		s.agent.record("rename", target+" -> "+dst, "ok")
		writeJSON(w, 200, map[string]interface{}{"ok": true, "path": s.agent.displayPath(dst)})

	case "delete":
		for _, root := range s.agent.allowedRoots() {
			if filepath.Clean(target) == filepath.Clean(root) {
				writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "这是目录本身，不能删"})
				return
			}
		}
		if _, err := os.Stat(target); err != nil {
			writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "找不到这个文件或目录"})
			return
		}
		if !req.Confirm {
			writeJSON(w, 200, map[string]interface{}{
				"ok":          true,
				"needConfirm": true,
				"path":        s.agent.displayPath(target),
				"message":     "确认删除？再发一次并把 confirm 设为 true",
			})
			return
		}
		if err := os.RemoveAll(target); err != nil {
			writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "删除失败：" + err.Error()})
			return
		}
		s.agent.record("rm", target, "ok")
		writeJSON(w, 200, map[string]interface{}{"ok": true, "path": s.agent.displayPath(target)})

	default:
		writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "未知操作：" + op})
	}
}

/* ---------------- 空间分析 ---------------- */

type spaceItem struct {
	Path string `json:"path"`
	Size int64  `json:"size"`
}

func (s *Server) handleSpace(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	stat := s.agent.SpaceReport()
	writeJSON(w, 200, stat)
}

// SpaceReport 各目录占用 + 最大文件
func (a *Agent) SpaceReport() map[string]interface{} {
	type bucket struct {
		name  string
		path  string
		size  int64
		files int
	}
	buckets := []*bucket{}
	largest := []spaceItem{}
	const maxFiles = 60000
	scanned := 0

	for _, root := range a.roots() {
		if root.names[0] == "主目录" {
			continue // 主目录包含其余目录，单独扫会重复计数
		}
		b := &bucket{name: root.names[0], path: root.path}
		filepath.Walk(root.path, func(p string, info os.FileInfo, err error) error {
			if err != nil || info == nil {
				return nil
			}
			if info.IsDir() {
				return nil
			}
			scanned++
			if scanned > maxFiles {
				return filepath.SkipDir
			}
			b.size += info.Size()
			b.files++
			largest = append(largest, spaceItem{Path: a.displayPath(p), Size: info.Size()})
			return nil
		})
		buckets = append(buckets, b)
	}

	sort.Slice(largest, func(i, j int) bool { return largest[i].Size > largest[j].Size })
	if len(largest) > 20 {
		largest = largest[:20]
	}
	out := make([]map[string]interface{}, 0, len(buckets))
	var total int64
	for _, b := range buckets {
		total += b.size
		out = append(out, map[string]interface{}{
			"name":  b.name,
			"path":  b.path,
			"size":  b.size,
			"files": b.files,
		})
	}
	return map[string]interface{}{
		"ok":          true,
		"total":       total,
		"dirs":        out,
		"largest":     largest,
		"scanned":     scanned,
		"truncated":   scanned >= maxFiles,
		"generatedAt": nowMs(),
	}
}

/* ---------------- 重复文件 ---------------- */

func (s *Server) handleDupes(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	writeJSON(w, 200, s.agent.FindDuplicates())
}

// FindDuplicates 按内容哈希找重复文件，给出可释放空间
func (a *Agent) FindDuplicates() map[string]interface{} {
	const minSize = 256
	const maxHashBytes = 300 * 1024 * 1024

	type cand struct {
		path string
		size int64
	}
	bySize := map[int64][]cand{}
	scanned := 0

	for _, root := range a.roots() {
		if root.names[0] == "主目录" {
			continue
		}
		filepath.Walk(root.path, func(p string, info os.FileInfo, err error) error {
			if err != nil || info == nil || info.IsDir() {
				return nil
			}
			scanned++
			if scanned > 40000 {
				return filepath.SkipDir
			}
			if info.Size() < minSize {
				return nil
			}
			bySize[info.Size()] = append(bySize[info.Size()], cand{p, info.Size()})
			return nil
		})
	}

	groups := []map[string]interface{}{}
	var wasted int64
	var hashed int64

	for size, list := range bySize {
		if len(list) < 2 || hashed+size*int64(len(list)) > maxHashBytes {
			continue
		}
		byHash := map[string][]string{}
		for _, c := range list {
			h, err := hashFile(c.path)
			if err != nil {
				continue
			}
			hashed += size
			byHash[h] = append(byHash[h], a.displayPath(c.path))
		}
		for h, paths := range byHash {
			if len(paths) < 2 {
				continue
			}
			groups = append(groups, map[string]interface{}{
				"hash":  h[:16],
				"size":  size,
				"count": len(paths),
				"files": paths,
			})
			wasted += size * int64(len(paths)-1)
		}
	}

	sort.Slice(groups, func(i, j int) bool {
		return groups[i]["size"].(int64)*int64(groups[i]["count"].(int)) >
			groups[j]["size"].(int64)*int64(groups[j]["count"].(int))
	})
	return map[string]interface{}{
		"ok":      true,
		"groups":  groups,
		"wasted":  wasted,
		"scanned": scanned,
	}
}

func hashFile(p string) (string, error) {
	f, err := os.Open(p)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

/* ---------------- 剪贴板历史 ---------------- */

func (s *Server) handleClip(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	q := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("q")))
	room := s.hub.Room(s.cfg.Room)
	hist := room.History(300)
	out := []map[string]interface{}{}
	for i := len(hist) - 1; i >= 0; i-- {
		m := hist[i]
		if str(m["kind"]) != "clip" {
			continue
		}
		body := str(m["body"])
		if q != "" && !strings.Contains(strings.ToLower(body), q) {
			continue
		}
		from := ""
		if f, ok := m["from"].(map[string]interface{}); ok {
			from = str(f["name"])
		}
		out = append(out, map[string]interface{}{
			"ts":   m["ts"],
			"body": body,
			"from": from,
		})
		if len(out) >= 100 {
			break
		}
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "items": out})
}

/* ---------------- 会话导出 ---------------- */

func (s *Server) handleExport(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	peer := r.URL.Query().Get("peer")
	room := s.hub.Room(s.cfg.Room)
	hist := room.History(300)

	var b strings.Builder
	b.WriteString("# StepLink 会话记录\n\n")
	fmt.Fprintf(&b, "- 房间：%s\n- 导出时间：%s\n", room.Code, time.Now().Format("2006-01-02 15:04:05"))
	if peer != "" {
		fmt.Fprintf(&b, "- 对象：%s\n", peer)
	}
	b.WriteString("\n---\n\n")
	count := 0
	for _, m := range hist {
		typ := str(m["t"])
		if typ != "msg" && typ != "file" {
			continue
		}
		from := ""
		if f, ok := m["from"].(map[string]interface{}); ok {
			from = str(f["name"])
		}
		if peer != "" && from != peer && from != "Amoo" {
			continue
		}
		ts := int64(0)
		if v, ok := m["ts"].(float64); ok {
			ts = int64(v)
		}
		when := time.Unix(0, ts*int64(time.Millisecond)).Format("2006-01-02 15:04:05")
		kind := str(m["kind"])
		switch {
		case typ == "file":
			fmt.Fprintf(&b, "- **%s** `%s` 文件：%s\n", when, from, str(m["name"]))
		case kind == "notice":
			fmt.Fprintf(&b, "- **%s** `%s` [%s] %s\n", when, from, str(m["app"]), str(m["body"]))
		case kind == "agent":
			fmt.Fprintf(&b, "- **%s** `%s` 执行结果：\n\n```\n%s\n```\n", when, from, str(m["body"]))
		default:
			fmt.Fprintf(&b, "- **%s** `%s` %s\n", when, from, str(m["body"]))
		}
		count++
	}
	if count == 0 {
		b.WriteString("（这段时间没有可导出的记录）\n")
	}
	w.Header().Set("Content-Type", "text/markdown; charset=utf-8")
	w.Header().Set("Content-Disposition", "attachment; filename=steplink-"+time.Now().Format("20060102-150405")+".md")
	w.Write([]byte(b.String()))
}

// checkToken 统一鉴权
func (s *Server) checkToken(w http.ResponseWriter, r *http.Request) bool {
	if s.cfg.Token == "" {
		return true
	}
	// 本机界面就是控制台，加密码是给别的设备连过来用的，不能把自己锁在外面
	if isLocalRequest(r) {
		return true
	}
	tk := r.Header.Get("X-Token")
	if tk == "" {
		tk = r.URL.Query().Get("token")
	}
	if tk != s.cfg.Token {
		writeJSON(w, 401, map[string]interface{}{"ok": false, "error": "配对密钥不对"})
		return false
	}
	return true
}

// localOnly 只放行本机请求。
// 装软件、替换 exe、删缓存、往手机写文件这类操作，别的设备没理由需要调；
// 以前这些接口一行校验都没有，同网段谁都能打，加密码形同虚设。
func (s *Server) localOnly(w http.ResponseWriter, r *http.Request) bool {
	if isLocalRequest(r) {
		return true
	}
	writeJSON(w, 403, map[string]interface{}{"ok": false, "error": "这个操作只能在本机进行"})
	return false
}

// inlineMime 按扩展名给个能直接在界面里显示的 MIME
func inlineMime(p string) string {
	switch strings.ToLower(filepath.Ext(p)) {
	case ".png":
		return "image/png"
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".gif":
		return "image/gif"
	case ".webp":
		return "image/webp"
	case ".bmp":
		return "image/bmp"
	case ".svg":
		return "image/svg+xml"
	case ".mp4":
		return "video/mp4"
	case ".txt", ".md", ".log", ".json":
		return "text/plain; charset=utf-8"
	}
	return "application/octet-stream"
}
