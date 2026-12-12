package main

// 电脑端设置：开机自启、中转服务器、房间号、加密码（留空表示不需要）

import (
	"encoding/json"
	"net/http"
	"os"
	"strings"
)

// SettingsPayload 设置页读写用的结构
type SettingsPayload struct {
	AutoStart bool   `json:"autoStart"`
	ReadOnly  bool   `json:"readOnly"`
	RelayHost string `json:"relayHost"`
	RelayPort int    `json:"relayPort"`
	Room      string `json:"room"`
	Password  string `json:"password"`
	Port      int    `json:"port"`
	Name      string `json:"name"`
	BrainKey   string `json:"brainKey"`
	BrainBase  string `json:"brainBase"`
	BrainModel string `json:"brainModel"`
	Executor   string `json:"executor"`
}

func (s *Server) handleSettings(w http.ResponseWriter, r *http.Request) {
	// 本机界面直接放行：加密码是给别的设备连过来用的，不能把自己锁在外面
	if !isLocalRequest(r) && !s.checkToken(w, r) {
		return
	}
	switch r.Method {
	case http.MethodGet:
		s.settingsMu.RLock()
		// 设置页只认 IP + 端口：老配置里存的是完整 ws 地址，这里拆出来显示
		host, port := s.cfg.RelayHost, s.cfg.RelayPort
		if host == "" && strings.TrimSpace(s.cfg.Relay) != "" {
			host, port = splitRelayURL(s.cfg.Relay)
		}
		if port == 0 {
			port = 8686
		}
		out := SettingsPayload{
			AutoStart: s.cfg.AutoStart,
			ReadOnly:  s.cfg.ReadOnly,
			RelayHost: host,
			RelayPort: port,
			Room:      s.cfg.Room,
			Password:  s.cfg.Token,
			Port:      s.cfg.Port,
			Name:      s.cfg.Name,
			BrainKey:   s.cfg.BrainKey,
			BrainBase:  s.cfg.BrainBase,
			BrainModel: s.cfg.BrainModel,
			Executor:   s.cfg.Executor,
		}
		s.settingsMu.RUnlock()
		writeJSON(w, 200, map[string]interface{}{"ok": true, "settings": out})

	case http.MethodPost:
		var in SettingsPayload
		if err := json.NewDecoder(r.Body).Decode(&in); err != nil {
			writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "格式不对"})
			return
		}
		if in.Port > 0 && in.Port < 65536 {
			s.settingsMu.Lock()
			s.cfg.Port = in.Port
			s.settingsMu.Unlock()
		}
		s.settingsMu.Lock()
		s.cfg.AutoStart = in.AutoStart
		s.cfg.ReadOnly = in.ReadOnly
		// 只存 IP/域名；用户贴了完整 ws 地址也能拆干净
		s.cfg.RelayHost = cleanRelayHost(in.RelayHost)
		if s.cfg.RelayHost == "" && strings.TrimSpace(in.RelayHost) != "" {
			s.cfg.RelayHost, _ = splitRelayURL(in.RelayHost)
		}
		s.cfg.RelayPort = in.RelayPort
		if s.cfg.Mode != "relay" {
			// 统一成「只填 IP + 端口」，内部自己拼 ws 地址
			s.cfg.Relay = buildRelayURL(s.cfg.RelayHost, s.cfg.RelayPort)
		}
		s.cfg.Room = sanitizeRoom(in.Room)
		s.cfg.Token = strings.TrimSpace(in.Password)
		if strings.TrimSpace(in.Name) != "" {
			s.cfg.Name = strings.TrimSpace(in.Name)
		}
		switch strings.TrimSpace(in.Executor) {
		case "amoo", "brain", "openclaw", "local":
			s.cfg.Executor = strings.TrimSpace(in.Executor)
		default:
			s.cfg.Executor = ""
		}
		s.cfg.BrainKey = strings.TrimSpace(in.BrainKey)
		s.cfg.BrainBase = strings.TrimSpace(in.BrainBase)
		s.cfg.BrainModel = strings.TrimSpace(in.BrainModel)
		s.settingsMu.Unlock()

		// 只在局域网模式下，改了房间号/密码要让发现器同步
		s.lan.mu.Lock()
		s.lan.room = s.cfg.Room
		s.lan.token = s.cfg.Token
		s.lan.mu.Unlock()

		cfgPath := s.cfg.ConfigPath
		if cfgPath == "" {
			cfgPath = configPath(s.cfg.DataDir)
		}
		if err := saveFileConfig(cfgPath, configFromRuntime(s.cfg)); err != nil {
			writeJSON(w, 500, map[string]interface{}{"ok": false, "error": "保存失败：" + err.Error()})
			return
		}

		// 改了中转地址：断开旧连接，按新地址重连
		if s.cfg.Mode != "relay" {
			if s.cfg.Relay != "" {
				go s.startBridgeOnce()
			}
			s.reloadRelay()
		}

		// 开机自启：Windows 写注册表，其它平台只记录
		autoErr := setAutoStart(s.cfg.AutoStart)
		resp := map[string]interface{}{"ok": true, "saved": cfgPath}
		if autoErr != nil {
			resp["autoStartError"] = autoErr.Error()
		}
		writeJSON(w, 200, resp)

	default:
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只支持 GET/POST"})
	}
}

var _ = os.Stat
