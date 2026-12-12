package main

// 电脑端「OpenClaw 助手」设置：一键装、一键启动、把 Step 官方免费模型的
// 绑定命令（或 appId/appToken）写进本机 openclaw 配置。
//
// 官方给的那条 curl 脚本是 bash 的，Windows 上跑不了；这里把它做的事在程序里
// 用等价步骤实现：装插件 + 写 channels.stepfun。

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

const oclawGatewayPort = 18789

var (
	oclawMu     sync.Mutex
	oclawBusy   string // "" / "installing" / "starting" / "binding"
	oclawOutput string
)

// oclawConfigPath 找 openclaw 的配置文件（和官方脚本的判断顺序一致）
func oclawConfigPath() string {
	home, _ := os.UserHomeDir()
	if home == "" {
		home = os.Getenv("USERPROFILE")
	}
	cands := []string{
		filepath.Join(home, ".config", "openclaw", "openclaw.json"),
		filepath.Join(home, ".openclaw", "openclaw.json"),
	}
	// 官方脚本的规则：.config/openclaw 存在就优先用它
	if fi, err := os.Stat(filepath.Dir(cands[0])); err == nil && fi.IsDir() {
		return cands[0]
	}
	for _, c := range cands {
		if _, err := os.Stat(c); err == nil {
			return c
		}
	}
	return cands[1]
}

func oclawVersion() string {
	bin := openclawBin()
	if bin == "" {
		return ""
	}
	// 第一次跑要先加载整个 npm 包，12 秒经常不够，给到 30 秒
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	p, argv := shellify(bin, []string{"--version"})
	cmd := exec.CommandContext(ctx, p, argv...)
	cmd.Env = oclawEnv()
	out, err := cmd.CombinedOutput()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(strings.SplitN(string(out), "\n", 2)[0])
}

// oclawGatewayAlive 端口探活：比跑 status 命令快，也不受子命令输出变化影响
func oclawGatewayAlive() bool {
	c, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(oclawGatewayPort), 800*time.Millisecond)
	if err != nil {
		return false
	}
	_ = c.Close()
	return true
}

// oclawBound 读配置看有没有绑定过 Step 官方模型
func oclawBound() (bool, string, bool) {
	p := oclawConfigPath()
	raw, err := os.ReadFile(p)
	if err != nil || len(raw) == 0 {
		return false, "", false
	}
	var cfg struct {
		Channels map[string]struct {
			AppID    string `json:"appId"`
			AppToken string `json:"appToken"`
			Enabled  bool   `json:"enabled"`
		} `json:"channels"`
	}
	if json.Unmarshal(raw, &cfg) != nil {
		return false, "", false
	}
	if c, ok := cfg.Channels["stepfun"]; ok {
		return true, c.AppID, strings.TrimSpace(c.AppToken) != ""
	}
	return false, "", false
}

func oclawNodeBin() (string, string) {
	node, _ := exec.LookPath("node")
	npm, _ := exec.LookPath("npm")
	if runtime.GOOS != "windows" {
		return node, npm
	}
	if npm == "" {
		if p, err := exec.LookPath("npm.cmd"); err == nil {
			npm = p
		}
	}
	// 装了 Node 但 PATH 里没有（程序先于 PATH 生效启动的机器很常见），按安装目录找
	prog := os.Getenv("ProgramFiles")
	local := os.Getenv("LOCALAPPDATA")
	if node == "" {
		for _, c := range []string{
			filepath.Join(prog, "nodejs", "node.exe"),
			filepath.Join(local, "Programs", "nodejs", "node.exe"),
		} {
			if c != "" && existsFile(c) {
				node = c
				break
			}
		}
	}
	if npm == "" {
		for _, c := range []string{
			filepath.Join(prog, "nodejs", "npm.cmd"),
			filepath.Join(local, "Programs", "nodejs", "npm.cmd"),
		} {
			if c != "" && existsFile(c) {
				npm = c
				break
			}
		}
	}
	return node, npm
}

func existsFile(p string) bool {
	fi, err := os.Stat(p)
	return err == nil && !fi.IsDir()
}

func (s *Server) handleOclawStatus(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	node, npm := oclawNodeBin()
	bound, appID, hasToken := oclawBound()
	oclawMu.Lock()
	busy, tail := oclawBusy, oclawOutput
	oclawMu.Unlock()
	ver := ""
	if openclawBin() != "" {
		ver = oclawVersion()
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok":   true,
		"node": node != "", "npm": npm != "",
		"nodePath": node, "npmPath": npm,
		"installed": openclawBin() != "",
		"bin":       openclawBin(),
		"version":   ver,
		"running":   oclawGatewayAlive(),
		"config":    oclawConfigPath(),
		"bound":     bound, "appId": appID, "hasToken": hasToken,
		"busy": busy, "log": tail,
	})
}

// shellify Windows 上 openclaw.cmd / npm.cmd 这类批处理必须经 cmd /c 才能跑，
// 直接 exec 会报「文件不存在」——之前版本号读不出来、安装点了没反应就是这里。
func shellify(name string, args []string) (string, []string) {
	if runtime.GOOS != "windows" {
		return name, args
	}
	ln := strings.ToLower(name)
	if strings.HasSuffix(ln, ".cmd") || strings.HasSuffix(ln, ".bat") {
		return "cmd", append([]string{"/c", name}, args...)
	}
	return name, args
}

// oclawEnv 组环境变量：openclaw.cmd 内部要调 node，PATH 里没有就会报
// 「'node' 不是内部或外部命令」。所以把它自己的目录和 node 目录都塞进 PATH 前面。
func oclawEnv() []string {
	env := os.Environ()
	if runtime.GOOS != "windows" {
		return env
	}
	node, npm := oclawNodeBin()
	var dirs []string
	if node != "" {
		dirs = append(dirs, filepath.Dir(node))
	}
	if npm != "" {
		dirs = append(dirs, filepath.Dir(npm))
	}
	bin := openclawBin()
	if bin != "" {
		dirs = append(dirs, filepath.Dir(bin))
	}
	// 去重
	seen := map[string]bool{}
	var add []string
	for _, d := range dirs {
		if d == "" || seen[strings.ToLower(d)] {
			continue
		}
		seen[strings.ToLower(d)] = true
		add = append(add, d)
	}
	if len(add) == 0 {
		return env
	}
	prepend := strings.Join(add, string(os.PathListSeparator))
	for i, kv := range env {
		if len(kv) > 5 && strings.EqualFold(kv[:5], "PATH=") {
			env[i] = "PATH=" + prepend + string(os.PathListSeparator) + kv[5:]
			return env
		}
	}
	return append(env, "PATH="+prepend)
}

// runOclaw 跑一条 openclaw/npm 命令，输出留在 oclawOutput 里给前端看
func runOclaw(name string, timeout time.Duration, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	bin, argv := shellify(name, args)
	cmd := exec.CommandContext(ctx, bin, argv...)
	cmd.Env = oclawEnv()
	out, err := cmd.CombinedOutput()
	text := string(out)
	if len(text) > 4000 {
		text = text[len(text)-4000:]
	}
	oclawMu.Lock()
	oclawOutput = strings.TrimSpace(text)
	oclawMu.Unlock()
	return text, err
}

func (s *Server) handleOclawInstall(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	oclawMu.Lock()
	if oclawBusy != "" {
		b := oclawBusy
		oclawMu.Unlock()
		writeJSON(w, 409, map[string]interface{}{"ok": false, "error": "正在" + b + "，稍等"})
		return
	}
	oclawMu.Unlock()

	_, npm := oclawNodeBin()
	if npm == "" {
		writeJSON(w, 200, map[string]interface{}{
			"ok": false, "error": "这台电脑没装 Node.js，先装 Node（含 npm）再点安装",
		})
		return
	}
	oclawMu.Lock()
	oclawBusy = "installing"
	oclawMu.Unlock()

	go func() {
		defer func() {
			oclawMu.Lock()
			oclawBusy = ""
			oclawMu.Unlock()
			oclawOnce = sync.Once{} // 装完重新探测一次路径
			oclawPath = ""
		}()
		_, _ = runOclaw(npm, 15*time.Minute, "install", "-g", "openclaw")
	}()
	writeJSON(w, 200, map[string]interface{}{"ok": true, "started": true})
}

func (s *Server) handleOclawStart(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	bin := openclawBin()
	if bin == "" {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "还没装 OpenClaw，先点一键安装"})
		return
	}
	if oclawGatewayAlive() {
		writeJSON(w, 200, map[string]interface{}{"ok": true, "running": true, "note": "本来就在跑"})
		return
	}
	oclawMu.Lock()
	oclawBusy = "starting"
	oclawMu.Unlock()
	go func() {
		defer func() {
			oclawMu.Lock()
			oclawBusy = ""
			oclawMu.Unlock()
		}()
		_, _ = runOclaw(bin, 3*time.Minute, "gateway", "start")
	}()
	writeJSON(w, 200, map[string]interface{}{"ok": true, "started": true})
}

func (s *Server) handleOclawStop(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	bin := openclawBin()
	if bin == "" {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "还没装 OpenClaw"})
		return
	}
	_, err := runOclaw(bin, 60*time.Second, "gateway", "stop")
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "停止失败：" + err.Error()})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true})
}

var (
	reAppID    = regexp.MustCompile(`--app-id\s+"?([A-Za-z0-9_\-]+)"?`)
	reAppToken = regexp.MustCompile(`--app-token\s+"?([A-Za-z0-9_\-\.]+)"?`)
)

// handleOclawBind 绑定 Step 官方免费模型：
// 支持两种输入——粘贴官方那条 curl 命令（自动抠 app-id/app-token），或直接填两个值。
func (s *Server) handleOclawBind(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Command  string `json:"command"`
		AppID    string `json:"appId"`
		AppToken string `json:"appToken"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)

	appID := strings.TrimSpace(body.AppID)
	token := strings.TrimSpace(body.AppToken)
	if cmd := strings.TrimSpace(body.Command); cmd != "" {
		if m := reAppID.FindStringSubmatch(cmd); m != nil && appID == "" {
			appID = m[1]
		}
		if m := reAppToken.FindStringSubmatch(cmd); m != nil && token == "" {
			token = m[1]
		}
	}
	if appID == "" || token == "" {
		writeJSON(w, 200, map[string]interface{}{
			"ok": false, "error": "缺 app-id 或 app-token：把官方那条命令整条粘进来，或手填两个值",
		})
		return
	}

	// 1) 装官方插件（装不上不致命，配置照样写，和官方脚本一个思路）
	note := ""
	if bin := openclawBin(); bin != "" {
		if _, err := runOclaw(bin, 5*time.Minute, "plugins", "install", "openclaw-stepfun"); err != nil {
			note = "插件安装没成功，但配置已写入"
		}
	} else {
		note = "本机还没装 OpenClaw，配置先写好，装完后直接可用"
	}

	// 2) 写 channels.stepfun
	path := oclawConfigPath()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "建不了配置目录：" + err.Error()})
		return
	}
	cfg := map[string]interface{}{}
	if raw, err := os.ReadFile(path); err == nil && len(raw) > 0 {
		_ = json.Unmarshal(raw, &cfg)
	}
	channels, _ := cfg["channels"].(map[string]interface{})
	if channels == nil {
		channels = map[string]interface{}{}
	}
	channels["stepfun"] = map[string]interface{}{
		"enabled":  true,
		"appId":    appID,
		"appToken": token,
	}
	cfg["channels"] = channels
	out, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "配置序列化失败"})
		return
	}
	if err := os.WriteFile(path, out, 0o600); err != nil {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "写配置失败：" + err.Error()})
		return
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "appId": appID, "config": path, "note": note,
	})
}

// handleOclawOpenConfig 直接打开 openclaw 配置目录，方便手动改
func (s *Server) handleOclawOpenConfig(w http.ResponseWriter, r *http.Request) {
	if !s.localOnly(w, r) {
		return
	}
	dir := filepath.Dir(oclawConfigPath())
	_ = os.MkdirAll(dir, 0o755)
	if runtime.GOOS == "windows" {
		if err := exec.Command("explorer", dir).Start(); err != nil {
			writeJSON(w, 200, map[string]interface{}{"ok": false, "dir": dir, "error": err.Error()})
			return
		}
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "dir": dir})
}
