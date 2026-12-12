package main

// 本机命令执行：给电脑端开一个真终端。
// 手机端/电脑端都能下命令，输出实时可查；长任务放后台跑，不占住请求。

import (
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"sync"
	"time"
)

const jobOutLimit = 2 << 20 // 单个作业最多留 2MB 输出，再多就截断

// ShellJob 一个命令执行作业
type ShellJob struct {
	ID        string `json:"id"`
	Cmd       string `json:"cmd"`
	Cwd       string `json:"cwd"`
	Status    string `json:"status"` // running / done / failed / killed / timeout
	Exit      int    `json:"exit"`
	StartedAt int64  `json:"startedAt"`
	EndedAt   int64  `json:"endedAt,omitempty"`
	PID       int    `json:"pid,omitempty"`
	Truncated bool   `json:"truncated,omitempty"`

	mu  sync.Mutex
	out strings.Builder
	cmd *exec.Cmd
}

func (j *ShellJob) write(p []byte) {
	j.mu.Lock()
	defer j.mu.Unlock()
	if j.out.Len() >= jobOutLimit {
		j.Truncated = true
		return
	}
	room := jobOutLimit - j.out.Len()
	if len(p) > room {
		j.out.Write(p[:room])
		j.Truncated = true
		return
	}
	j.out.Write(p)
}

// Output 取输出（since 为已读字节数，返回新增部分和新的偏移）
func (j *ShellJob) Output(since int) (string, int) {
	j.mu.Lock()
	defer j.mu.Unlock()
	full := j.out.String()
	if since < 0 || since > len(full) {
		since = 0
	}
	return full[since:], len(full)
}

// ShellJobInfo 是 ShellJob 的无锁快照：返回它就不会把 mutex 一起复制出去
type ShellJobInfo struct {
	ID        string `json:"id"`
	Cmd       string `json:"cmd"`
	Cwd       string `json:"cwd"`
	Status    string `json:"status"`
	Exit      int    `json:"exit"`
	StartedAt int64  `json:"startedAt"`
	EndedAt   int64  `json:"endedAt,omitempty"`
	PID       int    `json:"pid,omitempty"`
	Truncated bool   `json:"truncated,omitempty"`
}

func (j *ShellJob) snapshot() ShellJobInfo {
	j.mu.Lock()
	defer j.mu.Unlock()
	return ShellJobInfo{
		ID: j.ID, Cmd: j.Cmd, Cwd: j.Cwd, Status: j.Status, Exit: j.Exit,
		StartedAt: j.StartedAt, EndedAt: j.EndedAt, PID: j.PID, Truncated: j.Truncated,
	}
}

// Shell 作业池
type Shell struct {
	mu    sync.Mutex
	jobs  map[string]*ShellJob
	order []string
}

func NewShell() *Shell {
	return &Shell{jobs: map[string]*ShellJob{}}
}

// Start 起一个命令，立即返回作业句柄
func (sh *Shell) Start(cmdline, cwd string, timeout time.Duration) (*ShellJob, error) {
	cmdline = strings.TrimSpace(cmdline)
	if cmdline == "" {
		return nil, fmt.Errorf("命令是空的")
	}
	if cwd == "" {
		cwd, _ = os.UserHomeDir()
	}
	if fi, err := os.Stat(cwd); err != nil || !fi.IsDir() {
		cwd, _ = os.UserHomeDir()
	}

	var c *exec.Cmd
	if runtime.GOOS == "windows" {
		// 用 cmd /c 走系统 shell，路径、重定向、管道都跟资源管理器里一样
		c = exec.Command("cmd", "/c", cmdline)
	} else {
		c = exec.Command("/bin/sh", "-c", cmdline)
	}
	c.Dir = cwd
	hideWindow(c)

	j := &ShellJob{
		ID:        shortID(10, msgChars),
		Cmd:       cmdline,
		Cwd:       cwd,
		Status:    "running",
		StartedAt: nowMs(),
		cmd:       c,
	}
	c.Stdout = jobWriter{j}
	c.Stderr = jobWriter{j}

	if err := c.Start(); err != nil {
		j.Status = "failed"
		j.EndedAt = nowMs()
		j.write([]byte(err.Error()))
		sh.add(j)
		return j, nil
	}
	j.PID = c.Process.Pid
	sh.add(j)

	go func() {
		err := c.Wait()
		j.mu.Lock()
		if j.Status == "running" {
			if err != nil {
				j.Status = "failed"
			} else {
				j.Status = "done"
			}
			if c.ProcessState != nil {
				j.Exit = c.ProcessState.ExitCode()
			}
		}
		j.EndedAt = nowMs()
		j.mu.Unlock()
	}()

	if timeout > 0 {
		go func(id string) {
			time.Sleep(timeout)
			j.mu.Lock()
			still := j.Status == "running"
			j.mu.Unlock()
			if still {
				j.mu.Lock()
				j.Status = "timeout"
				j.mu.Unlock()
				sh.Stop(id)
			}
		}(j.ID)
	}
	return j, nil
}

// Stop 结束作业（Windows 连子进程一起杀）
func (sh *Shell) Stop(id string) bool {
	sh.mu.Lock()
	j := sh.jobs[id]
	sh.mu.Unlock()
	if j == nil || j.cmd == nil || j.cmd.Process == nil {
		return false
	}
	j.mu.Lock()
	j.Status = "killed"
	j.mu.Unlock()
	if runtime.GOOS == "windows" {
		kill := exec.Command("taskkill", "/T", "/F", "/PID", fmt.Sprint(j.cmd.Process.Pid))
		hideWindow(kill)
		_ = kill.Run()
	} else {
		_ = j.cmd.Process.Kill()
	}
	return true
}

// Wait 同步等一个作业跑完（最多等 d）
func (sh *Shell) Wait(j *ShellJob, d time.Duration) {
	deadline := time.Now().Add(d)
	for time.Now().Before(deadline) {
		j.mu.Lock()
		st := j.Status
		j.mu.Unlock()
		if st != "running" {
			return
		}
		time.Sleep(120 * time.Millisecond)
	}
}

func (sh *Shell) Get(id string) *ShellJob {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	return sh.jobs[id]
}

func (sh *Shell) List(n int) []ShellJobInfo {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	out := []ShellJobInfo{}
	for i := len(sh.order) - 1; i >= 0 && len(out) < n; i-- {
		if j := sh.jobs[sh.order[i]]; j != nil {
			out = append(out, j.snapshot())
		}
	}
	return out
}

func (sh *Shell) add(j *ShellJob) {
	sh.mu.Lock()
	sh.jobs[j.ID] = j
	sh.order = append(sh.order, j.ID)
	// 只留最近 60 条，别无限长
	for len(sh.order) > 60 {
		old := sh.order[0]
		sh.order = sh.order[1:]
		delete(sh.jobs, old)
	}
	sh.mu.Unlock()
}

type jobWriter struct{ j *ShellJob }

func (w jobWriter) Write(p []byte) (int, error) {
	w.j.write(p)
	return len(p), nil
}
