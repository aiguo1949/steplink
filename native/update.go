package main

// 自动更新：从自建中转站拉最新版，下载后替换自己并重启。
// 只处理 Windows（电脑端/中转端都跑在 Windows 上）；其它系统直接返回不支持。

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// updateBase 更新包所在的中转站地址
const updateBase = "http://127.0.0.1:55534"

type updateManifest struct {
	Version       string `json:"version"`
	Desktop       string `json:"desktop"`
	Relay         string `json:"relay"`
	DesktopSHA256 string `json:"desktop_sha256"`
	RelaySHA256   string `json:"relay_sha256"`
	Notes         string `json:"notes"`
}

// wantSHA 取出当前端该用的校验值：电脑端看 desktop，中转端看 relay
func (m *updateManifest) wantSHA(relay bool) string {
	if relay {
		return strings.ToLower(strings.TrimSpace(m.RelaySHA256))
	}
	return strings.ToLower(strings.TrimSpace(m.DesktopSHA256))
}

func fetchManifest() (*updateManifest, error) {
	c := &http.Client{Timeout: 8 * time.Second}
	resp, err := c.Get(updateBase + "/latest.json?t=" + fmt.Sprint(time.Now().Unix()))
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("中转站返回 %d", resp.StatusCode)
	}
	var m updateManifest
	if err := json.NewDecoder(resp.Body).Decode(&m); err != nil {
		return nil, err
	}
	return &m, nil
}

// handleUpdateCheck 看一眼有没有新版
func (s *Server) handleUpdateCheck(w http.ResponseWriter, r *http.Request) {
	m, err := fetchManifest()
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "连不上更新服务器：" + err.Error()})
		return
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok":      true,
		"current": version,
		"latest":  m.Version,
		"notes":   m.Notes,
		"newer":   m.Version != "" && m.Version != version,
	})
}

// handleUpdateApply 下载并替换，然后重启自己
func (s *Server) handleUpdateApply(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	// 只认界面上点「更新」再确认的那一次：别的程序或脚本不能偷偷把这台机器上的程序换掉
	if r.URL.Query().Get("confirm") != "yes" {
		writeJSON(w, 200, map[string]interface{}{
			"ok": false, "error": "更新只能由界面上点「更新」按钮触发，接口直调已拒绝",
		})
		return
	}
	if runtime.GOOS != "windows" {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "只有 Windows 端支持自动更新"})
		return
	}
	m, err := fetchManifest()
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "连不上更新服务器：" + err.Error()})
		return
	}
	isRelay := s.cfg.Mode == "relay"
	url := m.Desktop
	if isRelay {
		url = m.Relay
	}
	if strings.TrimSpace(url) == "" {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "更新清单里没有这个端的地址"})
		return
	}

	exe, err := os.Executable()
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "找不到当前程序位置"})
		return
	}
	exe, _ = filepath.Abs(exe)
	dir := filepath.Dir(exe)
	tmp := filepath.Join(dir, "update-download.tmp")

	c := &http.Client{Timeout: 10 * time.Minute}
	resp, err := c.Get(url)
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "下载失败：" + err.Error()})
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": fmt.Sprintf("下载失败，HTTP %d", resp.StatusCode)})
		return
	}
	f, err := os.Create(tmp)
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "写文件失败（目录只读？）：" + err.Error()})
		return
	}
	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(f, h), resp.Body)
	f.Close()
	if err != nil || n < 1024*1024 {
		os.Remove(tmp)
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "下载不完整，已放弃"})
		return
	}

	// 下载下来只判断「够不够大」就替换 exe，等于谁都能把程序换掉：
	// 同一个网络里劫持 HTTP 的人，换个马就能让这台机器执行任意代码。
	// 所以清单里必须带 sha256，下完对不上就扔掉，不替换。
	want := m.wantSHA(isRelay)
	if want == "" {
		os.Remove(tmp)
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "更新清单里没有校验值，已拒绝更新（防止下载到被替换的包）"})
		return
	}
	got := hex.EncodeToString(h.Sum(nil))
	if got != want {
		os.Remove(tmp)
		writeJSON(w, 200, map[string]interface{}{
			"ok":    false,
			"error": fmt.Sprintf("安装包校验不通过，已放弃替换（期望 %s…，实际 %s…）", want[:12], got[:12]),
		})
		return
	}

	// 下载下来的新版本保留它自己的文件名（带版本号），不要再改名成旧的
	self := filepath.Base(exe)
	newName := filepath.Base(url)
	if !strings.HasSuffix(strings.ToLower(newName), ".exe") {
		newName = "StepLink-new.exe"
	}
	newPath := filepath.Join(dir, newName)
	sameName := strings.EqualFold(self, newName)

	bat := filepath.Join(dir, "update.bat")
	// 关旧的 → 起新的。脚本里不许出现中文/绝对路径：
	// 批处理按 ANSI 解析，路径带中文（比如 D:\乱七八糟请删掉\StepLink）会变成乱码，
	// 于是 start 找不到 exe。改成先 cd 到脚本所在目录，再用纯文件名的相对路径。
	// 重启时把原来的启动参数带过去（比如 -port 8686 -room DEMO），
	// 否则新版会退回默认配置，端口一变，浏览器就停在旧界面上不动了。
	argStr := ""
	for _, a := range os.Args[1:] {
		if a == "" {
			continue
		}
		if strings.ContainsAny(a, " \t") {
			argStr += " \"" + a + "\""
		} else {
			argStr += " " + a
		}
	}

	script := "@echo off\r\n" +
		"cd /d \"%~dp0\"\r\n" +
		"timeout /t 1 /nobreak >nul\r\n" +
		"taskkill /f /pid " + strconv.Itoa(os.Getpid()) + " >nul 2>&1\r\n" +
		"timeout /t 2 /nobreak >nul\r\n"
	if sameName {
		// 老式固定文件名的包：只能原地覆盖
		script += "move /y \"" + filepath.Base(tmp) + "\" \"" + newName + "\" >nul\r\n"
	} else {
		script += "del /f /q \"" + self + "\" >nul 2>&1\r\n"
	}
	// 旧进程若还赖着不走（pid 杀不掉的情况），按进程名再清一次，
	// 不然新版本会因为端口被占而起不来，用户看到的就是「更新了还是旧界面」。
	script += "taskkill /f /im \"" + self + "\" >nul 2>&1\r\n" +
		"taskkill /f /im \"" + newName + "\" >nul 2>&1\r\n" +
		"timeout /t 1 /nobreak >nul\r\n" +
		"start \"\" \"" + newName + "\"" + argStr + "\r\n"

	script += "del \"%~f0\"\r\n"
	if !sameName {
		if err := os.Rename(tmp, newPath); err != nil {
			os.Remove(tmp)
			writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "更名新版本失败：" + err.Error()})
			return
		}
	}
	if err := os.WriteFile(bat, []byte(script), 0o644); err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "写更新脚本失败：" + err.Error()})
		return
	}

	writeJSON(w, 200, map[string]interface{}{"ok": true, "latest": m.Version, "message": "已下载，正在替换并重启"})
	go func() {
		time.Sleep(400 * time.Millisecond)
		cmd := exec.Command("cmd", "/c", bat)
		hideWindow(cmd)
		cmd.Dir = dir
		_ = cmd.Start()
		time.Sleep(300 * time.Millisecond)
		// os.Exit 不会走正常退出流程，旧界面窗口得在这里自己关，
		// 否则新版本起来后老窗口还挂在桌面上
		killUIWindow()
		os.Exit(0)
	}()
}
