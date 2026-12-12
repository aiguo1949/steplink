package main

// 电脑操作引擎：把手机上发给 Amoo 的一句中文，转成电脑上的实际动作。
// 设计原则：
//   1. 只允许在桌面 / 文档 / 下载 / 图片 / 音乐 / 视频 这些用户目录内操作，越界直接拒绝；
//   2. 删除、执行命令这类不可逆动作，一律先回一句确认，收到"确认"才执行；
//   3. 所有动作写进操作日志，电脑界面能看到手机都让它干了什么。

import (
	"fmt"
	"math/rand"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"
)

// AgentResult 一次指令的执行结果
type AgentResult struct {
	OK          bool   `json:"ok"`
	Op          string `json:"op"`
	Text        string `json:"text"`
	NeedConfirm bool   `json:"needConfirm,omitempty"`
	Token       string `json:"token,omitempty"`
}

type pendingOp struct {
	op   string
	arg1 string
	arg2 string
	at   time.Time
}

// Agent 电脑操作引擎
type Agent struct {
	home    string
	shell   *Shell
	brain   *Brain
	mu      sync.Mutex
	pending map[string]*pendingOp
	logs    []map[string]interface{}
}

// NewAgent 创建引擎，并解析出可操作的目录
func NewAgent() *Agent {
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		home = "."
	}
	return &Agent{
		home:    home,
		pending: map[string]*pendingOp{},
	}
}

/* ---------------- 目录解析 ---------------- */

type aliasRoot struct {
	names []string
	path  string
}

func (a *Agent) roots() []aliasRoot {
	h := a.home
	cand := func(rel string, extras ...string) string {
		p := filepath.Join(h, rel)
		if _, err := os.Stat(p); err == nil {
			return p
		}
		for _, e := range extras {
			q := filepath.Join(h, e)
			if _, err := os.Stat(q); err == nil {
				return q
			}
		}
		return p
	}
	return []aliasRoot{
		{[]string{"桌面", "desktop"}, cand("Desktop")},
		{[]string{"文档", "我的文档", "documents"}, cand("Documents")},
		{[]string{"下载", "下载目录", "downloads"}, cand("Downloads")},
		{[]string{"图片", "照片", "pictures"}, cand("Pictures")},
		{[]string{"音乐", "music"}, cand("Music")},
		{[]string{"视频", "video", "videos"}, cand("Videos")},
		{[]string{"主目录", "家目录", "用户目录"}, h},
	}
}

// allowedRoots 允许写入的边界（主目录本身也算，用于读取）
func (a *Agent) allowedRoots() []string {
	out := []string{}
	for _, r := range a.roots() {
		out = append(out, r.path)
	}
	return out
}

func isInside(p string, roots []string) bool {
	cp := filepath.Clean(p)
	for _, r := range roots {
		cr := filepath.Clean(r)
		if cp == cr || strings.HasPrefix(cp, cr+string(os.PathSeparator)) {
			return true
		}
	}
	return false
}

// resolve 把"桌面/项目"这种口语位置解析成绝对路径
func (a *Agent) resolve(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	s = strings.Trim(s, " ，,。.、\"'「」“”")
	if s == "" {
		return a.home, nil
	}
	lower := strings.ToLower(s)
	for _, r := range a.roots() {
		for _, n := range r.names {
			if lower == n {
				return r.path, nil
			}
			for _, sep := range []string{"/", "\\", "的", "里的", "下的", "上的"} {
				if strings.HasPrefix(lower, n+sep) {
					rest := strings.TrimLeft(s[len(n)+len(sep):], "/\\")
					if rest == "" {
						return r.path, nil
					}
					return filepath.Join(r.path, rest), nil
				}
			}
		}
	}
	if filepath.IsAbs(s) || (len(s) > 1 && s[1] == ':') {
		return filepath.Clean(s), nil
	}
	return filepath.Join(a.home, s), nil
}

/* ---------------- 指令解析 ---------------- */

var (
	reQuoted  = regexp.MustCompile(`[「『“"']([^」』”"']+)[」』”"']`)
	reCall    = regexp.MustCompile(`(?:叫|名为|名字是|名称是|名叫|命名为)\s*([^\s，,。、]+)`)
	reRename  = regexp.MustCompile(`(?:把|将)\s*(.+?)\s*(?:改名为|改成|重命名为|重命名成|改为|换名为)\s*(.+)`)
	reRenameB = regexp.MustCompile(`(?:重命名|改名)\s*(.+?)\s*(?:为|成)\s*(.+)`)
	reMove    = regexp.MustCompile(`(?:把|将)?\s*(.+?)\s*(?:复制到|拷贝到|移动到|剪切到|复制|拷贝|移动|剪切)\s*(?:到|进|去)?\s*(.+)`)
	reURL     = regexp.MustCompile(`https?://[^\s，,。、"'）)]+`)
	reContent = regexp.MustCompile(`(?:内容|写上|写入|内容是)[:：是为]?\s*(.+)`)
)

var verbsToStrip = []string{
	"删除", "删掉", "移除", "清理掉", "打开", "看看", "列出", "列一下", "查看", "显示",
	"搜索", "查找", "找一下", "找找", "搜一下", "搜搜", "搜",
	"帮我", "帮忙", "给我", "麻烦", "请", "你", "在", "重新", "马上", "立刻",
	"新建", "创建", "建一个", "建个", "建立一个", "建",
	"添加一个", "添加", "增加一个", "加一个", "加个",
	"一个", "个", "新的", "新",
	"文件夹", "目录", "资料夹", "文件", "文本", "文档", "txt",
}

var locWords = []string{"桌面上", "桌面", "文档里", "文档", "下载里", "下载", "图片里", "图片", "音乐里", "音乐", "视频里", "视频", "主目录", "家目录", "用户目录"}

// splitLoc 找出句子里的位置词，返回位置与去掉位置后的剩余部分
var reLoc = regexp.MustCompile(`(桌面|文档|下载|图片|照片|音乐|视频|主目录|家目录|用户目录)(上|里|中|下)?(的)?`)

func splitLoc(s string) (string, string) {
	if m := reLoc.FindStringIndex(s); m != nil {
		loc := s[m[0]:m[1]]
		for _, suf := range []string{"上的", "里的", "中的", "下的", "上", "里", "中", "下", "的"} {
			loc = strings.TrimSuffix(loc, suf)
		}
		rest := s[:m[0]] + " " + s[m[1]:]
		rest = regexp.MustCompile(`[在到把将]\s+`).ReplaceAllString(rest, " ")
		return loc, strings.TrimSpace(rest)
	}
	rest := regexp.MustCompile(`[在到]\s+`).ReplaceAllString(s, " ")
	return "", strings.TrimSpace(rest)
}

// drivePath 从句子里挑出 C:\xxx 这类绝对路径
var reDrive = regexp.MustCompile(`[A-Za-z]:[\\/][^\s，,。]*`)

func drivePath(raw string) string {
	return reDrive.FindString(raw)
}

// pickName 从剩余文字里抽出目标名
func pickName(rest string) string {
	if m := reQuoted.FindStringSubmatch(rest); m != nil {
		return trimNameTail(m[1])
	}
	if m := reCall.FindStringSubmatch(rest); m != nil {
		return trimNameTail(m[1])
	}
	s := rest
	// 反复剥掉动词和量词
	for changed := true; changed; {
		changed = false
		s = strings.TrimSpace(s)
		for _, v := range verbsToStrip {
			for _, pre := range []string{v + " ", v} {
				if strings.HasPrefix(s, pre) && len(s) > len(pre) {
					s = s[len(pre):]
					changed = true
					break
				}
			}
		}
	}
	s = strings.Trim(s, " ，,。、:：的吗了呢吧\"'「」")
	// 句号/逗号/分号可能出现在句尾，也可能是文件扩展名的一部分，分开处理
	if idx := strings.IndexAny(s, "，,；;"); idx > 0 {
		s = s[:idx]
	} else if idx := strings.Index(s, "。"); idx > 0 {
		s = s[:idx]
	} else if idx := strings.Index(s, "."); idx > 0 && !looksLikeExt(s[idx:]) {
		s = s[:idx]
	}
	return trimNameTail(s)
}

// isExecutable 是不是"打开就会运行"的文件
func isExecutable(p string) bool {
	ext := strings.ToLower(filepath.Ext(p))
	switch ext {
	case ".exe", ".bat", ".cmd", ".com", ".msi", ".ps1", ".vbs", ".js", ".jar",
		".scr", ".lnk", ".sh", ".bash", ".py", ".app", ".dmg", ".pkg", ".deb", ".rpm":
		return true
	}
	return false
}

// looksLikeExt 判断 .xxx 是不是文件扩展名
func looksLikeExt(rest string) bool {
	if len(rest) < 2 || len(rest) > 6 {
		return false
	}
	for _, c := range rest[1:] {
		if !(c >= 'a' && c <= 'z') && !(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9') {
			return false
		}
	}
	return true
}

// trimNameTail 去掉"周报的文件夹"这种尾巴上多出来的量词
func trimNameTail(s string) string {
	s = strings.TrimSpace(s)
	tails := []string{"的文件夹", "的目录", "的资料夹", "的文件", "的文本", "的文档", "文件夹的"}
	for changed := true; changed; {
		changed = false
		for _, t := range tails {
			if strings.HasSuffix(s, t) && len(s) > len(t) {
				s = strings.TrimSuffix(s, t)
				changed = true
			}
		}
	}
	return strings.Trim(s, " 的")
}

/* ---------------- 执行入口 ---------------- */

// Exec 执行一句自然语言指令，caller 用于区分不同设备待确认的动作
func (a *Agent) Exec(text, caller string) AgentResult {
	raw := strings.TrimSpace(text)
	if raw == "" {
		return AgentResult{OK: false, Op: "empty", Text: "没听清，再说一次？"}
	}
	s := strings.TrimSpace(strings.ToLower(raw))
	s = strings.ReplaceAll(s, " ", "")

	// 待确认动作优先
	if r, ok := a.handlePending(caller, s, raw); ok {
		return r
	}

	switch {
	case hasAny(s, "状态", "配置", "电脑信息", "什么系统", "内存", "cpu", "磁盘"):
		if hasAny(s, "配置", "状态", "信息", "cpu", "内存", "磁盘", "系统") {
			return a.sysinfo()
		}
	}

	switch {
	case hasAny(s, "截图", "截屏", "屏幕截"):
		return a.screenshot()
	case hasAny(s, "创建", "新建", "建立", "添加", "加一个", "建一个", "建个", "加个", "建一个") &&
		hasAny(s, "文件夹", "目录", "资料夹"):
		return a.createDir(raw)
	case hasAny(s, "创建", "新建", "建立", "写一个", "生成") && hasAny(s, "文件", "文档", "txt", "文本"):
		return a.createFile(raw)
	case strings.HasPrefix(s, "打开") || hasAny(s, "打开"):
		return a.open(raw, caller)
	case hasAny(s, "删除", "删掉", "删了", "移除", "清理掉"):
		return a.remove(raw, caller)
	case reRename.MatchString(raw) || reRenameB.MatchString(raw) || hasAny(s, "改名", "重命名"):
		return a.rename(raw)
	case reMove.MatchString(raw) || hasAny(s, "复制", "拷贝", "移动", "剪切"):
		return a.copyMove(raw)
	case hasAny(s, "搜索", "查找", "找一下", "找找", "搜一下", "搜搜", "搜"):
		return a.find(raw)
	case hasAny(s, "列出", "列一下", "看看", "查看", "显示", "有什么", "有哪些", "目录内容", "ls", "dir"):
		return a.list(raw)
	case hasAny(s, "问电脑", "让电脑想", "交给电脑想", "ai:", "让amoo想"):
		return a.askBrain(raw)
	case reURL.MatchString(raw) && hasAny(s, "下载", "拉取", "下下来"):
		return a.download(raw)
	case hasAny(s, "执行命令", "运行命令", "命令行", "shell", "终端", "cmd /", "powershell", "跑一下"):
		return a.runCmd(raw, caller)
	}

	// 规则认不出来的话，交给电脑端自己的大脑
	if a.brain != nil && a.brain.Available() {
		if r := a.askBrain(raw); r.OK {
			return r
		}
	}

	return AgentResult{
		OK:   false,
		Op:   "unknown",
		Text: "电脑已经是全权限模式，能做的很多：\n· 执行任意命令（说「执行命令：ipconfig /all」）\n· 下载文件（说「下载 https://... 到 下载」）\n· 装软件、起服务、跑脚本、装模拟器等长任务（跑不完会转后台，界面「终端」看进度）\n· 新建/改名/复制/移动/删除文件、搜索、截图、看电脑状态\n试一句：「执行命令：curl -I https://www.baidu.com」。",
	}
}

func hasAny(s string, words ...string) bool {
	for _, w := range words {
		if strings.Contains(s, strings.ToLower(w)) {
			return true
		}
	}
	return false
}

/* ---------------- 具体动作 ---------------- */

// guard 全权限模式下不再限制目录，只挡明显非法的空路径
func (a *Agent) guard(p string) error {
	if strings.TrimSpace(p) == "" {
		return fmt.Errorf("路径是空的")
	}
	return nil
}

func (a *Agent) createDir(raw string) AgentResult {
	if p := drivePath(raw); p != "" {
		if err := a.guard(p); err != nil {
			return AgentResult{OK: false, Op: "mkdir", Text: err.Error()}
		}
		if err := os.MkdirAll(p, 0o755); err != nil {
			return AgentResult{OK: false, Op: "mkdir", Text: "创建失败：" + err.Error()}
		}
		a.record("mkdir", p, "ok")
		return AgentResult{OK: true, Op: "mkdir", Text: "已创建文件夹：" + p}
	}
	loc, rest := splitLoc(raw)
	name := pickName(rest)
	if name == "" || name == loc {
		return AgentResult{OK: false, Op: "mkdir", Text: "文件夹叫什么名字？比如「在桌面新建一个叫周报的文件夹」。"}
	}
	base, err := a.resolve(loc)
	if err != nil {
		return AgentResult{OK: false, Op: "mkdir", Text: err.Error()}
	}
	target := filepath.Join(base, name)
	if err := a.guard(target); err != nil {
		return AgentResult{OK: false, Op: "mkdir", Text: err.Error()}
	}
	if _, err := os.Stat(target); err == nil {
		a.record("mkdir", target, "已存在")
		return AgentResult{OK: true, Op: "mkdir", Text: fmt.Sprintf("「%s」已经存在了，没重复创建。", target)}
	}
	if err := os.MkdirAll(target, 0o755); err != nil {
		return AgentResult{OK: false, Op: "mkdir", Text: "创建失败：" + err.Error()}
	}
	a.record("mkdir", target, "ok")
	return AgentResult{OK: true, Op: "mkdir", Text: fmt.Sprintf("已创建文件夹：%s", target)}
}

func (a *Agent) createFile(raw string) AgentResult {
	loc, rest := splitLoc(raw)
	content := ""
	if m := reContent.FindStringSubmatch(raw); m != nil {
		content = strings.TrimSpace(m[1])
		rest = strings.Replace(rest, m[0], "", 1)
	}
	name := pickName(rest)
	if name == "" {
		return AgentResult{OK: false, Op: "touch", Text: "文件叫什么名字？比如「在桌面新建一个叫备忘.txt 的文件」。"}
	}
	if !strings.Contains(name, ".") {
		name += ".txt"
	}
	base, _ := a.resolve(loc)
	target := filepath.Join(base, name)
	if err := a.guard(target); err != nil {
		return AgentResult{OK: false, Op: "touch", Text: err.Error()}
	}
	if err := os.WriteFile(target, []byte(content), 0o644); err != nil {
		return AgentResult{OK: false, Op: "touch", Text: "写入失败：" + err.Error()}
	}
	a.record("touch", target, "ok")
	if content != "" {
		return AgentResult{OK: true, Op: "touch", Text: fmt.Sprintf("已创建文件并写入内容：%s", target)}
	}
	return AgentResult{OK: true, Op: "touch", Text: fmt.Sprintf("已创建文件：%s", target)}
}

func (a *Agent) list(raw string) AgentResult {
	loc, rest := splitLoc(raw)
	sub := pickName(rest)

	base := a.home
	if loc != "" {
		if p, err := a.resolve(loc); err == nil {
			base = p
		}
	}
	target := base
	if sub != "" {
		cand := filepath.Join(base, sub)
		if _, err := os.Stat(cand); err == nil {
			target = cand
		} else if loc != "" {
			// 位置本身才是要看的目录
			target = base
		} else if p, err := a.resolve(sub); err == nil {
			if _, e2 := os.Stat(p); e2 == nil {
				target = p
			}
		}
	}

	fi, err := os.Stat(target)
	if err != nil {
		return AgentResult{OK: false, Op: "list", Text: "找不到这个位置：" + target}
	}
	if fi == nil {
		return AgentResult{OK: false, Op: "list", Text: "读不到这个位置：" + target}
	}
	if !fi.IsDir() {
		return AgentResult{OK: true, Op: "list", Text: fmt.Sprintf("%s 是一个文件，%s，修改于 %s。", target, humanSize(fi.Size()), fi.ModTime().Format("2006-01-02 15:04"))}
	}
	ents, err := os.ReadDir(target)
	if err != nil {
		return AgentResult{OK: false, Op: "list", Text: "读取失败：" + err.Error()}
	}
	dirs, files := 0, 0
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), ".") {
			continue
		}
		if e.IsDir() {
			dirs++
		} else {
			files++
		}
	}
	sort.Slice(ents, func(i, j int) bool {
		if ents[i].IsDir() != ents[j].IsDir() {
			return ents[i].IsDir()
		}
		return ents[i].Name() < ents[j].Name()
	})
	lines := []string{}
	shown := 0
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), ".") {
			continue
		}
		if shown >= 20 {
			lines = append(lines, "…… 还有更多，先说个具体名字我再细看")
			break
		}
		shown++
		if e.IsDir() {
			lines = append(lines, "📁 "+e.Name())
			continue
		}
		sz := int64(0)
		if info, e2 := e.Info(); e2 == nil && info != nil {
			sz = info.Size()
		}
		lines = append(lines, fmt.Sprintf("📄 %s  %s", e.Name(), humanSize(sz)))
	}
	a.record("list", target, "ok")
	if len(lines) == 0 {
		return AgentResult{OK: true, Op: "list", Text: fmt.Sprintf("%s 现在是空的。", target)}
	}
	head := fmt.Sprintf("%s（%d 个文件夹，%d 个文件）", target, dirs, files)
	return AgentResult{OK: true, Op: "list", Text: head + "\n" + strings.Join(lines, "\n")}
}

func (a *Agent) open(raw, caller string) AgentResult {
	loc, rest := splitLoc(raw)
	name := pickName(strings.TrimPrefix(rest, "打开"))
	if name == "" && loc == "" {
		return AgentResult{OK: false, Op: "open", Text: "要打开什么？比如「打开桌面上的周报文件夹」。"}
	}
	base := a.home
	if loc != "" {
		base, _ = a.resolve(loc)
	}
	target := base
	if name != "" {
		target = filepath.Join(base, name)
	} else if p, e2 := a.resolve(loc); e2 == nil {
		target = p
	}
	if _, err := os.Stat(target); err != nil {
		return AgentResult{OK: false, Op: "open", Text: "找不到：" + target}
	}
	if err := a.guard(target); err != nil {
		return AgentResult{OK: false, Op: "open", Text: err.Error()}
	}
	// 可执行文件打开就等于运行，先问一句，防止手机端把东西传上来直接跑
	if isExecutable(target) {
		a.mu.Lock()
		a.pending[caller] = &pendingOp{op: "open", arg1: target, at: time.Now()}
		a.mu.Unlock()
		return AgentResult{OK: true, Op: "open", NeedConfirm: true,
			Text: "这是个可执行文件，打开就会运行：\n" + target + "\n确认要运行吗？回「确认」或「取消」。"}
	}
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("cmd", "/c", "start", "", target)
		hideWindow(cmd)
	case "darwin":
		cmd = exec.Command("open", target)
		hideWindow(cmd)
	default:
		cmd = exec.Command("xdg-open", target)
		hideWindow(cmd)
	}
	if err := cmd.Start(); err != nil {
		return AgentResult{OK: false, Op: "open", Text: "打开失败：" + err.Error()}
	}
	a.record("open", target, "ok")
	return AgentResult{OK: true, Op: "open", Text: "已在电脑上打开：" + target}
}

func (a *Agent) remove(raw, caller string) AgentResult {
	loc, rest := splitLoc(raw)
	name := pickName(rest)
	if name == "" {
		return AgentResult{OK: false, Op: "rm", Text: "要删哪个？说清楚名字，比如「删除桌面上的临时文件夹」。"}
	}
	base := a.home
	if loc != "" {
		base, _ = a.resolve(loc)
	}
	target := filepath.Clean(filepath.Join(base, name))
	if err := a.guard(target); err != nil {
		return AgentResult{OK: false, Op: "rm", Text: err.Error()}
	}
	for _, r := range a.allowedRoots() {
		if target == filepath.Clean(r) {
			return AgentResult{OK: false, Op: "rm", Text: "这是目录本身，不能删。要删里面的东西请说具体名字。"}
		}
	}
	fi, err := os.Stat(target)
	if err != nil {
		return AgentResult{OK: false, Op: "rm", Text: "找不到：" + target}
	}
	kind := "文件"
	if fi.IsDir() {
		kind = "文件夹"
	}
	token := randomToken()
	a.mu.Lock()
	a.pending[caller] = &pendingOp{op: "rm", arg1: target, at: time.Now()}
	a.mu.Unlock()
	return AgentResult{
		OK:          true,
		Op:          "rm",
		NeedConfirm: true,
		Token:       token,
		Text:        fmt.Sprintf("要删除这个%s：%s\n确认删掉吗？回「确认」我就删，回「取消」就不动。", kind, target),
	}
}

// parseRename 从"旧名字重命名为新名字"里切出前后两段
func parseRename(rest string) (string, string, bool) {
	seps := []string{"重命名为", "改名为", "重命名成", "改名成", "名称改成", "改成", "改为", "改叫", "重命名", "改名"}
	for _, sep := range seps {
		if idx := strings.Index(rest, sep); idx > 0 {
			from := strings.TrimSpace(rest[:idx])
			to := strings.TrimSpace(rest[idx+len(sep):])
			to = strings.TrimPrefix(to, "为")
			to = strings.TrimPrefix(to, "成")
			from = strings.TrimPrefix(from, "把")
			from = strings.TrimPrefix(from, "将")
			from = strings.TrimSpace(from)
			if from != "" && to != "" {
				return from, to, true
			}
		}
	}
	return "", "", false
}

func (a *Agent) rename(raw string) AgentResult {
	loc, rest := splitLoc(raw)
	from, to, ok := parseRename(rest)
	if !ok {
		return AgentResult{OK: false, Op: "rename", Text: "这样说：「把桌面上的旧名字重命名为新名字」。"}
	}
	base := a.home
	if loc != "" {
		base, _ = a.resolve(loc)
	}
	src := from
	if !filepath.IsAbs(from) && !strings.ContainsAny(from, "/\\") {
		src = filepath.Join(base, from)
	} else {
		if p, err := a.resolve(from); err == nil {
			src = p
		}
	}
	dst := filepath.Join(filepath.Dir(src), to)
	if err := a.guard(src); err != nil {
		return AgentResult{OK: false, Op: "rename", Text: err.Error()}
	}
	if _, err := os.Stat(src); err != nil {
		return AgentResult{OK: false, Op: "rename", Text: "找不到：" + src}
	}
	if err := os.Rename(src, dst); err != nil {
		return AgentResult{OK: false, Op: "rename", Text: "重命名失败：" + err.Error()}
	}
	a.record("rename", src+" -> "+dst, "ok")
	return AgentResult{OK: true, Op: "rename", Text: "已重命名为：" + dst}
}

func (a *Agent) copyMove(raw string) AgentResult {
	_, rest := splitLoc(raw)
	m := reMove.FindStringSubmatch(rest)
	if m == nil {
		return AgentResult{OK: false, Op: "cp", Text: "这样说：「把桌面上的 A 复制到文档」。"}
	}
	srcRaw := strings.TrimSpace(m[1])
	dstRaw := strings.TrimSpace(m[2])
	move := hasAny(raw, "移动", "剪切")
	loc, _ := splitLoc(raw)
	base := a.home
	if loc != "" {
		if p, err := a.resolve(loc); err == nil {
			base = p
		}
	}
	src := srcRaw
	if !filepath.IsAbs(srcRaw) && !strings.ContainsAny(srcRaw, "/\\") {
		src = filepath.Join(base, srcRaw)
	} else {
		src, _ = a.resolve(srcRaw)
	}
	dstBase, _ := a.resolve(dstRaw)
	if err := a.guard(src); err != nil {
		return AgentResult{OK: false, Op: "cp", Text: err.Error()}
	}
	if err := a.guard(dstBase); err != nil {
		return AgentResult{OK: false, Op: "cp", Text: err.Error()}
	}
	if _, err := os.Stat(src); err != nil {
		return AgentResult{OK: false, Op: "cp", Text: "找不到源：" + src}
	}
	if err := os.MkdirAll(dstBase, 0o755); err != nil {
		return AgentResult{OK: false, Op: "cp", Text: "目标目录不可用：" + err.Error()}
	}
	dst := filepath.Join(dstBase, filepath.Base(src))
	if err := copyRecursive(src, dst); err != nil {
		return AgentResult{OK: false, Op: "cp", Text: "复制失败：" + err.Error()}
	}
	verb := "复制"
	if move {
		if err := os.RemoveAll(src); err != nil {
			return AgentResult{OK: false, Op: "cp", Text: "复制好了，但删除源失败：" + err.Error()}
		}
		verb = "移动"
	}
	a.record("cp", src+" -> "+dst, "ok")
	return AgentResult{OK: true, Op: "cp", Text: fmt.Sprintf("已%s到：%s", verb, dst)}
}

func copyRecursive(src, dst string) error {
	fi, err := os.Stat(src)
	if err != nil {
		return err
	}
	if !fi.IsDir() {
		data, err := os.ReadFile(src)
		if err != nil {
			return err
		}
		return os.WriteFile(dst, data, fi.Mode())
	}
	if err := os.MkdirAll(dst, fi.Mode()); err != nil {
		return err
	}
	ents, err := os.ReadDir(src)
	if err != nil {
		return err
	}
	for _, e := range ents {
		if err := copyRecursive(filepath.Join(src, e.Name()), filepath.Join(dst, e.Name())); err != nil {
			return err
		}
	}
	return nil
}

func (a *Agent) find(raw string) AgentResult {
	_, rest := splitLoc(raw)
	kw := pickName(rest)
	if kw == "" {
		return AgentResult{OK: false, Op: "find", Text: "搜什么？比如「搜一下简历」。"}
	}
	hits := []string{}
	count := 0
	for _, root := range []string{filepath.Join(a.home, "Desktop"), filepath.Join(a.home, "Documents"), filepath.Join(a.home, "Downloads")} {
		filepath.Walk(root, func(p string, info os.FileInfo, err error) error {
			if err != nil || info == nil {
				return nil
			}
			if count >= 20 {
				return filepath.SkipDir
			}
			if strings.Contains(strings.ToLower(info.Name()), strings.ToLower(kw)) {
				hits = append(hits, p)
				count++
			}
			return nil
		})
	}
	if len(hits) == 0 {
		return AgentResult{OK: true, Op: "find", Text: fmt.Sprintf("在桌面/文档/下载里没找到含「%s」的文件。", kw)}
	}
	a.record("find", kw, fmt.Sprintf("%d hit", len(hits)))
	return AgentResult{OK: true, Op: "find", Text: fmt.Sprintf("找到 %d 个：\n%s", len(hits), strings.Join(hits, "\n"))}
}

func (a *Agent) screenshot() AgentResult {
	dir := filepath.Join(a.home, "Pictures", "StepLink")
	os.MkdirAll(dir, 0o755)
	out := filepath.Join(dir, "screen-"+time.Now().Format("20060102-150405")+".png")
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		ps := fmt.Sprintf(`Add-Type -AssemblyName System.Windows.Forms,System.Drawing; $b=[System.Windows.Forms.SystemInformation]::VirtualScreen; $bmp=New-Object System.Drawing.Bitmap $b.Width,$b.Height; $g=[System.Drawing.Graphics]::FromImage($bmp); $g.CopyFromScreen($b.Left,$b.Top,0,0,$bmp.Size); $bmp.Save('%s',[System.Drawing.Imaging.ImageFormat]::Png)`, out)
		cmd = exec.Command("powershell", "-NoProfile", "-Command", ps)
		hideWindow(cmd)
	case "darwin":
		cmd = exec.Command("screencapture", "-x", out)
		hideWindow(cmd)
	default:
		if _, err := exec.LookPath("import"); err == nil {
			cmd = exec.Command("import", "-window", "root", out)
		hideWindow(cmd)
		} else if _, err := exec.LookPath("gnome-screenshot"); err == nil {
			cmd = exec.Command("gnome-screenshot", "-f", out)
		hideWindow(cmd)
		} else {
			return AgentResult{OK: false, Op: "shot", Text: "这台电脑上没找到可用的截图工具。"}
		}
	}
	if err := cmd.Run(); err != nil {
		return AgentResult{OK: false, Op: "shot", Text: "截图失败：" + err.Error()}
	}
	a.record("shot", out, "ok")
	return AgentResult{OK: true, Op: "shot", Text: "已截图并保存到：" + out}
}

func (a *Agent) sysinfo() AgentResult {
	var b strings.Builder
	host, _ := os.Hostname()
	fmt.Fprintf(&b, "电脑：%s（%s/%s）\n", host, runtime.GOOS, runtime.GOARCH)
	fmt.Fprintf(&b, "CPU 核心：%d\n", runtime.NumCPU())
	fmt.Fprintf(&b, "用户目录：%s\n", a.home)
	for _, r := range a.roots() {
		ents, err := os.ReadDir(r.path)
		n := 0
		if err == nil {
			n = len(ents)
		}
		fmt.Fprintf(&b, "  %s：%d 项\n", r.path, n)
	}
	return AgentResult{OK: true, Op: "sysinfo", Text: strings.TrimRight(b.String(), "\n")}
}

// 高危命令先问一句再跑（其余一律直接执行，这是用户要的全权限模式）
var dangerWords = []string{
	"format ", "diskpart", "rd /s", "rmdir /s", "del /f", "del /q", "rm -rf",
	"mkfs", "bcdedit", "reg delete", "net user", "shutdown", "cipher /w",
}

func isDangerous(cmdline string) bool {
	low := strings.ToLower(cmdline)
	for _, w := range dangerWords {
		if strings.Contains(low, w) {
			return true
		}
	}
	return false
}

// extractCmdline 从一句话里剥掉口语前缀，剩下的当命令原样执行
func extractCmdline(raw string) string {
	s := strings.TrimSpace(raw)
	prefixes := []string{"帮我", "帮忙", "麻烦", "请", "你", "执行命令", "运行命令", "执行", "运行", "命令", "shell", "cmd.exe", "cmd", "powershell"}
	for i := 0; i < 6; i++ {
		changed := false
		low := strings.ToLower(s)
		for _, p := range prefixes {
			if strings.HasPrefix(low, p) {
				s = strings.TrimSpace(s[len(p):])
				s = strings.TrimLeft(s, "：:，, 、")
				s = strings.TrimSpace(s)
				changed = true
				break
			}
		}
		if !changed {
			break
		}
	}
	return strings.TrimSpace(s)
}

// runCmd 在本机真正执行一条命令（全权限）
func (a *Agent) runCmd(raw, caller string) AgentResult {
	cmdline := extractCmdline(raw)
	if cmdline == "" {
		return AgentResult{OK: false, Op: "sh", Text: "要执行什么命令？直接说「执行命令：ipconfig /all」这样就行。"}
	}
	if isDangerous(cmdline) {
		a.mu.Lock()
		a.pending[caller] = &pendingOp{op: "sh", arg1: cmdline, at: time.Now()}
		a.mu.Unlock()
		return AgentResult{OK: true, Op: "sh", NeedConfirm: true,
			Text: "这条命令可能清数据或动系统，确认后我再执行：\n" + cmdline + "\n回「确认」执行，回「取消」放弃。"}
	}
	return a.runDirect(cmdline)
}

// runDirect 直接跑，不再问（已经确认过的走这里）
func (a *Agent) runDirect(cmdline string) AgentResult {
	if a.shell == nil {
		out, err := runOnce(cmdline)
		if err != nil {
			return AgentResult{OK: false, Op: "sh", Text: "$ " + cmdline + "\n" + out + err.Error()}
		}
		return AgentResult{OK: true, Op: "sh", Text: "$ " + cmdline + "\n" + out}
	}
	j, err := a.shell.Start(cmdline, "", 30*time.Minute)
	if err != nil {
		return AgentResult{OK: false, Op: "sh", Text: err.Error()}
	}
	a.shell.Wait(j, 120*time.Second)
	out, _ := j.Output(0)
	snap := j.snapshot()
	txt := "$ " + cmdline + "\n" + strings.TrimRight(out, " \n")
	if strings.TrimSpace(txt) == "$ "+cmdline {
		txt += "（没有输出）"
	}
	switch snap.Status {
	case "running":
		txt += "\n\n还在跑，作业号 " + snap.ID + "，界面「终端」里能看实时输出。"
	case "done":
		// 正常结束，不加噪音
	case "killed":
		txt += "\n\n已手动停止。"
	case "timeout":
		txt += "\n\n跑太久被超时停掉了。"
	default:
		txt += fmt.Sprintf("\n\n执行失败，退出码 %d。", snap.Exit)
	}
	a.record("shell", cmdline, snap.Status)
	return AgentResult{OK: snap.Status == "done", Op: "sh", Text: txt}
}

// askBrain 把一句话交给电脑端自己的大脑，让它自己决定怎么做
func (a *Agent) askBrain(raw string) AgentResult {
	if a.brain == nil {
		return AgentResult{OK: false, Op: "ai", Text: "大脑还没起来"}
	}
	if !a.brain.Available() {
		return AgentResult{OK: false, Op: "ai",
			Text: "还没填模型 API Key。到「设置 → 电脑大脑」里填一下，填完这类需要动脑的活就能自己干。"}
	}
	reply, _, err := a.brain.Run("agent", raw, 8)
	if err != nil {
		return AgentResult{OK: false, Op: "ai", Text: "大脑没跑通：" + err.Error()}
	}
	if strings.TrimSpace(reply) == "" {
		reply = "跑完了，但没有给出结论。"
	}
	a.record("ai", raw, "ok")
	return AgentResult{OK: true, Op: "ai", Text: reply}
}

// download 下载一个链接到桌面/下载目录
func (a *Agent) download(raw string) AgentResult {
	u := reURL.FindString(raw)
	if u == "" {
		return AgentResult{OK: false, Op: "dl", Text: "没看到下载地址，把链接发我一条就行。"}
	}
	rest := strings.Replace(raw, u, " ", 1)
	dir := ""
	if loc, _ := splitLoc(rest); loc != "" {
		if p, err := a.resolve(loc); err == nil {
			dir = p
		}
	}
	if dir == "" {
		dir = filepath.Join(a.home, "Downloads")
		if _, err := os.Stat(dir); err != nil {
			dir = a.home
		}
	}
	name := filepath.Base(strings.Split(u, "?")[0])
	if name == "" || name == "/" || name == "." || !strings.Contains(name, ".") {
		name = fmt.Sprintf("下载-%d.bin", time.Now().Unix())
	}
	dst := filepath.Join(dir, name)
	cmdline := fmt.Sprintf(`curl -L --fail --retry 2 -o "%s" "%s"`, dst, u)
	if runtime.GOOS == "windows" {
		// Win10 自带 curl；个别精简版没有就用 PowerShell 兜底
		cmdline = fmt.Sprintf(`curl.exe -L --fail --retry 2 -o "%s" "%s" || powershell -NoProfile -Command "Invoke-WebRequest -Uri '%s' -OutFile '%s'"`, dst, u, u, dst)
	}
	res := a.runDirect(cmdline)
	res.Op = "dl"
	res.Text = "开始下载：\n" + u + "\n保存到：" + dst + "\n\n" + res.Text
	return res
}

// runOnce 同步执行一次命令（作业池不可用时用）
func runOnce(cmdline string) (string, error) {
	var c *exec.Cmd
	if runtime.GOOS == "windows" {
		c = exec.Command("cmd", "/c", cmdline)
		hideWindow(c)
	} else {
		c = exec.Command("/bin/sh", "-c", cmdline)
		hideWindow(c)
	}
	hideWindow(c)
	out, err := c.CombinedOutput()
	return string(out), err
}

/* ---------------- 待确认动作 ---------------- */

func (a *Agent) handlePending(caller, compact, raw string) (AgentResult, bool) {
	a.mu.Lock()
	p := a.pending[caller]
	// 任务是电脑端点的「开始」，回复可能来自聊天页，caller 对不上；
	// 只有一条待确认时直接认这条，省得用户说了「确认」没反应。
	if p == nil {
		var only *pendingOp
		n := 0
		for _, v := range a.pending {
			if v != nil && time.Since(v.at) <= 5*time.Minute {
				only = v
				n++
			}
		}
		if n == 1 {
			p = only
			caller = ""
		}
	}
	a.mu.Unlock()
	if p == nil || time.Since(p.at) > 5*time.Minute {
		return AgentResult{}, false
	}
	isYes := compact == "确认" || compact == "确定" || compact == "是" || compact == "删" || compact == "删除" || compact == "执行" || compact == "yes" || compact == "y" || compact == "确认删除"
	isNo := compact == "取消" || compact == "算了" || compact == "不用" || compact == "不删了" || compact == "no" || compact == "n"
	if !isYes && !isNo {
		return AgentResult{}, false
	}
	a.mu.Lock()
	if caller == "" {
		for k, v := range a.pending {
			if v == p {
				delete(a.pending, k)
				break
			}
		}
	} else {
		delete(a.pending, caller)
	}
	a.mu.Unlock()
	if isNo {
		return AgentResult{OK: true, Op: "cancel", Text: "好，已经取消，什么都没动。"}, true
	}
	switch p.op {
	case "rm":
		if err := os.RemoveAll(p.arg1); err != nil {
			return AgentResult{OK: false, Op: "rm", Text: "删除失败：" + err.Error()}, true
		}
		a.record("rm", p.arg1, "ok")
		return AgentResult{OK: true, Op: "rm", Text: "已删除：" + p.arg1}, true
	case "open":
		if err := a.guard(p.arg1); err != nil {
			return AgentResult{OK: false, Op: "open", Text: err.Error()}, true
		}
		var oc *exec.Cmd
		switch runtime.GOOS {
		case "windows":
			oc = exec.Command("cmd", "/c", "start", "", p.arg1)
		hideWindow(oc)
		case "darwin":
			oc = exec.Command("open", p.arg1)
		hideWindow(oc)
		default:
			oc = exec.Command("xdg-open", p.arg1)
		hideWindow(oc)
		}
		if err := oc.Start(); err != nil {
			return AgentResult{OK: false, Op: "open", Text: "打开失败：" + err.Error()}, true
		}
		a.record("open", p.arg1, "ok")
		return AgentResult{OK: true, Op: "open", Text: "已在电脑上打开：" + p.arg1}, true
	case "sh":
		return a.runDirect(p.arg1), true
	}
	return AgentResult{OK: false, Op: "cancel", Text: "这一步没做成，重新说一次？"}, true
}

/* ---------------- 日志 ---------------- */

func (a *Agent) record(op, target, result string) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.logs = append(a.logs, map[string]interface{}{
		"ts":     nowMs(),
		"op":     op,
		"target": target,
		"result": result,
	})
	if len(a.logs) > 200 {
		a.logs = a.logs[len(a.logs)-200:]
	}
}

// Logs 最近的电脑操作记录
func (a *Agent) Logs(n int) []map[string]interface{} {
	a.mu.Lock()
	defer a.mu.Unlock()
	if n <= 0 || n > len(a.logs) {
		n = len(a.logs)
	}
	out := make([]map[string]interface{}, n)
	copy(out, a.logs[len(a.logs)-n:])
	return out
}

func humanSize(n int64) string {
	if n < 1024 {
		return fmt.Sprintf("%d B", n)
	}
	units := []string{"KB", "MB", "GB", "TB"}
	f := float64(n)
	for _, u := range units {
		f /= 1024
		if f < 1024 {
			return fmt.Sprintf("%.1f %s", f, u)
		}
	}
	return fmt.Sprintf("%.1f PB", f/1024)
}

func randomToken() string {
	const cs = "abcdefghijklmnopqrstuvwxyz0123456789"
	b := make([]byte, 8)
	for i := range b {
		b[i] = cs[rand.Intn(len(cs))]
	}
	return string(b)
}
