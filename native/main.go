package main

// StepLink 原生入口：一个 exe，按参数区分局域网 / 中转 / 外网穿透三种角色。

import (
	"bufio"
	"embed"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

//go:embed all:web
var webAssets embed.FS

const version = "1.0.79"

// 打包时用 -ldflags "-X main.defaultMode=relay" 派生不同用途的 exe
var defaultMode = "lan"

// 我们自己拉起来的界面窗口，退出时要把它一起关掉
var uiProc *os.Process

// uiPIDs 找出用我们独立配置目录跑着的浏览器进程
func uiPIDs(profile string) []string {
	if profile == "" || runtime.GOOS != "windows" {
		return nil
	}
	wmic := exec.Command("wmic", "process", "where",
		"name='msedge.exe' or name='chrome.exe'", "get", "ProcessId,CommandLine", "/format:list")
	hideWindow(wmic) // 窗口程序没有控制台，子进程不加这个每次都会弹一个黑框
	out, err := wmic.Output()
	if err != nil {
		return nil
	}
	var pids []string
	cur := ""
	for _, ln := range strings.Split(string(out), "\n") {
		t := strings.TrimSpace(ln)
		if strings.HasPrefix(t, "CommandLine=") {
			cur = t
			continue
		}
		if strings.HasPrefix(t, "ProcessId=") && cur != "" {
			pid := strings.TrimSpace(strings.TrimPrefix(t, "ProcessId="))
			if pid != "" && strings.Contains(strings.ToLower(cur), strings.ToLower(profile)) {
				pids = append(pids, pid)
			}
			cur = ""
		}
	}
	return pids
}

func killUIWindow() {
	if runtime.GOOS != "windows" {
		if p := uiProc; p != nil {
			_ = p.Kill()
		}
		return
	}
	// 1) 先按当初启动的那个进程收掉（连子进程一起）
	if p := uiProc; p != nil {
		tk := exec.Command("taskkill", "/F", "/T", "/PID", strconv.Itoa(p.Pid))
		hideWindow(tk)
		_ = tk.Run()
	}
	// 2) 浏览器同一份配置目录可能已经有实例在跑，这时上面那条杀的是转发器，
	//    真正显示窗口的是老进程，按命令行里的配置目录再找一遍
	for _, pid := range uiPIDs(uiProfileDir()) {
		tk := exec.Command("taskkill", "/F", "/T", "/PID", pid)
		hideWindow(tk)
		_ = tk.Run()
	}
}

// uiPIDsChecked 查界面窗口进程；第二个返回值表示“能不能查清楚”
func uiPIDsChecked(profile string) ([]string, bool) {
	if pids := uiPIDs(profile); len(pids) > 0 {
		return pids, true
	}
	// wmic 在精简版/新版 Windows 上可能没有，退到 tasklist
	tl := exec.Command("tasklist", "/fo", "csv", "/v")
	hideWindow(tl)
	out, err := tl.Output()
	if err != nil || len(out) == 0 {
		return nil, false
	}
	return nil, true // 能查、但确实没有我们的窗口进程
}

var uiPingAt int64 // 界面最后一次发心跳的时间（毫秒）

// startUiWatchdog 界面心跳超时就退出程序：
// 页面每 5 秒打一次 /api/ui/ping，20 秒没动静就认为窗口已经关了。
func startUiWatchdog() {
	atomic.StoreInt64(&uiPingAt, time.Now().UnixMilli())
	// 退出判断交给 server 的 UI 连接计数（WS 断开 6 秒就退），
	// 这里只保留心跳记录，不再用轮询式的窗口检查——那玩意在老机器上一卡就是几十秒。
}

// markUiPing 界面心跳
func markUiPing() { atomic.StoreInt64(&uiPingAt, time.Now().UnixMilli()) }

// watchUIWindow 盯着界面窗口：窗口一关，整个程序跟着退出
func watchUIWindow(profile string) {
	if nativeShell || profile == "" || runtime.GOOS != "windows" {
		return
	}
	// 中转端必须常驻：它的界面只是顺手打开的一个窗口，
	// 服务器上查不到窗口进程是常事，绝不能因此把自己关掉
	if defaultMode == "relay" {
		log.Printf("中转端常驻模式：不跟随界面窗口退出")
		return
	}
	go func() {
		time.Sleep(10 * time.Second) // 给窗口启动留点时间
		miss := 0
		blind := 0
		for {
			time.Sleep(4 * time.Second)
			pids, ok := uiPIDsChecked(profile)
			if !ok {
				// wmic/tasklist 都拿不到结果（服务器精简系统常见）：放弃这个判断，别误杀自己
				blind++
				if blind >= 5 {
					log.Printf("查不到界面进程（系统缺 wmic/tasklist），停止窗口监视")
					return
				}
				continue
			}
			blind = 0
			if len(pids) > 0 {
				miss = 0
				continue
			}
			miss++
			if miss >= 3 {
				log.Printf("界面窗口已关闭，程序退出")
				os.Exit(0)
			}
		}
	}()
}

// uiProfileDir 界面窗口用的独立配置目录
func uiProfileDir() string {
	base := os.Getenv("LOCALAPPDATA")
	if base == "" {
		return ""
	}
	return filepath.Join(base, "StepLink", "ui")
}

func openBrowser(u string) {
	if nativeShell {
		// 原生窗口模式下窗口归程序自己管，外链一律交给系统默认浏览器
		var c *exec.Cmd
		switch runtime.GOOS {
		case "windows":
			c = exec.Command("rundll32", "url.dll,FileProtocolHandler", u)
			hideWindow(c)
		case "darwin":
			c = exec.Command("open", u)
		default:
			c = exec.Command("xdg-open", u)
		}
		_ = c.Start()
		return
	}
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		// 优先用系统自带的 Edge / Chrome 开一个无地址栏独立窗口，看起来就像端内界面；
		// 都没有时退回系统默认浏览器。全程不依赖 WebView2 之类的第三方运行时。
		if exe, profile := findBrowser(); exe != "" {
			cmd = exec.Command(exe,
				"--app="+u,
				"--window-size=1280,860",
				"--user-data-dir="+profile,
				"--no-first-run",
				"--no-default-browser-check")
			if err := cmd.Start(); err == nil {
				uiProc = cmd.Process
				// 点窗口右上角关闭就相当于退出程序：
				// 靠界面自己发心跳判断，不再反复调 wmic（那玩意在老机器上会卡几十秒）
				startUiWatchdog()
				return
			}
		}
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", u)
		hideWindow(cmd)
	case "darwin":
		cmd = exec.Command("open", u)
	default:
		cmd = exec.Command("xdg-open", u)
	}
	_ = cmd.Start()
}

// findBrowser 找本机自带的 Edge / Chrome，返回可执行文件和独立的配置目录
func findBrowser() (string, string) {
	roots := []string{os.Getenv("ProgramFiles(x86)"), os.Getenv("ProgramFiles"), os.Getenv("LOCALAPPDATA")}
	rels := []string{
		`Microsoft\Edge\Application\msedge.exe`,
		`Google\Chrome\Application\chrome.exe`,
	}
	for _, r := range roots {
		if r == "" {
			continue
		}
		for _, rel := range rels {
			p := filepath.Join(r, rel)
			if _, err := os.Stat(p); err == nil {
				return p, filepath.Join(os.Getenv("LOCALAPPDATA"), "StepLink", "ui")
			}
		}
	}
	// PATH 里找
	for _, name := range []string{"msedge", "chrome"} {
		if p, err := exec.LookPath(name); err == nil {
			return p, filepath.Join(os.Getenv("LOCALAPPDATA"), "StepLink", "ui")
		}
	}
	return "", ""
}

func exeDir() string {
	p, err := os.Executable()
	if err != nil {
		return "."
	}
	return filepath.Dir(p)
}

var stdinReader = bufio.NewReader(os.Stdin)

func askLine(prompt, def string) string {
	fmt.Printf("%s", prompt)
	if def != "" {
		fmt.Printf("（直接回车用 %s）", def)
	}
	fmt.Print(": ")
	line, err := stdinReader.ReadString('\n')
	if err != nil && strings.TrimSpace(line) == "" {
		return def
	}
	v := strings.TrimSpace(line)
	if v == "" {
		return def
	}
	return v
}

func waitExit() {
	if runtime.GOOS != "windows" {
		return
	}
	if !stdinIsTTY() {
		return // 没有控制台（GUI 版）就别卡在这里
	}
	fmt.Print("\n按回车键退出…")
	bufio.NewReader(os.Stdin).ReadString('\n')
}

// modeFromExeName 从可执行文件名判断用途：StepLink-Relay-xxx.exe → relay
func modeFromExeName() string {
	name := strings.ToLower(filepath.Base(os.Args[0]))
	if strings.Contains(name, "relay") {
		return "relay"
	}
	return ""
}

func appTitle(mode string) string {
	if mode == "relay" {
		return "StepLink · 中转端"
	}
	return "StepLink · 电脑端"
}

// probeRunning 看看这个端口上是不是已经有一份 StepLink 在跑
func probeRunning(port int) (string, bool) {
	v, _, ok := probeRunningFull(port)
	return v, ok
}

// probeRunningFull 除了版本，还拿对面进程号——更新后要对旧版下手，得认得出它是谁
func probeRunningFull(port int) (string, int, bool) {
	cli := &http.Client{Timeout: 800 * time.Millisecond}
	resp, err := cli.Get(fmt.Sprintf("http://127.0.0.1:%d/api/health", port))
	if err != nil {
		return "", 0, false
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return "", 0, false
	}
	var m struct {
		OK      bool   `json:"ok"`
		Version string `json:"version"`
		PID     int    `json:"pid"`
	}
	if json.NewDecoder(resp.Body).Decode(&m) != nil || !m.OK {
		return "", 0, false
	}
	return m.Version, m.PID, true
}

// killPID 结束一个已知进程号的 StepLink
func killPID(pid int) bool {
	if pid <= 0 || pid == os.Getpid() {
		return false
	}
	var c *exec.Cmd
	if runtime.GOOS == "windows" {
		c = exec.Command("taskkill", "/f", "/pid", strconv.Itoa(pid))
	} else {
		c = exec.Command("kill", "-9", strconv.Itoa(pid))
	}
	hideWindow(c)
	return c.Run() == nil
}

// pidByPort 从端口反查进程号：旧版的 /api/health 没有 pid 字段，
// 光靠它报的号杀不掉，升级那一次必须走这条路
func pidByPort(port int) []int {
	if port <= 0 {
		return nil
	}
	self := os.Getpid()
	out := []int{}
	if runtime.GOOS == "windows" {
		c := exec.Command("netstat", "-ano", "-p", "tcp")
		hideWindow(c)
		b, err := c.Output()
		if err != nil {
			return nil
		}
		needle := fmt.Sprintf(":%d", port)
		for _, line := range strings.Split(string(b), "\n") {
			f := strings.Fields(line)
			if len(f) < 5 || !strings.Contains(f[1], needle) {
				continue
			}
			if !strings.EqualFold(f[len(f)-2], "LISTENING") {
				continue
			}
			if n, err := strconv.Atoi(f[len(f)-1]); err == nil && n > 0 && n != self {
				out = append(out, n)
			}
		}
		return out
	}
	// Linux/macOS：先试 lsof，再退回 ss
	c := exec.Command("bash", "-c", fmt.Sprintf("lsof -ti tcp:%d -sTCP:LISTEN 2>/dev/null || ss -ltnp 'sport = :%d' 2>/dev/null | sed -n 's/.*pid=\\([0-9]*\\).*/\\1/p'", port, port))
	b, err := c.Output()
	if err != nil && len(b) == 0 {
		return nil
	}
	for _, tok := range strings.Fields(string(b)) {
		if n, err := strconv.Atoi(tok); err == nil && n > 0 && n != self {
			out = append(out, n)
		}
	}
	return out
}

// waitOldExit 等端口上的旧实例退出，最多等 timeout；退出了返回 true
func waitOldExit(port int, timeout time.Duration) bool {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if _, ok := probeRunning(port); !ok {
			return true
		}
		time.Sleep(400 * time.Millisecond)
	}
	_, ok := probeRunning(port)
	return !ok
}

// setupLog 没有控制台时把日志写到文件里，出问题还能查
func setupLog(dir string) {
	if runtime.GOOS != "windows" || stdinIsTTY() {
		return
	}
	var f *os.File
	var err error
	for _, d := range []string{dir, filepath.Join(userConfigDir(), "logs"), filepath.Join(os.TempDir(), "StepLink", "logs")} {
		if d == "" {
			continue
		}
		_ = os.MkdirAll(d, 0o755)
		f, err = os.OpenFile(filepath.Join(d, "steplink.log"),
			os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
		if err == nil {
			break
		}
	}
	if err != nil || f == nil {
		return
	}
	log.SetOutput(f)
	log.SetFlags(log.LstdFlags)
}

// setupLogFile 把日志同时写到 exe 同目录的 steplink.log：
// 打包成窗口程序后没有控制台，出错时只能靠这个文件查。
func setupLogFile() {
	exe, err := os.Executable()
	if err != nil {
		return
	}
	p := filepath.Join(filepath.Dir(exe), "steplink.log")
	// 日志是追加写的，长期跑会一直变大。超过 5MB 就滚动一份旧的，
	// 避免用户某天发现磁盘被日志吃满（只留上一份，不做无限归档）。
	if fi, err := os.Stat(p); err == nil && fi.Size() > 5<<20 {
		_ = os.Remove(p + ".1")
		_ = os.Rename(p, p+".1")
	}
	f, err := os.OpenFile(p, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		return
	}
	log.SetOutput(io.MultiWriter(os.Stderr, f))
	log.Printf("==== 启动 %s %s mode=%s ====", version, runtime.GOOS, defaultMode)
}

func main() {
	if len(os.Args) > 1 && (os.Args[1] == "-version" || os.Args[1] == "--version") {
		printVersion()
		return
	}
	bootTrace()
	setupLogFile()
	defer func() {
		if r := recover(); r != nil {
			log.Printf("PANIC: %v\n%s", r, debug.Stack())
		}
	}()
	setConsoleUTF8()
	syncAutoStartPath()

	fsMode := flag.String("mode", defaultMode, "运行模式：lan / relay / bridge")
	fsPort := flag.Int("port", 8686, "端口")
	fsPortShort := flag.Int("p", 8686, "端口（简写）")
	fsRoom := flag.String("room", "", "房间号，留空自动生成")
	fsName := flag.String("name", "", "本机名称")
	fsToken := flag.String("token", "", "配对密钥（可选）")
	fsRelay := flag.String("relay", "", "中转地址，例如 ws://10.0.0.1:8686/ws")
	fsData := flag.String("data", "", "存档目录，默认 exe 同级的 data")
	fsOpen := flag.Bool("open", true, "启动后自动打开界面")
	fsNoOpen := flag.Bool("no-open", false, "不自动打开界面")
	fsReset := flag.Bool("reset", false, "忽略并重置本地配置")
	fsCfg := flag.String("config", "", "配置文件路径，默认 exe 同级的 config.json")
	fsSetup := flag.Bool("setup", false, "重新进入中转端设置")
	flag.Parse()

	explicit := map[string]bool{}
	flag.Visit(func(f *flag.Flag) { explicit[f.Name] = true })

	port := *fsPort
	if *fsPortShort != 8686 {
		port = *fsPortShort
	}

	// 兜底：文件名里带 Relay 就必须按中转端跑。
	// 之前出包漏了 -X main.defaultMode=relay，中转端启动后加载的是电脑端界面；
	// 有了这行，即使以后再漏传参数，也不会把中转端当成电脑端。
	mode := strings.ToLower(strings.TrimSpace(*fsMode))
	if m := modeFromExeName(); m != "" && mode != m && !explicit["mode"] {
		mode = m
	}

	cfg := Config{
		Mode:  mode,
		Port:  port,
		Room:  sanitizeRoom(*fsRoom),
		Name:  *fsName,
		Token: *fsToken,
		Relay: strings.TrimSpace(*fsRelay),
		Open:  *fsOpen && !*fsNoOpen,
	}
	if cfg.Name == "" {
		cfg.Name, _ = os.Hostname()
	}
	if cfg.DataDir = *fsData; cfg.DataDir == "" {
		cfg.DataDir = filepath.Join(exeDir(), "data")
	}

	// 读本地配置：上次填过的中转地址、房间号、密钥都在这儿
	cfgFile := *fsCfg
	if cfgFile == "" {
		cfgFile = configPath(cfg.DataDir)
	}
	var saved *FileConfig
	if !*fsReset {
		saved = loadFileConfig(cfgFile)
		mergeConfig(&cfg, saved, explicit)
	}

	setupLog(cfg.DataDir)

	// 中转端：首次运行或带 --setup 时，在控制台把端口等设置过一遍
	if cfg.Mode == "relay" && (*fsSetup || (saved == nil && stdinIsTTY())) {
		relaySetup(&cfg)
	}

	// 外网模式缺参数时，直接在控制台问；上次填过的会作为默认值，回车即用
	if cfg.Mode == "bridge" && cfg.Relay == "" {
		defHost, defPort := "", 8686
		if saved != nil {
			defHost, defPort = splitRelayURL(saved.Relay)
			if saved.RelayHost != "" {
				defHost = saved.RelayHost
			}
			if saved.RelayPort > 0 {
				defPort = saved.RelayPort
			}
		}
		host := askLine("中转服务器 IP（例如 127.0.0.1）", defHost)
		portStr := askLine("中转服务器端口", fmt.Sprint(defPort))
		if n, err := strconv.Atoi(strings.TrimSpace(portStr)); err == nil && n > 0 && n < 65536 {
			defPort = n
		}
		cfg.Relay = buildRelayURL(host, defPort)
		if cfg.Room == "" {
			defRoom := ""
			if saved != nil {
				defRoom = saved.Room
			}
			cfg.Room = sanitizeRoom(askLine("房间号（电脑和手机要一致）", defRoom))
		}
		if cfg.Room == "" {
			fmt.Println("房间号不能为空")
			waitExit()
			return
		}
	}
	// 设备身份：第一次生成，之后一直用同一个，跨机派任务靠它认人
	if cfg.DeviceID == "" {
		cfg.DeviceID = "pc-" + shortID(10, msgChars)
	}

	// 设置页只存 IP + 端口，这里统一拼成 ws://IP:端口/ws
	if cfg.RelayHost != "" {
		if u := buildRelayURL(cfg.RelayHost, cfg.RelayPort); u != "" {
			cfg.Relay = u
		}
	}
	cfg.Relay = normalizeRelay(cfg.Relay)

	if cfg.Room == "" && cfg.Mode != "relay" {
		cfg.Room = shortID(6, idChars)
	}

	if cfg.HistoryMax <= 0 {
		cfg.HistoryMax = 300
	}
	historyMax = cfg.HistoryMax

	cfg.ConfigPath = cfgFile

	// 记下来，下次双击不用再填
	if err := saveFileConfig(cfgFile, configFromRuntime(cfg)); err != nil {
		log.Printf("配置保存失败（下次仍需手填）：%v", err)
	} else {
		fmt.Printf("  配置已记到：%s\n", configTarget(cfgFile))
	}

	// 同端口已经有 StepLink 在跑：先看它是哪一版
	// 同一个版本 = 用户重复双击，把已有窗口叫到前面就行
	// 版本不同 = 更新后旧版没退干净，必须等它退、退不掉就结束它，否则新版一起就自己退出，
	//           用户看到的就是"点了更新，界面还是老的"
	if running, pid, ok := probeRunningFull(cfg.Port); ok {
		if running == version {
			if cfg.Open && !focusExistingWindow(appTitle(cfg.Mode)) {
				openAppWindowTitled(fmt.Sprintf("http://127.0.0.1:%d", cfg.Port), appTitle(cfg.Mode))
			}
			log.Printf("已在运行：%s", running)
			return
		}
		log.Printf("发现旧版 %s 仍占用端口 %d（pid=%d），先等它退出", running, cfg.Port, pid)
		if !waitOldExit(cfg.Port, 12*time.Second) {
			// 旧版可能不报 pid（老版本没有这个字段），从端口反查
			targets := []int{}
			if pid > 0 {
				targets = append(targets, pid)
			}
			for _, q := range pidByPort(cfg.Port) {
				dup := false
				for _, t := range targets {
					if t == q {
						dup = true
					}
				}
				if !dup {
					targets = append(targets, q)
				}
			}
			killed := 0
			for _, t := range targets {
				if killPID(t) {
					killed++
					log.Printf("旧版没自己退，已结束 pid=%d", t)
				}
			}
			if killed == 0 {
				log.Printf("旧版结束失败（尝试过 %v），仍尝试接管端口", targets)
			}
			if !waitOldExit(cfg.Port, 8*time.Second) {
				log.Printf("端口 %d 仍被占用，本次启动放弃：请手动结束旧进程后重开", cfg.Port)
				return
			}
		}
		log.Printf("旧版已退出，新版 %s 接管端口 %d", version, cfg.Port)
	}

	webFS, err := fs.Sub(webAssets, "web")
	if err != nil {
		log.Fatalf("内置页面加载失败：%v", err)
	}

	s := newServer(cfg, webFS)

	ips := s.lanIPs()
	fmt.Println()
	fmt.Printf("  StepLink %s   [%s]\n", version, cfg.Mode)
	if cfg.Mode != "relay" {
		fmt.Printf("  房间号：%s", cfg.Room)
		if cfg.Token != "" {
			fmt.Printf("    密钥：已开启")
		}
		fmt.Println()
	}
	switch cfg.Mode {
	case "relay":
		fmt.Printf("  监听端口：%d\n", cfg.Port)
		fmt.Println("  房间号：由电脑端和手机端自己填，中转不限制")
		if cfg.Token == "" {
			fmt.Println("  配对密钥：由电脑端和手机端自己填（同房间第一台设备定下来）")
		} else {
			fmt.Println("  配对密钥：已在本机强制设置")
		}
		for _, ip := range ips {
			fmt.Printf("  电脑端/手机端填：IP %s，端口 %d\n", ip, cfg.Port)
		}
		fmt.Printf("  改设置：重新运行加 --setup\n")
	case "bridge":
		fmt.Printf("  电脑端界面：http://localhost:%d\n", cfg.Port)
		for _, ip := range ips {
			fmt.Printf("  手机局域网：http://%s:%d/m\n", ip, cfg.Port)
		}
		fmt.Printf("  外网中转：%s\n", cfg.Relay)
	default:
		fmt.Printf("  电脑端界面：http://localhost:%d\n", cfg.Port)
		for _, ip := range ips {
			fmt.Printf("  手机局域网：http://%s:%d/m\n", ip, cfg.Port)
		}
	}
	fmt.Println()
	fmt.Println("  关闭这个窗口即停止服务。")
	fmt.Println()

	// 中转端：Windows 下给一个窗口，能看见在跑、关掉就停；服务器上跑不需要窗口
	if cfg.Mode == "relay" && runtime.GOOS != "windows" {
		cfg.Open = false
	}

	// 电脑端 / Windows 上的中转端：启动后开自己的窗口，不再跳浏览器
	wantUI := (cfg.Mode != "relay" || runtime.GOOS == "windows") && cfg.Open
	// 中转端在服务器上跑时没人守窗口，缺 WebView2 也不能弹框卡住
	silentWindow = cfg.Mode == "relay"
	uiURL := fmt.Sprintf("http://127.0.0.1:%d", cfg.Port)

	if wantUI && nativeShell {
		// 原生窗口：服务在后台跑，窗口在主线程，窗口一关整个程序就结束
		go func() {
			if err := s.Start(); err != nil {
				fmt.Printf("\n启动失败：%v\n", err)
				os.Exit(1)
			}
		}()
		waitForListen(cfg.Port, 8*time.Second)
		go s.startPhoneLive()
		runNativeShell(uiURL, appTitle(cfg.Mode))
		os.Exit(0)
	}

	if wantUI {
		go func() {
			time.Sleep(600 * time.Millisecond)
			openAppWindowTitled(uiURL, appTitle(cfg.Mode))
		}()
	}

	// 刚更新完时，旧进程可能还没完全退出、端口还占着。
	// 这里先等端口空出来（最多 20 秒），别再一上来就报「端口被占用」直接退出——
	// 那样新版本起不来，浏览器看着还是旧界面，等于更新没生效。
	waitPortFree(cfg.Port, 20*time.Second)

	if err := s.Start(); err != nil {
		fmt.Printf("\n启动失败：%v\n", err)
		if strings.Contains(err.Error(), "Only one usage of each socket address") ||
			strings.Contains(err.Error(), "address already in use") {
			fmt.Printf("端口 %d 被占用，换一个：StepLink.exe --port 8687\n", cfg.Port)
		}
		waitExit()
	}
}

// waitPortFree 等端口空出来（更新后旧进程正在退出时会用到）
func waitPortFree(port int, timeout time.Duration) {
	if port <= 0 {
		return
	}
	deadline := time.Now().Add(timeout)
	addr := fmt.Sprintf("127.0.0.1:%d", port)
	for time.Now().Before(deadline) {
		ln, err := net.Listen("tcp", addr)
		if err == nil {
			_ = ln.Close()
			return
		}
		time.Sleep(250 * time.Millisecond)
	}
}

// waitForListen 等本机端口真正开始监听，避免窗口抢在服务之前打开白屏
func waitForListen(port int, timeout time.Duration) {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		c, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 300*time.Millisecond)
		if err == nil {
			_ = c.Close()
			return
		}
		time.Sleep(120 * time.Millisecond)
	}
}

// stdinIsTTY 判断是否在控制台里跑（服务方式启动时不弹设置）

// relaySetup 中转端设置：只填端口
// 房间号、配对密钥都由电脑端和手机端各自填，中转不限制房间、不强制密钥
func relaySetup(cfg *Config) {
	fmt.Println()
	fmt.Println("  中转端设置（直接回车用默认值，以后要再改：加 --setup 运行）")
	fmt.Println()

	defPort := cfg.Port
	if defPort <= 0 {
		defPort = 8686
	}
	p := strings.TrimSpace(askLine("监听端口", fmt.Sprint(defPort)))
	if n, err := strconv.Atoi(p); err == nil && n > 0 && n < 65536 {
		cfg.Port = n
	} else {
		cfg.Port = defPort
	}

	// 中转端不限制房间：电脑端和手机端自己填
	cfg.Room = ""

	fmt.Println()
	fmt.Printf("  已设置：端口 %d\n", cfg.Port)
	fmt.Println("  房间号和配对密钥不用在这里填，由电脑端和手机端各自填；")
	fmt.Println("  同一个房间的第一台设备填了密钥，后面的设备就必须跟它一致。")
	fmt.Println()
}
