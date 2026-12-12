package main

// 本地配置：把中转地址、房间号、密钥记在 exe 旁边的 config.json 里。
// 下次双击就不用再填，改了参数会自动写回。

import (
	"encoding/json"
	"fmt"
	"log"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// FileConfig 落盘的配置
type FileConfig struct {
	DeviceID   string `json:"deviceId,omitempty"`
	Mode       string `json:"mode,omitempty"`
	Relay      string `json:"relay,omitempty"`
	Room       string `json:"room,omitempty"`
	Token      string `json:"token,omitempty"`
	Name       string `json:"name,omitempty"`
	Port       int    `json:"port,omitempty"`
	RelayHost  string `json:"relayHost,omitempty"`
	RelayPort  int    `json:"relayPort,omitempty"`
	AutoStart  bool   `json:"autoStart,omitempty"`
	ReadOnly   bool   `json:"readOnly,omitempty"`
	HistoryMax int    `json:"historyMax,omitempty"`
	MaxFileMB  int    `json:"maxFileMB,omitempty"`
	BrainKey   string `json:"brainKey,omitempty"`
	BrainBase  string `json:"brainBase,omitempty"`
	BrainModel string `json:"brainModel,omitempty"`
	Executor   string `json:"executor,omitempty"`
	UpdatedAt  int64  `json:"updatedAt,omitempty"`
}

// userConfigDir 当前用户可写的配置目录
func userConfigDir() string {
	if d, err := os.UserConfigDir(); err == nil {
		return filepath.Join(d, "StepLink")
	}
	return filepath.Join(os.TempDir(), "StepLink")
}

// configPath 配置文件位置：优先 exe 同级，写不进去就退回数据目录
func configPath(dataDir string) string {
	candidates := []string{filepath.Join(exeDir(), "config.json")}
	if dataDir != "" {
		candidates = append(candidates, filepath.Join(dataDir, "config.json"))
	}
	// exe 放在 Program Files 之类不可写的地方时，配置落在用户目录
	candidates = append(candidates, filepath.Join(userConfigDir(), "config.json"))
	for _, p := range candidates {
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	// 都不存在时用第一个；若那个目录不可写，保存时会自动换到数据目录
	return candidates[0]
}

func configWritable(p string) bool {
	dir := filepath.Dir(p)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return false
	}
	f, err := os.OpenFile(filepath.Join(dir, ".write-test"), os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		return false
	}
	name := f.Name()
	f.Close()
	os.Remove(name)
	return true
}

func loadFileConfig(path string) *FileConfig {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil
	}
	var fc FileConfig
	if json.Unmarshal(raw, &fc) != nil {
		// 配置坏了直接返回 nil 等于所有设置（房间号、加密码、端口）悄悄丢光，
		// 用户只会觉得"怎么突然连不上了"。留一份原始文件，至少能人工找回。
		bad := fmt.Sprintf("%s.broken-%d", path, time.Now().Unix())
		if err := os.Rename(path, bad); err == nil {
			log.Printf("[配置] 文件解析失败，已另存为 %s，本次按默认值启动", bad)
		} else {
			log.Printf("[配置] 文件解析失败，且另存失败：%v", err)
		}
		return nil
	}
	return &fc
}

// configTarget 返回真正会写进去的配置路径（exe 目录不可写时自动换位置）
func configTarget(dataDir string) string {
	p := configPath(dataDir)
	if configWritable(p) {
		return p
	}
	for _, a := range []string{
		filepath.Join(filepath.Dir(p), "data", "config.json"),
		filepath.Join(userConfigDir(), "config.json"),
		filepath.Join(os.TempDir(), "StepLink", "config.json"),
	} {
		if configWritable(a) {
			return a
		}
	}
	return p
}

func saveFileConfig(path string, fc *FileConfig) error {
	if !configWritable(path) {
		// 依次退：同目录 data 子目录 → 用户配置目录 → 临时目录
		alts := []string{
			filepath.Join(filepath.Dir(path), "data", "config.json"),
			filepath.Join(userConfigDir(), "config.json"),
			filepath.Join(os.TempDir(), "StepLink", "config.json"),
		}
		picked := ""
		for _, a := range alts {
			if configWritable(a) {
				picked = a
				break
			}
		}
		if picked == "" {
			return fmt.Errorf("没有可写的目录存配置")
		}
		path = picked
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			return err
		}
	}
	fc.UpdatedAt = nowMs()
	raw, err := json.MarshalIndent(fc, "", "  ")
	if err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o644); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// mergeConfig 用文件里的值填补命令行没给的项
// explicit 是一张"这个参数用户手动指定过"的表，手动给的值永远优先
func mergeConfig(cfg *Config, fc *FileConfig, explicit map[string]bool) {
	if fc == nil {
		return
	}
	// 中转地址只在 bridge（外网）模式里有意义，别带进局域网模式
	if cfg.Mode == "bridge" && !explicit["relay"] && cfg.Relay == "" && fc.Relay != "" {
		cfg.Relay = fc.Relay
	}
	if !explicit["room"] && cfg.Room == "" && fc.Room != "" {
		cfg.Room = sanitizeRoom(fc.Room)
	}
	if !explicit["token"] && cfg.Token == "" && fc.Token != "" {
		cfg.Token = fc.Token
	}
	if cfg.DeviceID == "" && fc.DeviceID != "" {
		cfg.DeviceID = fc.DeviceID
	}
	if !explicit["name"] && fc.Name != "" {
		cfg.Name = fc.Name
	}
	if !explicit["port"] && !explicit["p"] && cfg.Port == 8686 && fc.Port > 0 {
		cfg.Port = fc.Port
	}
	// 中转服务器地址（设置页里填的），跟命令行 --relay 互不干扰
	if cfg.RelayHost == "" && fc.RelayHost != "" {
		cfg.RelayHost = fc.RelayHost
	}
	if cfg.RelayHost == "" && fc.RelayHost != "" {
		cfg.RelayHost = fc.RelayHost
	}
	if cfg.RelayPort == 0 && fc.RelayPort > 0 {
		cfg.RelayPort = fc.RelayPort
	}
	if !explicit["autostart"] {
		cfg.AutoStart = cfg.AutoStart || fc.AutoStart
	}
	if !explicit["readonly"] {
		cfg.ReadOnly = cfg.ReadOnly || fc.ReadOnly
	}
	if cfg.HistoryMax == 0 && fc.HistoryMax > 0 {
		cfg.HistoryMax = fc.HistoryMax
	}
	if cfg.MaxFileMB == 0 && fc.MaxFileMB > 0 {
		cfg.MaxFileMB = fc.MaxFileMB
	}
	if cfg.BrainKey == "" {
		cfg.BrainKey = fc.BrainKey
	}
	if cfg.Executor == "" {
		cfg.Executor = fc.Executor
	}
	if cfg.BrainBase == "" {
		cfg.BrainBase = fc.BrainBase
	}
	if cfg.BrainModel == "" {
		cfg.BrainModel = fc.BrainModel
	}
}

// configFromRuntime 把当前生效的配置转成落盘结构
func configFromRuntime(cfg Config) *FileConfig {
	return &FileConfig{
		DeviceID:   cfg.DeviceID,
		Mode:       cfg.Mode,
		Relay:      cfg.Relay,
		Room:       cfg.Room,
		Token:      cfg.Token,
		Name:       cfg.Name,
		Port:       cfg.Port,
		RelayHost:  cfg.RelayHost,
		RelayPort:  cfg.RelayPort,
		AutoStart:  cfg.AutoStart,
		ReadOnly:   cfg.ReadOnly,
		HistoryMax: cfg.HistoryMax,
		MaxFileMB:  cfg.MaxFileMB,
		BrainKey:   cfg.BrainKey,
		BrainBase:  cfg.BrainBase,
		BrainModel: cfg.BrainModel,
		Executor:   cfg.Executor,
	}
}

// buildRelayURL 用「IP + 端口」拼出中转连接地址（设置页只填 IP 和端口）
func buildRelayURL(host string, port int) string {
	h := strings.TrimSpace(host)
	if h == "" {
		return ""
	}
	// 用户可能贴了完整地址，先把协议和路径去掉
	h = strings.TrimPrefix(h, "ws://")
	h = strings.TrimPrefix(h, "wss://")
	h = strings.TrimPrefix(h, "http://")
	h = strings.TrimPrefix(h, "https://")
	if i := strings.Index(h, "/"); i >= 0 {
		h = h[:i]
	}
	h = strings.TrimSpace(h)
	if h == "" {
		return ""
	}
	// 自己带了端口就用它，否则用设置里的端口
	if _, _, err := net.SplitHostPort(h); err == nil {
		return normalizeRelay(h)
	}
	if port <= 0 || port > 65535 {
		port = 8686
	}
	return normalizeRelay(h + ":" + strconv.Itoa(port))
}

// cleanRelayHost 去掉用户误贴的协议、端口和路径，只留 IP/域名
func cleanRelayHost(raw string) string {
	v := strings.TrimSpace(raw)
	for _, p := range []string{"ws://", "wss://", "http://", "https://"} {
		v = strings.TrimPrefix(v, p)
	}
	if i := strings.Index(v, "/"); i >= 0 {
		v = v[:i]
	}
	if h, _, err := net.SplitHostPort(v); err == nil {
		v = h
	}
	return strings.TrimSpace(v)
}

// splitRelayURL 反解：把完整的 ws 地址拆回 IP 和端口，给设置页显示
func splitRelayURL(raw string) (string, int) {
	v := strings.TrimSpace(raw)
	if v == "" {
		return "", 0
	}
	v = strings.TrimPrefix(v, "ws://")
	v = strings.TrimPrefix(v, "wss://")
	v = strings.TrimPrefix(v, "http://")
	v = strings.TrimPrefix(v, "https://")
	if i := strings.Index(v, "/"); i >= 0 {
		v = v[:i]
	}
	host, portStr, err := net.SplitHostPort(v)
	if err != nil {
		return strings.TrimSpace(v), 0
	}
	p, _ := strconv.Atoi(portStr)
	return host, p
}

// normalizeRelay 补全用户手填的地址：没写协议就补 ws://，没写 /ws 就补上
func normalizeRelay(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	if !strings.HasPrefix(s, "ws://") && !strings.HasPrefix(s, "wss://") {
		s = "ws://" + s
	}
	s = strings.TrimRight(s, "/")
	if !strings.HasSuffix(s, "/ws") {
		s += "/ws"
	}
	return s
}
