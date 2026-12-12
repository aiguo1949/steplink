package main

// 统一消息结构（协议 v1）的电脑端实现。
//
// 电脑端只做三件事：收、按 seq 排、去重。不做格式转换——转换只发生在手机端，
// 这样两端就不会各转一次、各错一次。

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"sync"
)

// LinkFile 一条附件。路径不进消息体，文件靠 hash 定位。
type LinkFile struct {
	Kind  string `json:"kind,omitempty"`  // image / file
	Hash  string `json:"hash,omitempty"`  // 内容 hash，两端一致
	Name  string `json:"name,omitempty"`  // 文件名（展示用）
	Size  int64  `json:"size,omitempty"`  // 字节
	Thumb string `json:"thumb,omitempty"` // 内联缩略图 w<宽>h<高>:base64
}

// LinkMsg 一条消息
type LinkMsg struct {
	V     int        `json:"v"`
	Kind  string     `json:"kind,omitempty"` // msg
	ID    string     `json:"id,omitempty"`   // 幂等键
	Seq   int64      `json:"seq,omitempty"`  // 排序唯一依据
	Conv  string     `json:"conv,omitempty"` // 会话
	Role  string     `json:"role,omitempty"` // user / assistant
	Src   string     `json:"src,omitempty"`  // phone / pc / amoo
	Text  string     `json:"text,omitempty"` // 纯文字
	Files []LinkFile `json:"files,omitempty"`
	State string     `json:"state,omitempty"` // sending / sent / failed
	Ts    int64      `json:"ts,omitempty"`
	Think string     `json:"think,omitempty"`
	Tools []string   `json:"tools,omitempty"`
}

const (
	LinkV      = 1
	FImage     = "image"
	FFile      = "file"
	StSending  = "sending"
	StSent     = "sent"
	StFailed   = "failed"
	MaxPerConv = 500
)

// LinkID 派生稳定 id（和手机端同算法：seconds 位由调用方保证一致）
func LinkID(parts ...interface{}) string {
	h := sha256.New()
	for _, p := range parts {
		fmt.Fprintf(h, "%v|", p)
	}
	sum := h.Sum(nil)
	return hex.EncodeToString(sum[:8])
}

// ParseLinkMsg 解码一条消息
func ParseLinkMsg(raw []byte) (*LinkMsg, error) {
	var m LinkMsg
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, err
	}
	if m.V == 0 {
		m.V = LinkV
	}
	if m.State == "" {
		m.State = StSent
	}
	return &m, nil
}

// LinkStore 消息缓存：按会话分桶、按 seq 排序、按「会话 + id」去重
//
// 两处修过的坑：
//  1. 去重必须是「会话内去重」。以前 ids 是全局一张表，不同会话的消息 id 撞了
//     （两边都从 1 开始编号就会撞），后到的那条直接被丢掉，结果就是有些任务的
//     对话缺一大截、甚至一条任务打开看到的是别人的内容。
//  2. 没有 seq 的消息以前被塞成 -1、-2、-3…，按 seq 升序排就把顺序彻底翻过来了。
//     现在不带 seq 的消息不再改写 Seq，排序时保持到达顺序、排在带 seq 的后面。
type LinkStore struct {
	mu    sync.RWMutex
	convs map[string][]*LinkMsg
	ids   map[string]bool // conv + "\x00" + id
	ver   int64
}

func NewLinkStore() *LinkStore {
	return &LinkStore{
		convs: map[string][]*LinkMsg{},
		ids:   map[string]bool{},
	}
}

func (s *LinkStore) idKey(conv, id string) string {
	return conv + "\x00" + id
}

// linkLess 排序规则（保持原来的界面语义）：
// 不带 seq 的是本地占位消息，排在前面、彼此保持到达顺序；带 seq 的按 seq 升序跟在后面。
func linkLess(a, b *LinkMsg) bool {
	if a.Seq > 0 && b.Seq > 0 {
		return a.Seq < b.Seq
	}
	if a.Seq > 0 {
		return false
	}
	if b.Seq > 0 {
		return true
	}
	return false
}

// Put 装一条；返回是否真的新增
func (s *LinkStore) Put(m *LinkMsg) bool {
	if m == nil || m.Conv == "" {
		return false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if m.ID != "" {
		k := s.idKey(m.Conv, m.ID)
		if s.ids[k] {
			return false
		}
		s.ids[k] = true
	}
	bucket := append(s.convs[m.Conv], m)
	sort.SliceStable(bucket, func(i, j int) bool { return linkLess(bucket[i], bucket[j]) })
	for len(bucket) > MaxPerConv {
		old := bucket[0]
		if old.ID != "" {
			delete(s.ids, s.idKey(old.Conv, old.ID))
		}
		bucket = bucket[1:]
	}
	s.convs[m.Conv] = bucket
	s.ver++
	return true
}

// List 会话全量（按 seq 升序，无 seq 的按到达顺序在后）
func (s *LinkStore) List(conv string, limit int) []*LinkMsg {
	s.mu.RLock()
	defer s.mu.RUnlock()
	bucket := s.convs[conv]
	if len(bucket) == 0 {
		return nil
	}
	out := make([]*LinkMsg, len(bucket))
	copy(out, bucket)
	if limit > 0 && len(out) > limit {
		out = out[len(out)-limit:]
	}
	return out
}

// Since 增量：seq 之后的消息（断线补差）。since<=0 时把不带 seq 的也带上，
// 否则这些消息永远补不回来。
func (s *LinkStore) Since(conv string, seq int64) []*LinkMsg {
	all := s.List(conv, 0)
	out := make([]*LinkMsg, 0, len(all))
	for _, m := range all {
		if m.Seq > seq || (seq <= 0 && m.Seq <= 0) {
			out = append(out, m)
		}
	}
	return out
}

// LastSeq 会话里最大的真 seq
func (s *LinkStore) LastSeq(conv string) int64 {
	all := s.List(conv, 0)
	for i := len(all) - 1; i >= 0; i-- {
		if all[i].Seq > 0 {
			return all[i].Seq
		}
	}
	return 0
}

// Version 数据版本，界面用它判断要不要重绘
func (s *LinkStore) Version() int64 {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.ver
}

// ClearAll 清掉全部会话的缓存（两端对不上号时，从 Amoo 整段重拉前用）
func (s *LinkStore) ClearAll() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := len(s.convs)
	s.convs = map[string][]*LinkMsg{}
	s.ids = map[string]bool{}
	s.ver++
	return n
}

// Clear 清掉一个会话
func (s *LinkStore) Clear(conv string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prefix := conv + "\x00"
	for k := range s.ids {
		if strings.HasPrefix(k, prefix) {
			delete(s.ids, k)
		}
	}
	delete(s.convs, conv)
	s.ver++
}

/* ---------------- 全局实例（传输层 v1） ---------------- */

var globalLinkStore = NewLinkStore()

var globalLinkMedia *LinkMedia

// InitLink2 准备消息缓存和媒体目录。base 为空时落在当前目录下。
func InitLink2(base string) {
	if base == "" {
		base = "StepLink-data"
	}
	globalLinkMedia = NewLinkMedia(base)
}

func linkMedia() *LinkMedia {
	if globalLinkMedia == nil {
		InitLink2("")
	}
	return globalLinkMedia
}
