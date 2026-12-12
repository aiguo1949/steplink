package main

// 手机相关接口按职责拆成四个文件：
//   phone_lan.go    内网通道与设备发现
//   phone_amoo.go   Amoo 会话、消息、队列
//   phone_media.go  媒体、文件收发与缓存
//   phone_data.go   相册/短信/通话/联系人/通知/天气/日历等数据接口

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"io"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

func (s *Server) handlePhoneMedia(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	limit := r.URL.Query().Get("limit")
	if limit == "" {
		limit = "60"
	}
	off := r.URL.Query().Get("offset")
	if off == "" {
		off = "0"
	}
	s.phoneData(w, r, "/media?limit="+url.QueryEscape(limit)+"&offset="+url.QueryEscape(off),
		func(sn *PhoneSnapshot) []map[string]interface{} { return sn.Media }, "照片")
}
func (s *Server) handlePhoneThumb(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	p, ok := s.livePhone()
	if !ok {
		if p2, found := s.finder.Best(s.cfg.Room); found {
			p, ok = p2, true
		}
	}
	if !ok {
		http.Error(w, "手机不在同一个 Wi-Fi", 404)
		return
	}
	id := r.URL.Query().Get("id")
	// 缩略图落盘缓存，第二次打开相册直接本地给
	cacheDir := ""
	if s.cfg.DataDir != "" && id != "" {
		cacheDir = filepath.Join(s.cfg.DataDir, "thumbs")
		_ = os.MkdirAll(cacheDir, 0o755)
		cp := filepath.Join(cacheDir, safeName(id)+".jpg")
		if fi, err := os.Stat(cp); err == nil && fi.Size() > 0 {
			if b, err := os.ReadFile(cp); err == nil {
				w.Header().Set("Content-Type", "image/jpeg")
				w.Header().Set("Cache-Control", "max-age=3600")
				_, _ = w.Write(b)
				return
			}
		}
	}
	cli := &http.Client{Timeout: 20 * time.Second}
	u := p.base() + "/thumb?id=" + url.QueryEscape(id)
	if tk := s.cfg.Token; tk != "" {
		u += "&token=" + url.QueryEscape(tk)
	}
	resp, err := cli.Get(u)
	if err != nil {
		http.Error(w, "连不上手机", 502)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		http.Error(w, "手机端没给图", resp.StatusCode)
		return
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "max-age=3600")
	if cacheDir != "" {
		tmp := filepath.Join(cacheDir, safeName(id)+".tmp")
		f, ferr := os.Create(tmp)
		if ferr == nil {
			_, _ = io.Copy(io.MultiWriter(w, f), resp.Body)
			f.Close()
			_ = os.Rename(tmp, filepath.Join(cacheDir, safeName(id)+".jpg"))
			return
		}
	}
	_, _ = io.Copy(w, resp.Body)
}

// handlePhoneFile 转发文件下载
func (s *Server) handlePhoneFile(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	path := r.URL.Query().Get("path")
	if path == "" {
		http.Error(w, "缺少文件路径", 400)
		return
	}
	// 1) 内网直连：先走带 /ping 复核的通道，再用发现列表兜一次
	if p, ok := s.livePhone(); ok {
		if s.proxyPhoneFile(w, p, path) {
			return
		}
	}
	if p, ok := s.finder.Best(s.cfg.Room); ok {
		if s.proxyPhoneFile(w, p, path) {
			return
		}
	}
	// 2) 不在一个内网：从中转把原图拉回来，缓存一份再给界面
	if local, ok2 := s.phonePullFile(path); ok2 {
		serveLocalFile(w, local)
		return
	}
	if local := s.mediaCachePath(path); local != "" {
		serveLocalFile(w, local)
		return
	}
	http.Error(w, "拿不到这个文件", 404)
}

// proxyPhoneFile 从手机取文件原样转给界面；取不到返回 false，让调用方换条路
func (s *Server) proxyPhoneFile(w http.ResponseWriter, p PhoneLAN, path string) bool {
	u := p.base() + "/file?path=" + url.QueryEscape(path)
	if tk := s.cfg.Token; tk != "" {
		u += "&token=" + url.QueryEscape(tk)
	}
	cli := &http.Client{Timeout: 60 * time.Second}
	resp, err := cli.Get(u)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return false
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 64<<20))
	if err != nil || len(body) == 0 {
		return false
	}
	// 手机回的是报错文本（JSON/HTML）就当这次没拿到，换条路再试
	if len(body) > 0 && (body[0] == '{' || body[0] == '<') && len(body) < 4096 {
		return false
	}
	// 手机没给对类型时按文件头判，别让浏览器把好图当成坏图
	ct := resp.Header.Get("Content-Type")
	if ct == "" || strings.HasPrefix(ct, "application/octet-stream") || strings.HasPrefix(ct, "text/") {
		if sniffed := mimeByHeader(body); sniffed != "" {
			ct = sniffed
		}
	}
	if ct == "" {
		ct = "application/octet-stream"
	}
	w.Header().Set("Content-Type", ct)
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(body)
	return true
}

// mimeByHeader 按文件头判类型
func mimeByHeader(b []byte) string {
	if len(b) < 12 {
		return ""
	}
	switch {
	case b[0] == 0xFF && b[1] == 0xD8:
		return "image/jpeg"
	case b[0] == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G':
		return "image/png"
	case string(b[0:3]) == "GIF":
		return "image/gif"
	case string(b[0:4]) == "RIFF" && string(b[8:12]) == "WEBP":
		return "image/webp"
	case b[0] == 'B' && b[1] == 'M':
		return "image/bmp"
	case b[0] == 0x49 && b[1] == 0x49 && b[2] == 0x2A:
		return "image/tiff"
	case b[0] == 0x4D && b[1] == 0x4D && b[3] == 0x2A:
		return "image/tiff"
	}
	if string(b[4:8]) == "ftyp" {
		ft := string(b[8:12])
		if ft == "heic" || ft == "heix" || ft == "mif1" || ft == "heif" {
			return "image/heic"
		}
		return "video/mp4"
	}
	return ""
}

// handlePhoneStream 取“正在生成”的增量：思考中在用哪个工具、已经写出来的半截文字
func (s *Server) handlePhoneStream(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	key := strings.TrimSpace(r.URL.Query().Get("key"))
	if key == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少 key"})
		return
	}
	ph, ok := s.livePhone()
	if !ok {
		ph, ok = s.pickPhone()
	}
	if ok {
		if m, err := s.lanGet(ph, "/gw-stream?key="+url.QueryEscape(key), 4*time.Second); err == nil {
			writeJSON(w, 200, m)
			return
		}
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "error": s.phoneFailReason()})
}

// sniffExtBytes 按文件头认类型
func sniffExtBytes(b []byte) string {
	if len(b) >= 3 && b[0] == 0xFF && b[1] == 0xD8 {
		return ".jpg"
	}
	if len(b) >= 8 && b[0] == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G' {
		return ".png"
	}
	if len(b) >= 3 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' {
		return ".gif"
	}
	if len(b) >= 12 && string(b[0:4]) == "RIFF" && string(b[8:12]) == "WEBP" {
		return ".webp"
	}
	if len(b) >= 2 && b[0] == 'B' && b[1] == 'M' {
		return ".bmp"
	}
	if len(b) >= 12 && string(b[4:8]) == "ftyp" {
		brand := string(b[8:12])
		if strings.HasPrefix(brand, "heic") || strings.HasPrefix(brand, "heix") || strings.HasPrefix(brand, "mif1") {
			return ".heic"
		}
		return ".mp4"
	}
	if len(b) >= 4 && ((b[0] == 'I' && b[1] == 'I') || (b[0] == 'M' && b[1] == 'M' && b[2] == 0)) {
		return ".tiff"
	}
	// svg：文本里带 <svg
	if len(b) > 0 && (b[0] == '<') && strings.Contains(string(b), "svg") {
		return ".svg"
	}
	return ""
}

const relayChunk = 96 * 1024

func (s *Server) mediaDir() string {
	dir := filepath.Join(userConfigDir(), "media")
	_ = os.MkdirAll(dir, 0o755)
	return dir
}

func (s *Server) mediaCachePath(phonePath string) string {
	base := lastSegment(phonePath)
	if base == "" {
		return ""
	}
	local := filepath.Join(s.mediaDir(), base)
	if st, err := os.Stat(local); err == nil && st.Size() > 0 {
		return local
	}
	return ""
}

func serveLocalFile(w http.ResponseWriter, local string) {
	f, err := os.Open(local)
	if err != nil {
		http.Error(w, "读不到文件", 404)
		return
	}
	defer f.Close()
	ct := mime.TypeByExtension(filepath.Ext(local))
	if ct == "" {
		ct = "application/octet-stream"
	}
	w.Header().Set("Content-Type", ct)
	_, _ = io.Copy(w, f)
}

// handlePhoneFileUpload 电脑端上传图片/文件：内网走 HTTP，外网分片走中转
func (s *Server) handlePhoneFileUpload(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	// 先流式落临时文件：以前是 io.ReadAll 整个读进内存，传个大视频直接把内存顶满
	const maxUpload = 512 << 20
	tmpDir := filepath.Join(s.cfg.DataDir, "tmp")
	_ = os.MkdirAll(tmpDir, 0o755)
	tmp, err := os.CreateTemp(tmpDir, "upload-*.part")
	if err != nil {
		writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "建临时文件失败：" + err.Error()})
		return
	}
	tmpPath := tmp.Name()
	defer os.Remove(tmpPath)

	head := make([]byte, 512)
	hn := 0
	size, cerr := io.Copy(tmp, io.LimitReader(r.Body, maxUpload+1))
	if cerr == nil && len(head) > 0 {
		_ = func() error {
			f, err := os.Open(tmpPath)
			if err != nil {
				return err
			}
			defer f.Close()
			hn, _ = io.ReadFull(f, head)
			return nil
		}()
	}
	tmp.Close()
	if cerr != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "收文件失败：" + cerr.Error()})
		return
	}
	if size == 0 {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "没收到文件内容"})
		return
	}
	if size > maxUpload {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "文件超过 512MB，先压缩或换个方式传"})
		return
	}

	name := r.URL.Query().Get("name")
	if name == "" {
		name = "file-" + strconv.FormatInt(time.Now().UnixNano(), 10)
	}
	// 没有扩展名就按文件头补一个，否则两端都认不出是图片
	if !strings.Contains(name, ".") && hn > 0 {
		if ext := sniffExtBytes(head[:hn]); ext != "" {
			name += ext
		}
	}
	dir := r.URL.Query().Get("path")
	if p, ok := s.livePhone(); ok {
		path := "/upload?name=" + url.QueryEscape(name)
		if dir != "" {
			path += "&path=" + url.QueryEscape(dir)
		}
		if m, err := s.lanPostFile(p, path, tmpPath, size, 120*time.Second); err == nil {
			m["mode"] = "lan"
			writeJSON(w, 200, m)
			return
		}
	}
	if path, ok := s.phonePushFileFrom(name, tmpPath, size); ok {
		writeJSON(w, 200, map[string]interface{}{"ok": true, "mode": "relay", "path": path, "name": name})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机没连上，传不过去"})
}

// lanPostFile 把临时文件直接流式 POST 给手机，不在内存里整份展开
func (s *Server) lanPostFile(p PhoneLAN, path, filePath string, size int64, timeout time.Duration) (map[string]interface{}, error) {
	f, err := os.Open(filePath)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	cli := &http.Client{Timeout: timeout}
	req, err := http.NewRequest(http.MethodPost, p.base()+path, io.LimitReader(f, size))
	if err != nil {
		return nil, err
	}
	req.ContentLength = size
	req.Header.Set("Content-Type", "application/octet-stream")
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

// phonePushFileFrom 经中转分片推手机，分片直接从文件读，不占整份内存
func (s *Server) phonePushFileFrom(name, filePath string, size int64) (string, bool) {
	id := s.phoneRelayID()
	if id == "" {
		return "", false
	}
	f, err := os.Open(filePath)
	if err != nil {
		return "", false
	}
	defer f.Close()
	total := int((size + relayChunk - 1) / relayChunk)
	if total <= 0 {
		total = 1
	}
	buf := make([]byte, relayChunk)
	path := ""
	for i := 0; i < total; i++ {
		n, rerr := io.ReadFull(f, buf)
		if rerr != nil && rerr != io.ErrUnexpectedEOF && rerr != io.EOF {
			return "", false
		}
		if n == 0 {
			break
		}
		m, ok := s.callRemote(map[string]interface{}{
			"action": "gwFilePut", "to": id, "name": name, "idx": i, "total": total,
			"data": base64.StdEncoding.EncodeToString(buf[:n]),
		}, 60*time.Second)
		if !ok {
			return "", false
		}
		if v, _ := m["ok"].(bool); !v {
			return "", false
		}
		if p, _ := m["path"].(string); p != "" {
			path = p
		}
	}
	return path, path != ""
}

// phonePushFile 把文件分片经中转推到手机，返回手机上的路径
func (s *Server) phonePushFile(name string, data []byte) (string, bool) {
	id := s.phoneRelayID()
	if id == "" {
		return "", false
	}
	total := (len(data) + relayChunk - 1) / relayChunk
	if total == 0 {
		total = 1
	}
	path := ""
	for i := 0; i < total; i++ {
		end := (i + 1) * relayChunk
		if end > len(data) {
			end = len(data)
		}
		m, ok := s.callRemote(map[string]interface{}{
			"action": "gwFilePut", "to": id, "name": name, "idx": i, "total": total,
			"data": base64.StdEncoding.EncodeToString(data[i*relayChunk : end]),
		}, 60*time.Second)
		if !ok {
			return "", false
		}
		if v, _ := m["ok"].(bool); !v {
			return "", false
		}
		if p, _ := m["path"].(string); p != "" {
			path = p
		}
	}
	return path, path != ""
}

// phonePullFile 把手机上的文件分片经中转拉回来，落到本地缓存
func (s *Server) phonePullFile(phonePath string) (string, bool) {
	if local := s.mediaCachePath(phonePath); local != "" {
		return local, true
	}
	id := s.phoneRelayID()
	if id == "" {
		return "", false
	}
	base := lastSegment(phonePath)
	if base == "" {
		return "", false
	}
	var buf bytes.Buffer
	for i := 0; i < 20000; i++ {
		m, ok := s.callRemote(map[string]interface{}{
			"action": "gwFileGet", "to": id, "path": phonePath, "idx": i,
		}, 60*time.Second)
		if !ok {
			return "", false
		}
		if v, _ := m["ok"].(bool); !v {
			return "", false
		}
		d, _ := m["data"].(string)
		raw, err := base64.StdEncoding.DecodeString(d)
		if err != nil {
			return "", false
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
		return "", false
	}
	local := filepath.Join(s.mediaDir(), base)
	if err := os.WriteFile(local, buf.Bytes(), 0o644); err != nil {
		return "", false
	}
	return local, true
}

// handlePhoneDrop 电脑端拖过来的文件，直接落到手机里
func (s *Server) handlePhoneDrop(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	p, ok := s.livePhone()
	if !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机不在同一个 Wi-Fi，传不过去"})
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 512<<20))
	if err != nil || len(raw) == 0 {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "没收到文件内容"})
		return
	}
	dir := r.URL.Query().Get("path")
	name := r.URL.Query().Get("name")
	path := "/upload?name=" + url.QueryEscape(name)
	if dir != "" {
		path += "&path=" + url.QueryEscape(dir)
	}
	m, err := s.lanPost(p, path, raw, 120*time.Second)
	if err != nil {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": "没传到手机：" + err.Error()})
		return
	}
	m["mode"] = "lan"
	writeJSON(w, 200, m)
}

// handlePhoneMediaFile 按相册 id 取原图/原视频（电脑端拖出用）
func (s *Server) handlePhoneMediaFile(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	p, ok := s.livePhone()
	if !ok {
		http.Error(w, "手机不在同一个 Wi-Fi", 503)
		return
	}
	id := r.URL.Query().Get("id")
	if id == "" {
		http.Error(w, "缺少 id", 400)
		return
	}
	u := p.base() + "/media-file?id=" + url.QueryEscape(id)
	if tk := s.cfg.Token; tk != "" {
		u += "&token=" + url.QueryEscape(tk)
	}
	cli := &http.Client{Timeout: 10 * time.Minute}
	resp, err := cli.Get(u)
	if err != nil {
		http.Error(w, "取不到文件："+err.Error(), 502)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		http.Error(w, "手机端没给文件", resp.StatusCode)
		return
	}
	name := r.URL.Query().Get("name")
	if name == "" {
		name = "media-" + id
	}
	ct := resp.Header.Get("Content-Type")
	if ct == "" {
		ct = "application/octet-stream"
	}
	w.Header().Set("Content-Type", ct)
	w.Header().Set("Content-Disposition", "attachment; filename=\""+url.QueryEscape(name)+"\"")
	if resp.ContentLength > 0 {
		w.Header().Set("Content-Length", strconv.FormatInt(resp.ContentLength, 10))
	}
	// 边收边发，不再整块读进内存，大视频也不会撑爆
	_, _ = io.Copy(w, resp.Body)
}

// transferAttachments 把消息里「附件：」的电脑本地路径换成手机上的路径
// 粘贴/拖拽时上传失败也没关系，发之前这里会再传一次
func (s *Server) transferAttachments(text string) string {
	if !strings.Contains(text, "附件：") {
		return text
	}
	p, ok := s.livePhone()
	if !ok {
		return text
	}
	lines := strings.Split(text, "\n")
	for i, ln := range lines {
		idx := strings.Index(ln, "附件：")
		if idx < 0 {
			continue
		}
		head := ln[:idx+len("附件：")]
		parts := strings.Split(ln[idx+len("附件："):], "、")
		changed := false
		for j, part := range parts {
			pp := strings.TrimSpace(part)
			if pp == "" || strings.HasPrefix(pp, "/storage") || strings.HasPrefix(pp, "/sdcard") {
				continue
			}
			raw, err := os.ReadFile(pp)
			if err != nil || len(raw) == 0 {
				continue
			}
			name := filepath.Base(pp)
			q := "/upload?name=" + url.QueryEscape(name) + "&path=" + url.QueryEscape("/storage/emulated/0/StepLink")
			m, err := s.lanPost(p, q, raw, 60*time.Second)
			if err != nil {
				continue
			}
			if v, _ := m["ok"].(bool); !v {
				continue
			}
			if np := str(m["path"]); np != "" {
				parts[j] = np
				changed = true
			}
		}
		if changed {
			lines[i] = head + strings.Join(parts, "、")
		}
	}
	return strings.Join(lines, "\n")
}

/* ---------------- 手机文件管理：删除 / 复制 / 移动 / 文件夹打包 ---------------- */

// phoneDirect 拿一台能直连的手机：先当前在线的，再发现列表里最合适的
func (s *Server) phoneDirect() (PhoneLAN, bool) {
	if p, ok := s.livePhone(); ok {
		return p, true
	}
	return s.finder.Best(s.cfg.Room)
}

// handlePhoneFs 删除 / 复制 / 移动都要在手机那边动手，电脑只做转发
func (s *Server) handlePhoneFs(w http.ResponseWriter, r *http.Request, op string) {
	if !s.checkToken(w, r) {
		return
	}
	var in struct {
		Path string `json:"path"`
		From string `json:"from"`
		To   string `json:"to"`
	}
	_ = json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&in)
	var q string
	switch op {
	case "delete":
		if in.Path == "" {
			writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "缺少路径"})
			return
		}
		q = "/fs-del?path=" + url.QueryEscape(in.Path)
	case "copy", "move":
		if in.From == "" || in.To == "" {
			writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "缺少路径"})
			return
		}
		ep := "/fs-copy"
		if op == "move" {
			ep = "/fs-move"
		}
		q = ep + "?from=" + url.QueryEscape(in.From) + "&to=" + url.QueryEscape(in.To)
	}
	p, ok := s.phoneDirect()
	if !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机不在同一个 Wi-Fi"})
		return
	}
	m, err := s.lanGet(p, q, 120*time.Second)
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "手机上没执行成功：" + err.Error()})
		return
	}
	writeJSON(w, 200, m)
}

func (s *Server) handlePhoneFsDelete(w http.ResponseWriter, r *http.Request) {
	s.handlePhoneFs(w, r, "delete")
}

func (s *Server) handlePhoneFsCopy(w http.ResponseWriter, r *http.Request) {
	s.handlePhoneFs(w, r, "copy")
}

func (s *Server) handlePhoneFsMove(w http.ResponseWriter, r *http.Request) {
	s.handlePhoneFs(w, r, "move")
}

// handlePhoneZip 把手机上的文件夹打包成 zip 转给浏览器：拖到桌面就能存
func (s *Server) handlePhoneZip(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	path := r.URL.Query().Get("path")
	name := r.URL.Query().Get("name")
	if path == "" {
		http.Error(w, "缺少路径", 400)
		return
	}
	p, ok := s.phoneDirect()
	if !ok {
		http.Error(w, "手机不在同一个 Wi-Fi", 503)
		return
	}
	if !s.proxyPhoneZip(w, p, path, name) {
		http.Error(w, "打包失败", 502)
	}
}

func (s *Server) proxyPhoneZip(w http.ResponseWriter, p PhoneLAN, path, name string) bool {
	u := p.base() + "/fs-zip?path=" + url.QueryEscape(path) + "&name=" + url.QueryEscape(name)
	if tk := s.cfg.Token; tk != "" {
		u += "&token=" + url.QueryEscape(tk)
	}
	cli := &http.Client{Timeout: 30 * time.Minute}
	resp, err := cli.Get(u)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return false
	}
	fn := strings.TrimSpace(name)
	if fn == "" {
		fn = "files"
	}
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition",
		"attachment; filename=\""+url.PathEscape(fn)+".zip\"; filename*=UTF-8''"+url.PathEscape(fn+".zip"))
	w.Header().Set("Cache-Control", "no-store")
	_, _ = io.Copy(w, resp.Body)
	return true
}
