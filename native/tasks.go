package main

// Amoo 任务：手机和电脑共用一份任务清单。
// 电脑端左侧「Amoo 任务」面板读取这里；手机页面可以新建、勾选，两边实时同步。

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Task 一条任务
type Task struct {
	ID          string     `json:"id"`
	Title       string     `json:"title"`
	Detail      string     `json:"detail,omitempty"`
	Status      string     `json:"status"`                // pending / doing / done
	Source      string     `json:"source"`                // amoo / phone / desktop
	Owner       string     `json:"owner,omitempty"`       // 绑定的 Amoo 会话 key
	OwnerDevice string     `json:"ownerDevice,omitempty"` // 归属设备：在哪台设备的任务列表里发的就归谁
	Executors   []string   `json:"executors,omitempty"`   // 实际执行方，按顺序记，可能不止一个
	CreatedAt   int64      `json:"createdAt"`
	UpdatedAt   int64      `json:"updatedAt"`
	DueAt       int64      `json:"dueAt,omitempty"`
	Pinned      bool       `json:"pinned,omitempty"`   // 置顶
	PinnedAt    int64      `json:"pinnedAt,omitempty"` // 置顶时间，后置顶的排前面
	Log         []TaskTurn `json:"log,omitempty"`      // 任务详情里的对话，本地存档
}

// TaskTurn 任务详情里的一条对话（我 / Amoo）
type TaskTurn struct {
	Who  string `json:"who"` // me / amoo
	Text string `json:"text"`
	File string `json:"file,omitempty"` // 附件路径，多个用「、」隔开
	OK   *bool  `json:"ok,omitempty"`
	TS   int64  `json:"ts"`
}

// TaskStore 任务存储，带落盘
type TaskStore struct {
	mu       sync.RWMutex
	tasks    map[string]*Task
	order    []string
	file     string
	OnChange func() // 任务有变化时回调（推送刷新，不轮询）
}

// changed 任务改动后通知一次（只在真正写成功的地方调）
func (s *TaskStore) changed() {
	if s.OnChange != nil {
		go s.OnChange()
	}
}

func NewTaskStore(dir string) *TaskStore {
	s := &TaskStore{tasks: map[string]*Task{}}
	if dir != "" {
		s.file = filepath.Join(dir, "tasks.json")
	}
	s.load()
	return s
}

func (s *TaskStore) load() {
	if s.file == "" {
		return
	}
	raw, err := os.ReadFile(s.file)
	if err != nil {
		return
	}
	var list []*Task
	if json.Unmarshal(raw, &list) != nil {
		return
	}
	for _, t := range list {
		if t == nil || t.ID == "" {
			continue
		}
		s.tasks[t.ID] = t
		s.order = append(s.order, t.ID)
	}
}

func (s *TaskStore) flush() {
	defer s.changed()
	if s.file == "" {
		return
	}
	s.mu.RLock()
	list := make([]*Task, 0, len(s.order))
	for _, id := range s.order {
		if t, ok := s.tasks[id]; ok {
			list = append(list, t)
		}
	}
	s.mu.RUnlock()

	if err := os.MkdirAll(filepath.Dir(s.file), 0o755); err != nil {
		return
	}
	raw, err := json.MarshalIndent(list, "", "  ")
	if err != nil {
		return
	}
	tmp := s.file + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o644); err != nil {
		return
	}
	_ = os.Rename(tmp, s.file)
}

// Upsert 新建或更新
func (s *TaskStore) Upsert(t *Task) *Task {
	s.mu.Lock()
	if t.Status == "" {
		t.Status = "pending"
	}
	if t.Source == "" {
		t.Source = "desktop"
	}
	if strings.TrimSpace(t.Title) == "" {
		// 只带了正文没带标题：用正文首行起名，别再堆一堆同名「未命名任务」
		if d := firstLine(t.Detail); d != "" {
			t.Title = clipRunes(d, 24)
		} else {
			t.Title = "未命名任务"
		}
	}
	// 按字符截断，避免把中文切成半个字
	t.Title = clipRunes(t.Title, 80)
	t.Detail = clipRunes(t.Detail, 700)
	now := nowMs()
	if t.ID == "" {
		t.ID = "t" + shortID(10, msgChars)
		t.CreatedAt = now
	}
	if existing, ok := s.tasks[t.ID]; ok {
		if t.Title == "" {
			t.Title = existing.Title
		}
		if t.Status == "" {
			t.Status = existing.Status
		}
		// 更新任务时别把对话记录和置顶丢了
		if len(t.Log) == 0 {
			t.Log = existing.Log
		}
		// Owner 记的是「这条任务对应哪个 Amoo 会话」，丢了就会每次发消息都新开一个会话
		if t.Owner == "" {
			t.Owner = existing.Owner
		}
		if t.OwnerDevice == "" {
			t.OwnerDevice = existing.OwnerDevice
		}
		if len(t.Executors) == 0 && len(existing.Executors) > 0 {
			t.Executors = append([]string(nil), existing.Executors...)
		}
		if !t.Pinned {
			t.Pinned = existing.Pinned
			t.PinnedAt = existing.PinnedAt
		}
		t.CreatedAt = existing.CreatedAt
	} else {
		s.order = append(s.order, t.ID)
	}
	t.UpdatedAt = now
	s.tasks[t.ID] = t
	s.mu.Unlock()

	s.flush()
	return t
}

// AppendTurn 往任务详情里追加一条对话并存档
func (s *TaskStore) AppendTurn(id string, turn TaskTurn) (*Task, bool) {
	s.mu.Lock()
	t, ok := s.tasks[id]
	if !ok {
		s.mu.Unlock()
		return nil, false
	}
	if turn.TS == 0 {
		turn.TS = nowMs()
	}
	if strings.TrimSpace(turn.Text) == "" {
		// 空对话不写：建任务时 detail 为空会留一条空记录，界面上就是个空气泡
		s.mu.Unlock()
		return t, true
	}
	if len(turn.Text) > 4000 {
		turn.Text = turn.Text[:4000]
	}
	t.Log = append(t.Log, turn)
	if len(t.Log) > 300 { // 只留最近 300 条，别让存档无限长大
		t.Log = t.Log[len(t.Log)-300:]
	}
	t.UpdatedAt = nowMs()
	s.mu.Unlock()
	s.flush()
	return t, true
}

// SetTitle 改名
func (s *TaskStore) SetTitle(id, title string) (*Task, bool) {
	title = strings.TrimSpace(title)
	if title == "" {
		return nil, false
	}
	if len(title) > 200 {
		title = title[:200]
	}
	s.mu.Lock()
	t, ok := s.tasks[id]
	if !ok {
		s.mu.Unlock()
		return nil, false
	}
	t.Title = title
	t.UpdatedAt = nowMs()
	s.mu.Unlock()
	s.flush()
	return t, true
}

// SetPinned 置顶 / 取消置顶
func (s *TaskStore) SetPinned(id string, on bool) (*Task, bool) {
	s.mu.Lock()
	t, ok := s.tasks[id]
	if !ok {
		s.mu.Unlock()
		return nil, false
	}
	t.Pinned = on
	if on {
		t.PinnedAt = nowMs()
	} else {
		t.PinnedAt = 0
	}
	t.UpdatedAt = nowMs()
	s.mu.Unlock()
	s.flush()
	return t, true
}

// SetStatus 改状态
func (s *TaskStore) SetStatus(id, status string) (*Task, bool) {
	s.mu.Lock()
	t, ok := s.tasks[id]
	if !ok {
		s.mu.Unlock()
		return nil, false
	}
	t.Status = status
	t.UpdatedAt = nowMs()
	s.mu.Unlock()
	s.flush()
	return t, true
}

// Get 按 id 取一条
// SetOwner 记下这条任务对应的 Amoo 会话（形如 amoo:xxx），后续发消息直接复用
func (s *TaskStore) SetOwner(id, owner string) {
	s.mu.Lock()
	if t, ok := s.tasks[id]; ok && t != nil {
		t.Owner = owner
		t.UpdatedAt = nowMs()
	}
	s.mu.Unlock()
	s.changed()
}

// AddExecutor 记下这条任务实际由谁执行；同一个执行方只记一次，保留先后顺序
func (s *TaskStore) AddExecutor(id, who string) {
	who = strings.TrimSpace(who)
	if who == "" {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	t := s.tasks[id]
	if t == nil {
		return
	}
	for _, e := range t.Executors {
		if e == who {
			return
		}
	}
	t.Executors = append(t.Executors, who)
	t.UpdatedAt = nowMs()
	s.changed()
}

func (s *TaskStore) Get(id string) *Task {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if t, ok := s.tasks[id]; ok {
		cp := *t
		return &cp
	}
	return nil
}

// Delete 删任务
func (s *TaskStore) Delete(id string) bool {
	s.mu.Lock()
	_, ok := s.tasks[id]
	if ok {
		delete(s.tasks, id)
		for i, v := range s.order {
			if v == id {
				s.order = append(s.order[:i], s.order[i+1:]...)
				break
			}
		}
	}
	s.mu.Unlock()
	if ok {
		s.flush()
	}
	return ok
}

// List 按状态分组排序返回
func (s *TaskStore) List(status string) []*Task {
	s.mu.RLock()
	out := make([]*Task, 0, len(s.order))
	for _, id := range s.order {
		if t, ok := s.tasks[id]; ok {
			if status == "" || t.Status == status {
				cp := *t
				out = append(out, &cp)
			}
		}
	}
	s.mu.RUnlock()

	// Amoo 原版是纯会话列表：置顶的排最前，其余按最近更新
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].Pinned != out[j].Pinned {
			return out[i].Pinned
		}
		if out[i].Pinned && out[i].PinnedAt != out[j].PinnedAt {
			return out[i].PinnedAt > out[j].PinnedAt
		}
		return out[i].UpdatedAt > out[j].UpdatedAt
	})
	return out
}

// Stats 汇总
func (s *TaskStore) Stats() map[string]int {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := map[string]int{"pending": 0, "doing": 0, "done": 0, "total": len(s.tasks)}
	for _, t := range s.tasks {
		if _, ok := out[t.Status]; ok {
			out[t.Status]++
		}
	}
	return out
}

/* ---------------- HTTP ---------------- */

// handleTasksSync 会话列表增量：GET /api/tasks/sync?device=&since=N
// 手机那份变更日志给什么就回什么；reset=true 时 items 里带的是整份快照。
func (s *Server) handleTasksSync(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	// 增量只对本机这台手机有效；别的设备（中转端那边）让前端退回全量
	dev := r.URL.Query().Get("device")
	if dev != "" && !s.isPhone(dev) {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "该设备不支持增量"})
		return
	}
	since := 0
	if v := strings.TrimSpace(r.URL.Query().Get("since")); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			since = n
		}
	}
	m, ok := s.phoneSessionsSync(dev, since)
	if !ok {
		writeJSON(w, 200, map[string]interface{}{"ok": false, "error": "连不上手机"})
		return
	}
	out := map[string]interface{}{"ok": true, "events": []interface{}{}}
	for _, k := range []string{"seq", "reset", "total", "items", "events", "oldest"} {
		if v, exists := m[k]; exists {
			out[k] = v
		}
	}
	writeJSON(w, 200, out)
}

func (s *Server) handleTasks(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if dev := r.URL.Query().Get("device"); dev != "" && dev != s.selfID {
		s.handleTasksByDevice(w, r)
		return
	}
	switch r.Method {
	case http.MethodGet:
		status := r.URL.Query().Get("status")
		list := s.tasks.List(status)
		kept := make([]*Task, 0, len(list))
		for _, t := range list {
			if t != nil && s.isHiddenTask(t.ID) {
				continue
			}
			kept = append(kept, t)
		}
		list = kept
		if list == nil {
			list = []*Task{}
		}
		writeJSON(w, 200, map[string]interface{}{
			"ok":    true,
			"tasks": list,
			"stats": s.tasks.Stats(),
		})

	case http.MethodPost:
		var probe struct {
			Device string `json:"device"`
			By     string `json:"by"`
		}
		raw, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
		_ = json.Unmarshal(raw, &probe)
		if probe.Device != "" && probe.Device != s.selfID {
			r2 := r.Clone(r.Context())
			r2.Body = io.NopCloser(bytes.NewReader(raw))
			s.postTaskToDevice(w, r2)
			return
		}
		// 本机单条任务也走同一套：交给云端，发不出去就如实报失败。
		// 只有批量同步（带 tasks 数组）还走下面的本地入库。
		var shape map[string]interface{}
		_ = json.Unmarshal(raw, &shape)
		if _, isBatch := shape["tasks"]; !isBatch {
			r2 := r.Clone(r.Context())
			r2.Body = io.NopCloser(bytes.NewReader(raw))
			s.postTaskToDevice(w, r2)
			return
		}
		r.Body = io.NopCloser(bytes.NewReader(raw))
		var body struct {
			Tasks []Task `json:"tasks"`
			Task
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
			return
		}
		out := []*Task{}
		if len(body.Tasks) > 0 {
			for i := range body.Tasks {
				t := body.Tasks[i]
				isNew := t.ID == "" && t.Status == ""
				// 幂等：同一批重复提交只入队一次
				if s.taskDup.seen("batch|"+t.ID+"|"+t.Title+"|"+t.Detail, 3*time.Second) {
					continue
				}
				if isNew {
					s.fillOwnerDevice(&t)
				}
				nt := s.tasks.Upsert(&t)
				// 手机/远程派来的新任务，真实执行一次
				if isNew && needsExec(nt.Source) {
					s.tasks.AppendTurn(nt.ID, TaskTurn{Who: "me", Text: nt.Detail})
					go s.execTaskAsync(nt.ID, nt.Title, nt.Detail)
				}
				out = append(out, nt)
			}
		} else {
			t := body.Task
			// 接着已有任务说的时候允许只带 id + 正文；
			// 只带正文没标题也放行，标题由 Upsert 取正文首行生成
			if strings.TrimSpace(t.Title) == "" && strings.TrimSpace(t.ID) == "" &&
				strings.TrimSpace(t.Detail) == "" {
				writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "任务标题不能为空"})
				return
			}
			// 幂等：界面双击 / 连发时同一句话只认第一次，
			// 否则任务列表里会重复出现多条，跟会话对不上
			if s.taskDup.seen("local|"+t.ID+"|"+t.Title+"|"+t.Detail, 3*time.Second) {
				writeJSON(w, 200, map[string]interface{}{
					"ok": true, "dup": true, "tasks": s.tasks.List(""),
					"stats": s.tasks.Stats(),
				})
				return
			}
			isNew := t.ID == "" // 必须在 Upsert 之前判断，Upsert 会给它补上 id
			if isNew {
				s.fillOwnerDevice(&t)
			}
			var old *Task
			if !isNew {
				old = s.tasks.Get(t.ID)
			}
			// 接着已有任务说：标题不变，只执行这次新说的一句
			if old != nil && strings.TrimSpace(t.Detail) != "" {
				say := strings.TrimSpace(t.Detail)
				t.Title = old.Title
				t.CreatedAt = old.CreatedAt
				if t.Source == "" {
					t.Source = old.Source
				}
				nt := s.tasks.Upsert(&t)
				s.tasks.AppendTurn(nt.ID, TaskTurn{Who: "me", Text: say})
				nt = s.execTaskSync(nt.ID, nt.Title, say, probe.By == "amoo")
				out = append(out, nt)
			} else {
				nt := s.tasks.Upsert(&t)
				if isNew {
					s.tasks.AppendTurn(nt.ID, TaskTurn{Who: "me", Text: nt.Detail})
				}
				// 新建且来自手机/远程：当场执行，结果直接回给手机
				if isNew && needsExec(nt.Source) {
					nt = s.execTaskSync(nt.ID, nt.Title, nt.Detail, probe.By == "amoo")
				}
				out = append(out, nt)
			}
		}
		writeJSON(w, 200, map[string]interface{}{"ok": true, "tasks": out, "stats": s.tasks.Stats()})

	default:
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只支持 GET / POST"})
	}
}

func (s *Server) handleTaskUpdate(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Device string `json:"device"`
		ID     string `json:"id"`
		Status string `json:"status"`
		Title  string `json:"title"`
		Pinned *bool  `json:"pinned"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.ID == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少任务 id"})
		return
	}
	if body.Device != "" && body.Device != s.selfID {
		s.taskEditToDevice(w, body.Device, body.ID, body.Title, body.Pinned)
		return
	}
	// 改名
	if strings.TrimSpace(body.Title) != "" && body.Status == "" && body.Pinned == nil {
		t, ok := s.tasks.SetTitle(body.ID, body.Title)
		if !ok {
			writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "没有这条任务"})
			return
		}
		writeJSON(w, 200, map[string]interface{}{"ok": true, "task": t, "stats": s.tasks.Stats()})
		return
	}
	// 置顶 / 取消置顶
	if body.Pinned != nil && body.Status == "" {
		t, ok := s.tasks.SetPinned(body.ID, *body.Pinned)
		if !ok {
			writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "没有这条任务"})
			return
		}
		writeJSON(w, 200, map[string]interface{}{"ok": true, "task": t, "stats": s.tasks.Stats()})
		return
	}
	switch body.Status {
	case "pending", "doing", "done":
	default:
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "状态只能是 pending / doing / done"})
		return
	}
	t, ok := s.tasks.SetStatus(body.ID, body.Status)
	if !ok {
		writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "没有这条任务"})
		return
	}
	// 点「开始」就让 Amoo 真的去做这件事
	if body.Status == "doing" {
		go func(id, title, detail string) { s.execTaskSync(id, title, detail, false) }(t.ID, t.Title, t.Detail)
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "task": t, "stats": s.tasks.Stats()})
}

// ---------- 电脑端本地的删除记录 ----------
// Amoo 没有删除会话的接口，手机那条隐藏标记也依赖手机在线；
// 电脑这边再存一份，删完立刻就不显示，手机连不上也一样生效。

func (s *Server) hiddenFile() string {
	return filepath.Join(s.cfg.DataDir, "hidden-tasks.json")
}

func (s *Server) loadHiddenOnce() {
	if s.hiddenMap != nil {
		return
	}
	s.hiddenMap = map[string]bool{}
	b, err := os.ReadFile(s.hiddenFile())
	if err != nil {
		return
	}
	var arr []string
	if json.Unmarshal(b, &arr) == nil {
		for _, id := range arr {
			s.hiddenMap[id] = true
		}
	}
}

func (s *Server) isHiddenTask(id string) bool {
	s.hiddenMu.Lock()
	defer s.hiddenMu.Unlock()
	s.loadHiddenOnce()
	return s.hiddenMap[id]
}

func (s *Server) hideTaskID(id string) {
	if strings.TrimSpace(id) == "" {
		return
	}
	s.hiddenMu.Lock()
	defer s.hiddenMu.Unlock()
	s.loadHiddenOnce()
	s.hiddenMap[id] = true
	arr := make([]string, 0, len(s.hiddenMap))
	for k := range s.hiddenMap {
		arr = append(arr, k)
	}
	if b, err := json.Marshal(arr); err == nil {
		_ = os.MkdirAll(s.cfg.DataDir, 0o755)
		_ = os.WriteFile(s.hiddenFile(), b, 0o644)
	}
}

// filterHiddenTasks 把删掉的从列表里剔掉
func (s *Server) filterHiddenTasks(list []interface{}) []interface{} {
	out := make([]interface{}, 0, len(list))
	for _, it := range list {
		if o, ok := it.(map[string]interface{}); ok {
			if s.isHiddenTask(str(o["id"])) {
				continue
			}
		}
		out = append(out, it)
	}
	return out
}

func (s *Server) handleTaskDelete(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Device string `json:"device"`
		ID     string `json:"id"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.ID == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少任务 id"})
		return
	}
	// 先记在电脑本地：删了就别再显示，手机那头成不成功都不影响
	s.hideTaskID(body.ID)
	if body.Device != "" && body.Device != s.selfID {
		if s.isPhone(body.Device) {
			// Amoo 会话没有删除接口，电脑端删也是写手机本地的隐藏标记，
			// 这样两边、以及下次重新拉列表都还是隐藏的
			if strings.HasPrefix(body.ID, "amoo:") {
				key := strings.TrimPrefix(body.ID, "amoo:")
				// 先试真删：手机端把 Amoo 那边的会话也删掉
				if _, okDel := s.phoneDelete(key); okDel {
					s.forgetAmoo(key)
					writeJSON(w, 200, map[string]interface{}{"ok": true, "device": body.Device, "deleted": true})
					return
				}
				q := "/amoo-meta?key=" + url.QueryEscape(key) + "&hidden=1"
				ph, okPh := s.livePhone()
				if !okPh {
					ph, okPh = s.pickPhone()
				}
				if okPh {
					if _, err := s.lanGet(ph, q, 8*time.Second); err == nil {
						writeJSON(w, 200, map[string]interface{}{"ok": true, "device": body.Device})
						return
					}
				}
				if rid := s.phoneRelayID(); rid != "" {
					if m, ok2 := s.callRemote(map[string]interface{}{
						"action": "gwMeta", "to": rid, "key": key, "hidden": true,
					}, 10*time.Second); ok2 {
						if v, _ := m["ok"].(bool); v {
							writeJSON(w, 200, map[string]interface{}{"ok": true, "device": body.Device})
							return
						}
					}
				}
				writeJSON(w, 502, map[string]interface{}{"ok": false, "error": s.phoneFailReason()})
				return
			}
			if m, ok := s.phoneTaskOp(map[string]interface{}{"op": "delete", "id": body.ID}); ok {
				writeJSON(w, 200, map[string]interface{}{
					"ok": true, "tasks": m["tasks"], "stats": m["stats"], "device": body.Device,
				})
				return
			}
			if m, ok := s.callRemote(map[string]interface{}{"action": "delete", "to": body.Device, "id": body.ID}, 8*time.Second); ok {
				if v, _ := m["ok"].(bool); v {
					writeJSON(w, 200, map[string]interface{}{
						"ok": true, "tasks": m["tasks"], "stats": m["stats"], "device": body.Device,
					})
					return
				}
			}
			writeJSON(w, 502, map[string]interface{}{"ok": false, "error": s.phoneFailReason()})
			return
		}
		s.taskOpToDeviceJSON(w, body.Device, body.ID, "")
		return
	}
	s.tasks.Delete(body.ID) // 找不到也算删了：可能是合并显示的会话条目

	writeJSON(w, 200, map[string]interface{}{"ok": true, "stats": s.tasks.Stats()})
}

// taskEditToDevice 让远端设备（手机）改名 / 置顶
var errNoPhone = fmt.Errorf("手机没连上")

func (s *Server) taskEditToDevice(w http.ResponseWriter, dev, id, title string, pinned *bool) {
	payload := map[string]interface{}{
		"action": "edit",
		"to":     dev,
		"id":     id,
	}
	if strings.TrimSpace(title) != "" {
		payload["title"] = title
	}
	if pinned != nil {
		payload["pinned"] = *pinned
	}
	// Amoo 会话的置顶/改名存在手机本地，得写到手机的 amoo-meta 里，
	// 不然电脑端点了置顶，手机端和下次拉列表都对不上
	if s.isPhone(dev) && strings.HasPrefix(id, "amoo:") {
		key := strings.TrimPrefix(id, "amoo:")
		q := "/amoo-meta?key=" + url.QueryEscape(key)
		if strings.TrimSpace(title) != "" {
			q += "&alias=" + url.QueryEscape(title)
		}
		if pinned != nil {
			if *pinned {
				q += "&pinned=1"
			} else {
				q += "&pinned=0"
			}
		}
		ph, okPh := s.livePhone()
		if !okPh {
			ph, okPh = s.pickPhone()
		}
		var gerr error = nil
		if okPh {
			_, gerr = s.lanGet(ph, q, 8*time.Second)
		} else {
			gerr = errNoPhone
		}
		if gerr != nil {
			// 内网不行就走中转
			if rid := s.phoneRelayID(); rid != "" {
				p := map[string]interface{}{"action": "gwMeta", "to": rid, "key": key}
				if strings.TrimSpace(title) != "" {
					p["alias"] = title
				}
				if pinned != nil {
					p["pinned"] = *pinned
				}
				if m, ok2 := s.callRemote(p, 10*time.Second); ok2 {
					if v, _ := m["ok"].(bool); v {
						writeJSON(w, 200, map[string]interface{}{"ok": true, "device": dev})
						return
					}
				}
			}
		}
		if gerr == nil {
			writeJSON(w, 200, map[string]interface{}{"ok": true, "device": dev})
			return
		}
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "手机没连上，改不了这条"})
		return
	}
	// 手机走局域网 HTTP；电脑之间走房间通道
	if s.isPhone(dev) {
		p := map[string]interface{}{"op": "edit", "id": id}
		if strings.TrimSpace(title) != "" {
			p["title"] = title
		}
		if pinned != nil {
			p["pinned"] = *pinned
		}
		if m, ok := s.phoneTaskOp(p); ok {
			writeJSON(w, 200, map[string]interface{}{
				"ok": true, "tasks": m["tasks"], "stats": m["stats"], "device": dev,
			})
			return
		}
		// 内网走不通，再试外网通道
		if m, ok := s.callRemote(payload, 8*time.Second); ok {
			if v, _ := m["ok"].(bool); v {
				writeJSON(w, 200, map[string]interface{}{
					"ok": true, "tasks": m["tasks"], "stats": m["stats"], "device": dev,
				})
				return
			}
		}
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": s.phoneFailReason()})
		return
	}
	m, ok := s.callRemote(payload, 6*time.Second)
	if !ok {
		writeJSON(w, 504, map[string]interface{}{"ok": false, "error": "手机没响应，可能不在同一 Wi-Fi"})
		return
	}
	if v, _ := m["ok"].(bool); !v {
		writeJSON(w, 502, map[string]interface{}{"ok": false, "error": str(m["error"])})
		return
	}
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "tasks": m["tasks"], "stats": m["stats"], "device": dev,
	})
}

// execMarkRe 匹配云端回传的执行者标记，中英文括号、中英文冒号都认
var execMarkRe = regexp.MustCompile(`[\[（(]\s*执行\s*[:：]\s*([^\]）)]+?)\s*[\]）)]`)

// parseExecMark 从云端回复里取出执行者标记，并把它从正文里删掉。
// 约定：云端处理完 StepLink 派来的任务时，在回复末尾写 [执行:openclaw]，多个用顿号分隔。
func parseExecMark(text string) (execs []string, clean string) {
	clean = text
	ms := execMarkRe.FindAllStringSubmatch(text, -1)
	if len(ms) == 0 {
		return nil, clean
	}
	for _, m := range ms {
		for _, part := range strings.FieldsFunc(m[1], func(r rune) bool {
			return r == '、' || r == ',' || r == '，' || r == '/' || r == '+' || r == ';'
		}) {
			part = strings.TrimSpace(part)
			if part != "" {
				execs = append(execs, part)
			}
		}
	}
	clean = strings.TrimSpace(execMarkRe.ReplaceAllString(text, ""))
	return execs, clean
}

// handleTaskExecResult 云端把一条任务跑完后的回复回写到任务上：
// 取出执行者标记记进 executors，正文去掉标记写回任务，状态按 done 收口。
// 同一条回复重复调用不会重复追加对话。
func (s *Server) handleTaskExecResult(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		ID   string `json:"id"`
		Text string `json:"text"`
		Done bool   `json:"done"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "请求格式不对"})
		return
	}
	id := strings.TrimSpace(body.ID)
	if id == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "没指定任务"})
		return
	}
	t := s.tasks.Get(id)
	if t == nil {
		writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "任务不存在"})
		return
	}
	execs, clean := parseExecMark(body.Text)
	for _, e := range execs {
		s.tasks.AddExecutor(id, e)
	}
	if strings.TrimSpace(clean) != "" {
		status := t.Status
		if body.Done {
			status = "done"
		}
		s.tasks.Upsert(&Task{ID: id, Title: t.Title, Detail: clean, Status: status, Source: t.Source})
		// 同一条回复只记一次，前端多次轮询不会堆对话
		if last := lastAmooTurn(s.tasks.Get(id)); last == nil || strings.TrimSpace(last.Text) != strings.TrimSpace(clean) {
			okFlag := true
			s.tasks.AppendTurn(id, TaskTurn{Who: "amoo", Text: clean, OK: &okFlag})
		}
	}
	s.notifyTasks(s.selfID)
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "executors": execs, "task": s.tasks.Get(id),
	})
}

// lastAmooTurn 取最后一条 Amoo 发的对话，用来判断这条回复是否已经记过
func lastAmooTurn(t *Task) *TaskTurn {
	if t == nil {
		return nil
	}
	for i := len(t.Log) - 1; i >= 0; i-- {
		if t.Log[i].Who == "amoo" {
			return &t.Log[i]
		}
	}
	return nil
}

// deviceNameOf 查一台设备的显示名，查不到返回空
func (s *Server) deviceNameOf(id string) string {
	if id == "" {
		return ""
	}
	if s.devTable != nil {
		for _, d := range s.devTable.list() {
			if d.ID == id {
				return d.Name
			}
		}
	}
	if s.hub != nil {
		if room := s.hub.Room(s.cfg.Room); room != nil {
			for _, peer := range room.Peers() {
				if str(peer["id"]) == id {
					return str(peer["name"])
				}
			}
		}
	}
	return ""
}

// execHint 是发给云端的约定：做完回一句带执行方的标记，电脑端据此显示「已完成（执行方）」
const execHint = "\n\n（StepLink 任务约定：做完请在回复末尾单独写一行 [执行:执行方]，执行方写 openclaw / 本机 / 本地大模型 / Amoo，多个用顿号分隔）"

// withExecHint 给发往云端的任务附上执行约定。
// devID/devName 是这条任务归属的设备：不写清楚，云端只看到一句"装个软件"，
// 就会顺手在自己的服务器上装，跟发起任务的电脑没关系了。
func withExecHint(text, devID, devName string) string {
	if strings.Contains(text, "StepLink 任务") {
		return text
	}
	var head string
	switch {
	case devID == "" || devID == "phone" || strings.HasPrefix(devID, "p-"):
		head = "\n\n（StepLink 任务：这条由手机发起，归你的云端执行；需要手机能力就直接调用。"
	default:
		name := devName
		if name == "" {
			name = "那台电脑"
		}
		head = "\n\n（StepLink 任务：这条是电脑「" + name + "」的（设备 " + devID + "），" +
			"要在那台电脑上完成，不要在你所在的云服务器上直接执行；" +
			"要动手就用中转端的 remote/shell 把命令下发到那台机器。"
	}
	return text + head +
		"做完在回复末尾单独写一行 [执行:执行方]，执行方写 openclaw / 本机 / 本地大模型 / Amoo，多个用顿号分隔）"
}

// executorLabel 把内部执行方式翻成界面上能看懂的执行方名字
func executorLabel(op string) string {
	switch op {
	case "amoo", "wait":
		return "Amoo"
	case "brain":
		return "本地大模型"
	case "openclaw":
		return "openclaw"
	}
	return "本机"
}

// fillOwnerDevice 手机派来的新任务补上归属设备：在哪台手机的列表里发的就归那台手机
func (s *Server) fillOwnerDevice(t *Task) {
	if t == nil || t.OwnerDevice != "" || t.Source != "phone" {
		return
	}
	if s.hub != nil {
		if pid := s.phoneRelayID(); pid != "" {
			t.OwnerDevice = pid
			return
		}
	}
	t.OwnerDevice = "phone"
}

// needsExec 这条来源的任务要不要在本机真的执行
func needsExec(source string) bool {
	return source == "phone" || source == "remote" || source == "amoo"
}

// executorKind 执行方式统一由云端 Amoo 接管，本机不再自己挑执行器。
// 本机只负责登记任务并等云端下发动作；云端自己下发的指令走 byAmoo 分支在本机直接执行。
func (s *Server) executorKind() string {
	return "amoo"
}

// ensureAmooSession 把一句话送到云端：已有会话就复用，没有才新建一次。
// 返回会话 key；返回 false 表示没真正发出去（手机连不上等），调用方要如实报失败。
func (s *Server) ensureAmooSession(taskID, text string) (string, bool) {
	text = strings.TrimSpace(text)
	if text == "" {
		return "", false
	}
	if t := s.tasks.Get(taskID); t != nil && strings.HasPrefix(t.Owner, "amoo:") {
		key := strings.TrimPrefix(t.Owner, "amoo:")
		hint := withExecHint(text, t.OwnerDevice, s.deviceNameOf(t.OwnerDevice))
		if m, ok := s.phoneGwSend(key, hint); ok {
			if v, has := m["ok"].(bool); !has || v {
				return key, true
			}
		}
		// 一次不成再试一次：手机偶发超时很常见，直接判「没发出去」会误报
		time.Sleep(1200 * time.Millisecond)
		if m, ok := s.phoneGwSend(key, hint); ok {
			if v, has := m["ok"].(bool); !has || v {
				return key, true
			}
		}
		return "", false
	}
	var ownerDev, ownerName string
	if t := s.tasks.Get(taskID); t != nil {
		ownerDev, ownerName = t.OwnerDevice, s.deviceNameOf(t.OwnerDevice)
	}
	// 走到这里说明是本机任务在 Amoo 里开会话，标成电脑发起
	key, ok := s.phoneNewAmoo(withExecHint(text, ownerDev, ownerName), true)
	if !ok {
		return "", false
	}
	s.tasks.SetOwner(taskID, "amoo:"+key)
	return key, true
}

// FindByOwner 按归属会话（amoo:<key>）找任务
func (s *TaskStore) FindByOwner(owner string) *Task {
	if owner == "" {
		return nil
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, t := range s.tasks {
		if t.Owner == owner {
			return t
		}
	}
	return nil
}

// historyRows 把各种形态的 log 字段统一成 []map
func historyRows(m map[string]interface{}) []map[string]interface{} {
	switch v := m["log"].(type) {
	case []map[string]interface{}:
		return v
	case []interface{}:
		out := make([]map[string]interface{}, 0, len(v))
		for _, x := range v {
			if o, ok := x.(map[string]interface{}); ok {
				out = append(out, o)
			}
		}
		return out
	}
	return nil
}

// normTurn 比对用的归一化文本：去掉尾部的执行标记，压缩换行和空格
func normTurn(text string) string {
	t := strings.TrimSpace(text)
	if i := strings.LastIndex(t, "[执行:"); i >= 0 {
		t = strings.TrimSpace(t[:i])
	}
	return strings.Join(strings.Fields(t), " ")
}

// amooPlaceholder 「等云端接手」这类回执不算真正的回复
func amooPlaceholder(text string) bool {
	for _, p := range []string{"已交给 Amoo", "已登记", "手机不在线", "等云端接手", "等 Amoo 处理"} {
		if strings.Contains(text, p) {
			return true
		}
	}
	return false
}

// syncAmooRepliesToTask 把云端会话里的回复补进本地任务，并把任务收尾成已完成。
// 没有这一步，电脑端只有去程没有回程：消息发出去了、云端也答了，本地任务却一直挂在「执行中」。
func (s *Server) syncAmooRepliesToTask(key string, m map[string]interface{}) {
	if key == "" || m == nil {
		return
	}
	t := s.tasks.FindByOwner("amoo:" + key)
	if t == nil {
		return
	}
	seen := make(map[string]bool, len(t.Log))
	for _, turn := range t.Log {
		if n := normTurn(turn.Text); n != "" {
			seen[n] = true
		}
	}
	gotReal := false
	for _, row := range historyRows(m) {
		if fmt.Sprint(row["who"]) != "amoo" {
			continue
		}
		txt := strings.TrimSpace(fmt.Sprint(row["text"]))
		if txt == "" || txt == "<nil>" {
			continue
		}
		n := normTurn(txt)
		if n == "" || seen[n] {
			continue
		}
		s.tasks.AppendTurn(t.ID, TaskTurn{Who: "amoo", Text: txt})
		seen[n] = true
		if !amooPlaceholder(txt) {
			gotReal = true
		}
	}
	if gotReal {
		s.tasks.SetStatus(t.ID, "done")
		s.notifyTasks(t.OwnerDevice)
	}
}

// runTaskText 按设置里选的执行方式跑一句话
func (s *Server) runTaskText(id, text string, byAmoo bool) AgentResult {
	mode := s.executorKind()
	if byAmoo {
		// 云端 Amoo 自己想好下发的，直接让本机动手，不再绕
		mode = "local"
	}
	switch mode {
	case "amoo":
		return AgentResult{OK: true, Op: "wait", Text: "已登记，等 Amoo 处理"}
	case "brain":
		if s.brain == nil || !s.brain.Available() {
			return AgentResult{OK: false, Op: "brain",
				Text: "选了「大模型执行」，但还没填模型 API Key。到设置里补一下，或者先把执行方式切回 Amoo。"}
		}
		reply, _, err := s.brain.Run("task:"+id, text, 8)
		if err != nil {
			return AgentResult{OK: false, Op: "brain", Text: "大模型没跑通：" + err.Error()}
		}
		return AgentResult{OK: true, Op: "brain", Text: reply}
	case "openclaw":
		if !hasOpenclaw() {
			return AgentResult{OK: false, Op: "openclaw",
				Text: "选了「openclaw 执行」，但这台电脑上没找到 openclaw。装好之后这里会自动用上 Step 的免费模型。"}
		}
		txt, err := openclawTurn(text, 10*time.Minute)
		if err != nil && strings.TrimSpace(txt) == "" {
			msg := err.Error()
			low := strings.ToLower(msg)
			switch {
			case strings.Contains(low, "no api key") || strings.Contains(low, "unauthorized") || strings.Contains(low, "401"):
				msg = "这台电脑上的 openclaw 还没配好模型凭证。在里面配好 StepFun 的 key 之后，这里就能用免费模型了。"
			case strings.Contains(low, "command not found") || strings.Contains(low, "not recognized"):
				msg = "这台电脑上还没装 openclaw。"
			}
			return AgentResult{OK: false, Op: "openclaw", Text: msg}
		}
		return AgentResult{OK: true, Op: "openclaw", Text: txt}
	}
	return s.agent.Exec(text, "task:"+id)
}

// execTaskAsync 在电脑上执行一条任务，把结果写回任务
func (s *Server) execTaskAsync(id, title, detail string) {
	if s.cfg.Mode == "relay" {
		return
	}
	// 有正文就用正文，标题只用来展示
	text := strings.TrimSpace(detail)
	if text == "" {
		text = title
	}
	src := "phone"
	if cur := s.tasks.Get(id); cur != nil && cur.Source != "" {
		src = cur.Source
	}
	if s.executorKind() == "amoo" {
		// 统一交给云端：登记之后必须真的把话送到云端会话里，
		// 只登记不发，任务就停在「等 Amoo 处理」再也没有下文（1.0.24 之前就是这样）
		s.tasks.Upsert(&Task{ID: id, Title: title, Detail: text, Status: "pending", Source: src})
		s.tasks.AddExecutor(id, "Amoo")
		sent := true
		if s.cfg.Mode != "relay" {
			_, sent = s.ensureAmooSession(id, text)
		}
		if sent {
			s.tasks.AppendTurn(id, TaskTurn{Who: "amoo", Text: "已交给 Amoo，等云端接手"})
		} else {
			s.tasks.AppendTurn(id, TaskTurn{Who: "amoo", Text: "手机不在线，这条没发出去"})
			s.tasks.SetStatus(id, "pending")
		}
		s.notifyTasks(s.selfID)
		return
	}
	res := s.runTaskText(id, text, false)
	status := "done"
	if !res.OK {
		status = "pending"
	}
	if res.NeedConfirm {
		status = "doing"
	}
	s.tasks.Upsert(&Task{ID: id, Title: title, Detail: res.Text, Status: status, Source: src})
	s.tasks.AddExecutor(id, executorLabel(res.Op))
	okFlag := res.OK
	s.tasks.AppendTurn(id, TaskTurn{Who: "amoo", Text: res.Text, OK: &okFlag})
	s.notifyTasks(s.selfID)
	log.Printf("[任务执行] %s -> %v", text, res.OK)
}

// execTaskSync 当场执行一条任务，执行完把最新任务返回（手机端立刻能拿到结果）
func (s *Server) execTaskSync(id, title, detail string, byAmoo bool) *Task {
	if s.cfg.Mode == "relay" {
		// 中转只是转发，绝不在中转机器上执行任何电脑操作
		return s.tasks.Upsert(&Task{ID: id, Title: title, Detail: "这条任务没有送到电脑端：中转不执行电脑操作",
			Status: "pending", Source: "phone"})
	}
	text := strings.TrimSpace(detail)
	if text == "" {
		text = title
	}
	src := "phone"
	if cur := s.tasks.Get(id); cur != nil && cur.Source != "" {
		src = cur.Source
	}
	if s.executorKind() == "amoo" && !byAmoo {
		// 任务统一交给云端：登记 + 确保有一条 Amoo 会话把话送出去。
		// 会话只在第一次建，之后复用（Owner 里记着 key），不会每条消息都开新的。
		t := s.tasks.Upsert(&Task{ID: id, Title: title, Detail: text, Status: "pending", Source: src})
		okAmoo := true
		if s.cfg.Mode != "relay" {
			_, okAmoo = s.ensureAmooSession(t.ID, text)
		}
		if okAmoo {
			s.tasks.AddExecutor(id, "Amoo")
			s.tasks.AppendTurn(id, TaskTurn{Who: "amoo", Text: "已交给 Amoo，等云端接手"})
		} else {
			s.tasks.AppendTurn(id, TaskTurn{Who: "amoo", Text: "手机不在线，这条没发出去"})
			s.tasks.SetStatus(id, "pending")
		}
		s.notifyTasks(s.selfID)
		return t
	}
	res := s.runTaskText(id, text, byAmoo)
	status := "done"
	if !res.OK {
		status = "pending"
	}
	if res.NeedConfirm {
		status = "doing"
	}
	log.Printf("[任务执行] %s -> %v", text, res.OK)
	s.tasks.Upsert(&Task{ID: id, Title: title, Detail: res.Text, Status: status, Source: src})
	s.tasks.AddExecutor(id, executorLabel(res.Op))
	okFlag := res.OK
	s.tasks.AppendTurn(id, TaskTurn{Who: "amoo", Text: res.Text, OK: &okFlag})
	s.notifyTasks(s.selfID)
	if out := s.tasks.Get(id); out != nil {
		return out
	}
	return s.tasks.Upsert(&Task{ID: id, Title: title, Detail: res.Text, Status: status, Source: src})
}

// handleTaskLog 任务详情的对话存档：POST {device,id,who,text,ok}
func (s *Server) handleTaskLog(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只接受 POST"})
		return
	}
	var body struct {
		Device string `json:"device"`
		ID     string `json:"id"`
		Who    string `json:"who"`
		Text   string `json:"text"`
		File   string `json:"file"`
		OK     *bool  `json:"ok"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.ID == "" {
		writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "缺少任务 id"})
		return
	}
	if body.Who != "me" && body.Who != "amoo" {
		body.Who = "amoo"
	}
	t, ok := s.tasks.AppendTurn(body.ID, TaskTurn{Who: body.Who, Text: body.Text, File: body.File, OK: body.OK})
	if !ok {
		writeJSON(w, 404, map[string]interface{}{"ok": false, "error": "没有这条任务"})
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": true, "task": t})
}

// handleTasksReload 把本地副本清掉，逼着从 Amoo 整段重拉一次。
// POST /api/tasks/reload  body: {"id":"amoo:<key>"}；不传 id 就全清。
// 只清副本和游标，Amoo 那边一条都不动。
func (s *Server) handleTasksReload(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]interface{}{"ok": false, "error": "只支持 POST"})
		return
	}
	var body struct {
		ID string `json:"id"`
	}
	raw, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if len(raw) > 0 {
		_ = json.Unmarshal(raw, &body)
	}
	id := strings.TrimSpace(body.ID)
	key := ""
	if id != "" {
		if !strings.HasPrefix(id, "amoo:") {
			writeJSON(w, 400, map[string]interface{}{"ok": false, "error": "只有 Amoo 会话需要从 Amoo 重拉"})
			return
		}
		key = strings.TrimPrefix(id, "amoo:")
	}
	convs := globalLinkStore.ClearAll()
	live := s.liveReset(key)
	// 手机上也有一份副本：能连上就顺手清掉，它下次会从 Amoo 重新读
	phoneCleared := false
	if key != "" && s.finder != nil {
		if p, ok := s.livePhone(); ok {
			if _, err := s.lanGet(p, "/link2-reset?key="+url.QueryEscape(key), 5*time.Second); err == nil {
				phoneCleared = true
			}
		}
	}
	// 隐藏名单不清：那是用户自己的选择，和副本错乱无关
	writeJSON(w, 200, map[string]interface{}{
		"ok": true, "clearedConvs": convs, "clearedLive": live, "key": key, "phoneCleared": phoneCleared,
		"note": "副本已清，重新打开任务就会从 Amoo 整段拉",
	})
}

// handleTaskHistory 读 Amoo 会话的真实对话记录：GET /api/tasks/history?device=&id=amoo:<key>
// Amoo 的任务列表和解话存在手机本机的通道里，电脑端只负责拿过来显示。
func (s *Server) handleTaskHistory(w http.ResponseWriter, r *http.Request) {
	if !s.checkToken(w, r) {
		return
	}
	id := strings.TrimSpace(r.URL.Query().Get("id"))
	device := strings.TrimSpace(r.URL.Query().Get("device"))
	key := strings.TrimPrefix(id, "amoo:")
	if key == "" || key == id {
		writeJSON(w, 200, map[string]interface{}{"ok": true, "log": []interface{}{}})
		return
	}
	limit := 60
	if v := strings.TrimSpace(r.URL.Query().Get("limit")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 && n <= 300 {
			limit = n
		}
	}
	// 带 since 就是增量拉取
	sinceStr := strings.TrimSpace(r.URL.Query().Get("since"))
	if sinceStr != "" {
		var since int64
		if n, err := strconv.ParseInt(sinceStr, 10, 64); err == nil {
			since = n
		}
		// 实时通道推过来的增量：本地就有，直接给，不用问手机
		s.liveSubscribe(key)
		if rows, seq, ok := s.liveSince(key, since); ok {
			payload := map[string]interface{}{"ok": true, "log": rows, "seq": seq, "via": "live"}
			s.syncAmooRepliesToTask(key, payload)
			writeJSON(w, 200, payload)
			return
		}
		if m, ok := s.phoneSync(device, key, since); ok {
			s.syncAmooRepliesToTask(key, m)
			writeJSON(w, 200, m)
			return
		}
		// 增量这条路不通就退回整段读，别把界面留空
		if m, ok := s.phoneGwHistory(device, key, limit); ok {
			s.syncAmooRepliesToTask(key, m)
			writeJSON(w, 200, m)
			return
		}
		writeJSON(w, 200, map[string]interface{}{"ok": false, "log": []interface{}{}, "error": "手机上的 Amoo 通道没接通"})
		return
	}
	s.liveSubscribe(key)
	if m, ok := s.phoneGwHistory(device, key, limit); ok {
		// 整段读到的同时订阅这个会话，消息也存进实时缓存，
		// 否则后面按 seq 增量拉会出现「有 seq、没消息」的空洞
		if v, _ := m["seq"].(float64); v > 0 {
			var rows []map[string]interface{}
			if raw, ok2 := m["log"].([]interface{}); ok2 {
				for _, r := range raw {
					if o, ok3 := r.(map[string]interface{}); ok3 {
						rows = append(rows, o)
					}
				}
			}
			s.liveSeed(key, int64(v), rows)
		}
		s.syncAmooRepliesToTask(key, m)
		writeJSON(w, 200, m)
		return
	}
	writeJSON(w, 200, map[string]interface{}{"ok": false, "log": []interface{}{}, "error": "手机上的 Amoo 通道没接通"})
}
