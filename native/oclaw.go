package main

// 本机 openclaw 对接：用户选了「openclaw 执行」时，把任务交给本机 openclaw 跑。
// 好处是 openclaw 关联 StepFun 后能白用 Step 的模型，不用再单独买 key。

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
)

var (
	oclawOnce sync.Once
	oclawPath string
)

// openclawBin 找本机的 openclaw 可执行文件
func openclawBin() string {
	oclawOnce.Do(func() {
		if p, err := exec.LookPath("openclaw"); err == nil {
			oclawPath = p
			return
		}
		var cands []string
		if runtime.GOOS == "windows" {
			appdata := os.Getenv("APPDATA")
			local := os.Getenv("LOCALAPPDATA")
			profile := os.Getenv("USERPROFILE")
			cands = []string{
				filepath.Join(appdata, "npm", "openclaw.cmd"),
				filepath.Join(appdata, "npm", "openclaw.ps1"),
				filepath.Join(local, "Programs", "nodejs", "openclaw.cmd"),
				filepath.Join(profile, "AppData", "Roaming", "npm", "openclaw.cmd"),
				filepath.Join(profile, ".bun", "bin", "openclaw.exe"),
			}
		} else {
			cands = []string{
				"/usr/local/bin/openclaw",
				"/usr/bin/openclaw",
				filepath.Join(os.Getenv("HOME"), ".local", "bin", "openclaw"),
				filepath.Join(os.Getenv("HOME"), ".npm-global", "bin", "openclaw"),
			}
		}
		for _, c := range cands {
			if c == "" {
				continue
			}
			if fi, err := os.Stat(c); err == nil && !fi.IsDir() {
				oclawPath = c
				return
			}
		}
		oclawPath = ""
	})
	return oclawPath
}

// hasOpenclaw 本机有没有可用的 openclaw
func hasOpenclaw() bool { return openclawBin() != "" }

// openclawTurn 让 openclaw 在本机跑一轮，返回它的回答
func openclawTurn(text string, timeout time.Duration) (string, error) {
	bin := openclawBin()
	if bin == "" {
		return "", errors.New("这台电脑上还没找到 openclaw")
	}
	if timeout <= 0 {
		timeout = 10 * time.Minute
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()

	args := []string{"agent", "--local", "-m", text, "--session-id", "steplink", "--json"}
	var cmd *exec.Cmd
	low := strings.ToLower(bin)
	if runtime.GOOS == "windows" && (strings.HasSuffix(low, ".cmd") || strings.HasSuffix(low, ".bat")) {
		cmd = exec.CommandContext(ctx, "cmd", append([]string{"/c", bin}, args...)...)
	} else {
		cmd = exec.CommandContext(ctx, bin, args...)
	}
	hideWindow(cmd)

	var outBuf, errBuf bytes.Buffer
	cmd.Stdout = &outBuf
	cmd.Stderr = &errBuf
	err := cmd.Run()
	raw := strings.TrimSpace(outBuf.String())
	if raw == "" {
		if e := lastErrLine(errBuf.String()); e != "" {
			return "", errors.New(e)
		}
		if err != nil {
			return "", err
		}
		return "", nil
	}
	return prettyAgentJSON(raw), nil
}

// lastErrLine 从 stderr 里挑出最有信息量的一行
func lastErrLine(s string) string {
	lines := strings.Split(strings.TrimSpace(s), "\n")
	for i := len(lines) - 1; i >= 0; i-- {
		l := strings.TrimSpace(lines[i])
		if l == "" || strings.HasPrefix(l, "[plugins]") || strings.HasPrefix(l, "[openclaw]") {
			continue
		}
		if len(l) > 400 {
			l = l[:400]
		}
		return l
	}
	return ""
}

// prettyAgentJSON openclaw 的 --json 输出里挑出正文
func prettyAgentJSON(raw string) string {
	raw = strings.TrimSpace(raw)
	if !strings.HasPrefix(raw, "{") && !strings.HasPrefix(raw, "[") {
		return raw
	}
	var m map[string]interface{}
	if err := json.Unmarshal([]byte(raw), &m); err != nil {
		return raw
	}
	for _, k := range []string{"text", "reply", "result", "output", "message", "content"} {
		if v, ok := m[k]; ok {
			if s, ok := v.(string); ok && strings.TrimSpace(s) != "" {
				return s
			}
		}
	}
	if r, ok := m["result"].(map[string]interface{}); ok {
		for _, k := range []string{"text", "reply", "message", "content"} {
			if s, ok := r[k].(string); ok && strings.TrimSpace(s) != "" {
				return s
			}
		}
	}
	return raw
}
