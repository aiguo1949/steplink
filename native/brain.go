package main

// 电脑端自己的「大脑」：用大模型 + 本机工具，自己判断该干什么、自己动手。
// 不依赖外部 openclaw，装好这个 exe 就是一个能操作电脑的智能体。

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

// Step 一步执行过程，给界面展示用
type Step struct {
	Type   string `json:"type"`   // think / tool / error / done
	Title  string `json:"title"`  // 短标题：要干什么
	Detail string `json:"detail"` // 细节：命令、参数、输出片段
	OK     bool   `json:"ok"`
}

// Brain 智能体主体
type Brain struct {
	mu       sync.Mutex
	sessions map[string][]map[string]interface{}
	dataDir  string
	agent    *Agent
	shell    *Shell
	skills   string

	getCfg func() (base, key, model string)
}

func NewBrain(dataDir string) *Brain {
	b := &Brain{
		sessions: map[string][]map[string]interface{}{},
		dataDir:  dataDir,
		skills:   filepath.Join(exeDir(), "skills"),
	}
	b.load()
	return b
}

func (b *Brain) load() {
	p := filepath.Join(b.dataDir, "sessions.json")
	raw, err := os.ReadFile(p)
	if err != nil {
		return
	}
	var m map[string][]map[string]interface{}
	if err := json.Unmarshal(raw, &m); err == nil && m != nil {
		b.sessions = m
	}
}

func (b *Brain) save() {
	p := filepath.Join(b.dataDir, "sessions.json")
	if err := os.MkdirAll(b.dataDir, 0o755); err != nil {
		return
	}
	raw, err := json.Marshal(b.sessions)
	if err != nil {
		return
	}
	_ = os.WriteFile(p, raw, 0o644)
}

/* ---------------- 模型调用 ---------------- */

type toolCall struct {
	ID       string `json:"id"`
	Type     string `json:"type"`
	Function struct {
		Name      string `json:"name"`
		Arguments string `json:"arguments"`
	} `json:"function"`
}

type chatResp struct {
	Choices []struct {
		Message struct {
			Role      string     `json:"role"`
			Content   string     `json:"content"`
			ToolCalls []toolCall `json:"tool_calls"`
		} `json:"message"`
	} `json:"choices"`
	Error *struct {
		Message string `json:"message"`
	} `json:"error"`
}

func (b *Brain) callModel(ctx context.Context, messages []map[string]interface{}, tools []map[string]interface{}) (string, []toolCall, error) {
	base, key, model := b.getCfg()
	if strings.TrimSpace(key) == "" {
		return "", nil, errors.New("还没填模型 API Key，去「设置」里填一下")
	}
	if base == "" {
		base = "https://api.stepfun.com/v1"
	}
	if model == "" {
		model = "step-2-16k"
	}
	body := map[string]interface{}{
		"model":       model,
		"messages":    messages,
		"temperature": 0.3,
	}
	if len(tools) > 0 {
		body["tools"] = tools
		body["tool_choice"] = "auto"
	}
	raw, _ := json.Marshal(body)

	url := strings.TrimRight(base, "/") + "/chat/completions"
	req, err := http.NewRequestWithContext(ctx, "POST", url, bytes.NewReader(raw))
	if err != nil {
		return "", nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+key)

	cli := &http.Client{Timeout: 180 * time.Second}
	resp, err := cli.Do(req)
	if err != nil {
		return "", nil, err
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if resp.StatusCode >= 400 {
		return "", nil, fmt.Errorf("模型接口返回 %d：%s", resp.StatusCode, truncate(string(data), 300))
	}
	var out chatResp
	if err := json.Unmarshal(data, &out); err != nil {
		return "", nil, fmt.Errorf("模型返回看不懂：%s", truncate(string(data), 200))
	}
	if out.Error != nil && out.Error.Message != "" {
		return "", nil, errors.New(out.Error.Message)
	}
	if len(out.Choices) == 0 {
		return "", nil, errors.New("模型没有返回内容")
	}
	m := out.Choices[0].Message
	return m.Content, m.ToolCalls, nil
}

/* ---------------- 工具定义 ---------------- */

func (b *Brain) toolDefs() []map[string]interface{} {
	fn := func(name, desc string, props map[string]interface{}, required []string) map[string]interface{} {
		return map[string]interface{}{
			"type": "function",
			"function": map[string]interface{}{
				"name": name, "description": desc,
				"parameters": map[string]interface{}{
					"type": "object", "properties": props, "required": required,
				},
			},
		}
	}
	str := func(d string) map[string]interface{} {
		return map[string]interface{}{"type": "string", "description": d}
	}

	defs := []map[string]interface{}{
		fn("run_shell", "在电脑上执行一条命令行命令（cmd 或 powershell），返回输出。装软件、下载、跑脚本、adb、git 等都用它。",
			map[string]interface{}{
				"cmd":     str("要执行的完整命令"),
				"cwd":     str("工作目录，可空"),
				"timeout": map[string]interface{}{"type": "integer", "description": "最多等多少秒，默认 120"},
			}, []string{"cmd"}),
		fn("list_dir", "列出一个目录里的文件和子目录",
			map[string]interface{}{"path": str("目录绝对路径")}, []string{"path"}),
		fn("read_file", "读取文本文件内容",
			map[string]interface{}{
				"path": str("文件绝对路径"),
				"max":  map[string]interface{}{"type": "integer", "description": "最多读多少字节，默认 200000"},
			}, []string{"path"}),
		fn("write_file", "写入文本文件（会覆盖原内容，目录不存在会自动创建）",
			map[string]interface{}{"path": str("文件绝对路径"), "content": str("文件内容")}, []string{"path", "content"}),
		fn("search_files", "按名字在目录下递归搜索文件，支持通配符，如 *.xlsx",
			map[string]interface{}{"path": str("从哪个目录开始找"), "pattern": str("文件名匹配，如 *.log")}, []string{"path", "pattern"}),
		fn("screenshot", "截一张当前电脑屏幕", map[string]interface{}{}, nil),
		fn("system_info", "查看电脑系统信息（系统版本、CPU、磁盘、内存）", map[string]interface{}{}, nil),
		fn("open_path", "用默认程序打开一个文件、文件夹或程序", map[string]interface{}{"path": str("路径")}, []string{"path"}),
		fn("http_fetch", "抓取一个网页或接口的内容（返回文本，可能被截断）",
			map[string]interface{}{"url": str("完整网址")}, []string{"url"}),
		fn("skill_list", "列出本机可用的技能包", map[string]interface{}{}, nil),
		fn("skill_read", "读取某个技能包的说明，照着它做事",
			map[string]interface{}{"name": str("技能名")}, []string{"name"}),
	}
	return defs
}

/* ---------------- 工具执行 ---------------- */

func (b *Brain) runTool(name string, args map[string]interface{}) (string, bool) {
	get := func(k string) string {
		if v, ok := args[k]; ok {
			if s, ok := v.(string); ok {
				return s
			}
		}
		return ""
	}
	getInt := func(k string, def int) int {
		if v, ok := args[k]; ok {
			switch t := v.(type) {
			case float64:
				return int(t)
			case int:
				return t
			}
		}
		return def
	}

	switch name {
	case "run_shell":
		cmdline := strings.TrimSpace(get("cmd"))
		if cmdline == "" {
			return "命令是空的", false
		}
		timeout := getInt("timeout", 120)
		if timeout <= 0 || timeout > 1800 {
			timeout = 120
		}
		j, err := b.shell.Start(cmdline, get("cwd"), time.Duration(timeout+30)*time.Second)
		if err != nil {
			return err.Error(), false
		}
		b.shell.Wait(j, time.Duration(timeout)*time.Second)
		out, _ := j.Output(0)
		snap := j.snapshot()
		text := strings.TrimRight(out, " \n")
		if text == "" {
			text = "（没有输出）"
		}
		if snap.Status == "running" {
			text += fmt.Sprintf("\n[还在运行，作业号 %s]", snap.ID)
		}
		return truncate(text, 12000), snap.Status == "done" || snap.Status == "running"

	case "list_dir":
		p := get("path")
		entries, err := os.ReadDir(p)
		if err != nil {
			return "读不了这个目录：" + err.Error(), false
		}
		var sb strings.Builder
		for i, e := range entries {
			if i >= 300 {
				sb.WriteString("……（太多了，只列前 300 项）\n")
				break
			}
			info, _ := e.Info()
			size := int64(0)
			if info != nil {
				size = info.Size()
			}
			kind := "文件"
			if e.IsDir() {
				kind = "目录"
			}
			sb.WriteString(fmt.Sprintf("%s\t%s\t%d 字节\n", kind, e.Name(), size))
		}
		if sb.Len() == 0 {
			return "（空目录）", true
		}
		return sb.String(), true

	case "read_file":
		max := getInt("max", 200000)
		f, err := os.Open(get("path"))
		if err != nil {
			return "打不开：" + err.Error(), false
		}
		defer f.Close()
		buf := make([]byte, max)
		n, _ := io.ReadFull(f, buf)
		return string(buf[:n]), true

	case "write_file":
		p := get("path")
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			return "建目录失败：" + err.Error(), false
		}
		if err := os.WriteFile(p, []byte(get("content")), 0o644); err != nil {
			return "写入失败：" + err.Error(), false
		}
		return "已写入 " + p, true

	case "search_files":
		root, pattern := get("path"), get("pattern")
		var hits []string
		_ = filepath.Walk(root, func(p string, fi os.FileInfo, err error) error {
			if err != nil || fi == nil {
				return nil
			}
			if len(hits) >= 200 {
				return io.EOF
			}
			if ok, _ := filepath.Match(pattern, fi.Name()); ok {
				hits = append(hits, p)
			}
			return nil
		})
		if len(hits) == 0 {
			return "没找到匹配的文件", true
		}
		return strings.Join(hits, "\n"), true

	case "screenshot":
		r := b.agent.screenshot()
		return r.Text, r.OK

	case "system_info":
		r := b.agent.sysinfo()
		return r.Text, r.OK

	case "open_path":
		r := b.agent.runDirect(openCmd(get("path")))
		return r.Text, r.OK

	case "http_fetch":
		return httpFetchText(get("url"))

	case "skill_list":
		return listSkills(b.skillsDir())

	case "skill_read":
		return readSkill(b.skillsDir(), get("name"))
	}
	return "没有这个工具：" + name, false
}

func openCmd(p string) string {
	if p == "" {
		return "echo none"
	}
	return fmt.Sprintf(`start "" "%s"`, p)
}

func (b *Brain) skillsDir() string {
	if b.skills != "" {
		if fi, err := os.Stat(b.skills); err == nil && fi.IsDir() {
			return b.skills
		}
	}
	if d := filepath.Join(exeDir(), "skills"); d != "" {
		if fi, err := os.Stat(d); err == nil && fi.IsDir() {
			return d
		}
	}
	home, _ := os.UserHomeDir()
	d := filepath.Join(home, ".steplink", "skills")
	_ = os.MkdirAll(d, 0o755)
	return d
}

func listSkills(dir string) (string, bool) {
	entries, err := os.ReadDir(dir)
	if err != nil || len(entries) == 0 {
		return "本机还没有装技能包（把技能文件夹放到 exe 旁边的 skills 目录里就会自动识别）", true
	}
	var sb strings.Builder
	for _, e := range entries {
		if e.IsDir() {
			sb.WriteString(e.Name() + "\n")
		}
	}
	if sb.Len() == 0 {
		return "本机还没有装技能包", true
	}
	return sb.String(), true
}

func readSkill(dir, name string) (string, bool) {
	name = strings.TrimSpace(name)
	if name == "" || strings.Contains(name, "..") {
		return "技能名不对", false
	}
	for _, f := range []string{"SKILL.md", "skill.md", "README.md"} {
		p := filepath.Join(dir, name, f)
		if raw, err := os.ReadFile(p); err == nil {
			return truncate(string(raw), 20000), true
		}
	}
	return "没有这个技能：" + name, false
}

var reTag = regexp.MustCompile(`(?s)<script.*?</script>|<style.*?</style>|<[^>]+>`)

func httpFetchText(url string) (string, bool) {
	if !strings.HasPrefix(url, "http://") && !strings.HasPrefix(url, "https://") {
		return "只支持 http/https 链接", false
	}
	cli := &http.Client{Timeout: 30 * time.Second}
	resp, err := cli.Get(url)
	if err != nil {
		return "抓取失败：" + err.Error(), false
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 2<<20))
	text := string(body)
	if strings.Contains(resp.Header.Get("Content-Type"), "json") {
		return truncate(text, 8000), true
	}
	text = reTag.ReplaceAllString(text, " ")
	text = regexp.MustCompile(`\s+`).ReplaceAllString(text, " ")
	return truncate(strings.TrimSpace(text), 8000), true
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "\n……（内容太长，已截断）"
}

/* ---------------- 主循环 ---------------- */

var brainSysPrompt = `你是运行在用户 Windows 电脑上的智能助手，能直接操作这台电脑。
原则：
1. 能动手就别只给建议，直接调用工具把事做完。
2. 一次只做一件明确的事，做完看结果，失败就换个办法再试，最多试三次。
3. 危险操作（删除大量文件、格式化、改系统设置）先说明再执行。
4. 不要编造执行结果；工具返回什么就说什么。
5. 最后用中文简短汇报：做了什么、结果如何、下一步建议。不要贴长日志。`

// Run 跑一轮对话：模型自己决定调哪些工具，直到给出最终答复
func (b *Brain) Run(session, text string, maxRounds int) (string, []Step, error) {
	if maxRounds <= 0 {
		maxRounds = 10
	}
	b.mu.Lock()
	hist := b.sessions[session]
	b.mu.Unlock()

	msgs := make([]map[string]interface{}, 0, len(hist)+4)
	msgs = append(msgs, map[string]interface{}{"role": "system", "content": brainSysPrompt})
	msgs = append(msgs, hist...)
	msgs = append(msgs, map[string]interface{}{"role": "user", "content": text})

	var steps []Step
	tools := b.toolDefs()
	ctx := context.Background()

	for i := 0; i < maxRounds; i++ {
		reply, calls, err := b.callModel(ctx, msgs, tools)
		if err != nil {
			return "", steps, err
		}
		if len(calls) > 0 && strings.TrimSpace(reply) != "" {
			steps = append(steps, Step{Type: "think", Title: "思考", Detail: reply, OK: true})
		}
		if len(calls) == 0 {
			b.appendHistory(session, map[string]interface{}{"role": "user", "content": text},
				map[string]interface{}{"role": "assistant", "content": reply})
			return strings.TrimSpace(reply), steps, nil
		}
		// 带上模型的工具调用意图
		msgs = append(msgs, map[string]interface{}{
			"role": "assistant", "content": reply, "tool_calls": calls,
		})
		for _, c := range calls {
			var args map[string]interface{}
			_ = json.Unmarshal([]byte(c.Function.Arguments), &args)
			if args == nil {
				args = map[string]interface{}{}
			}
			out, ok := b.runTool(c.Function.Name, args)
			steps = append(steps, Step{
				Type: "tool", Title: toolTitle(c.Function.Name, args),
				Detail: truncate(out, 2000), OK: ok,
			})
			msgs = append(msgs, map[string]interface{}{
				"role": "tool", "tool_call_id": c.ID, "name": c.Function.Name,
				"content": truncate(out, 12000),
			})
		}
	}
	// 轮数用尽：让它用现有信息收尾
	msgs = append(msgs, map[string]interface{}{
		"role": "user", "content": "步骤已经够多了，用现有结果给我一个最终答复，不要再调用工具。",
	})
	reply, _, err := b.callModel(ctx, msgs, nil)
	if err != nil {
		return "", steps, err
	}
	b.appendHistory(session, map[string]interface{}{"role": "user", "content": text},
		map[string]interface{}{"role": "assistant", "content": reply})
	return reply, steps, nil
}

func (b *Brain) appendHistory(session string, items ...map[string]interface{}) {
	b.mu.Lock()
	defer b.mu.Unlock()
	h := append(b.sessions[session], items...)
	if len(h) > 60 {
		h = h[len(h)-60:]
	}
	b.sessions[session] = h
	b.save()
}

// Reset 清掉某个会话的记忆
func (b *Brain) Reset(session string) {
	b.mu.Lock()
	delete(b.sessions, session)
	b.mu.Unlock()
	b.save()
}

func toolTitle(name string, args map[string]interface{}) string {
	s := func(k string) string {
		if v, ok := args[k].(string); ok {
			return v
		}
		return ""
	}
	switch name {
	case "run_shell":
		return "执行命令：" + truncate(s("cmd"), 120)
	case "list_dir":
		return "列目录：" + s("path")
	case "read_file":
		return "读文件：" + s("path")
	case "write_file":
		return "写文件：" + s("path")
	case "search_files":
		return "搜索文件：" + s("pattern")
	case "screenshot":
		return "截屏"
	case "system_info":
		return "查看电脑状态"
	case "open_path":
		return "打开：" + s("path")
	case "http_fetch":
		return "抓取网页：" + truncate(s("url"), 100)
	case "skill_list":
		return "查看技能包"
	case "skill_read":
		return "读技能：" + s("name")
	}
	return name
}

// Available 大脑是否可用（配了 key）
func (b *Brain) Available() bool {
	_, key, _ := b.getCfg()
	return strings.TrimSpace(key) != ""
}

// 让 Windows 下启动程序时别弹黑框（在其他文件里已定义 hideWindow）
var _ = exec.Command
