package main

// 电脑端媒体文件层（协议 v1）。
//
// 目录：<data>/images/ab/<hash>.jpg、<data>/files/ab/<hash>.<ext>
// 和手机端同一套命名规则，所以两端算出来的文件名一致，不需要同步路径。

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
)

type LinkMedia struct {
	mu   sync.RWMutex
	base string
}

func NewLinkMedia(base string) *LinkMedia {
	m := &LinkMedia{base: base}
	_ = os.MkdirAll(filepath.Join(base, "images"), 0o755)
	_ = os.MkdirAll(filepath.Join(base, "files"), 0o755)
	return m
}

func (m *LinkMedia) root(kind string) string {
	if kind == FImage {
		return filepath.Join(m.base, "images")
	}
	return filepath.Join(m.base, "files")
}

// PathOf hash -> 本地路径；分两级目录，避免单目录文件过多
func (m *LinkMedia) PathOf(kind, hash, name string) string {
	if len(hash) < 4 {
		return ""
	}
	ext := extOf(name, "")
	if kind == FImage && ext == "" {
		ext = ".jpg"
	}
	dir := filepath.Join(m.root(kind), hash[:2])
	_ = os.MkdirAll(dir, 0o755)
	return filepath.Join(dir, hash+ext)
}

func extOf(name, fallback string) string {
	i := strings.LastIndex(name, ".")
	if i > 0 && len(name)-i <= 8 {
		return strings.ToLower(name[i:])
	}
	return fallback
}

// Exists 本地是否已有这份文件
func (m *LinkMedia) Exists(kind, hash, name string) bool {
	p := m.PathOf(kind, hash, name)
	if p == "" {
		return false
	}
	fi, err := os.Stat(p)
	return err == nil && fi.Size() > 0
}

// Save 原子写入：先写 .tmp，再改名。断电也不会留下半截文件。
func (m *LinkMedia) Save(kind, hash, name string, data []byte) (string, error) {
	if len(data) == 0 {
		return "", fmt.Errorf("空数据")
	}
	dst := m.PathOf(kind, hash, name)
	if dst == "" {
		return "", fmt.Errorf("hash 无效")
	}
	if fi, err := os.Stat(dst); err == nil && fi.Size() == int64(len(data)) {
		return dst, nil // 已经有同样的文件，秒过
	}
	tmp := dst + ".tmp"
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		return "", err
	}
	if fi, err := os.Stat(tmp); err != nil || fi.Size() != int64(len(data)) {
		_ = os.Remove(tmp)
		return "", fmt.Errorf("写入不完整")
	}
	_ = os.Remove(dst)
	if err := os.Rename(tmp, dst); err != nil {
		_ = os.Remove(tmp)
		return "", err
	}
	return dst, nil
}

func (m *LinkMedia) Read(kind, hash, name string) ([]byte, error) {
	p := m.PathOf(kind, hash, name)
	if p == "" {
		return nil, fmt.Errorf("hash 无效")
	}
	return os.ReadFile(p)
}

// Trim 按最后访问时间清到 keepBytes 以内，返回清掉的文件数
func (m *LinkMedia) Trim(keepBytes int64) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	type item struct {
		path string
		size int64
		mod  int64
	}
	var all []item
	var total int64
	for _, kind := range []string{FImage, FFile} {
		root := m.root(kind)
		_ = filepath.Walk(root, func(p string, info os.FileInfo, err error) error {
			if err != nil || info == nil || info.IsDir() {
				return nil
			}
			all = append(all, item{p, info.Size(), info.ModTime().UnixNano()})
			total += info.Size()
			return nil
		})
	}
	if total <= keepBytes {
		return 0
	}
	sort.Slice(all, func(i, j int) bool { return all[i].mod < all[j].mod })
	removed := 0
	for _, it := range all {
		if total <= keepBytes {
			break
		}
		if err := os.Remove(it.path); err == nil {
			total -= it.size
			removed++
		}
	}
	return removed
}

// TotalBytes 目录占用
func (m *LinkMedia) TotalBytes() int64 {
	var total int64
	for _, kind := range []string{FImage, FFile} {
		_ = filepath.Walk(m.root(kind), func(p string, info os.FileInfo, err error) error {
			if err != nil || info == nil || info.IsDir() {
				return nil
			}
			total += info.Size()
			return nil
		})
	}
	return total
}
