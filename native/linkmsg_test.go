package main

import (
	"testing"
)

func TestLinkStoreOrderAndDedupe(t *testing.T) {
	s := NewLinkStore()
	for _, seq := range []int64{103, 101, 102} {
		s.Put(&LinkMsg{Conv: "c1", ID: LinkID("c1", seq, "m"), Seq: seq, Text: "x"})
	}
	all := s.List("c1", 0)
	if len(all) != 3 || all[0].Seq != 101 || all[2].Seq != 103 {
		t.Fatalf("排序不对: %+v", all)
	}
	if s.LastSeq("c1") != 103 {
		t.Fatalf("lastSeq 不对: %d", s.LastSeq("c1"))
	}
	// 同一条重复到达必须被挡掉
	if s.Put(&LinkMsg{Conv: "c1", ID: LinkID("c1", int64(103), "m"), Seq: 103, Text: "x"}) {
		t.Fatal("重复消息没被挡掉")
	}
	if len(s.List("c1", 0)) != 3 {
		t.Fatal("重复消息改变了数量")
	}
	// 增量
	if inc := s.Since("c1", 101); len(inc) != 2 {
		t.Fatalf("增量条数不对: %d", len(inc))
	}
}

func TestLinkStoreSeqZeroOccupiesFront(t *testing.T) {
	s := NewLinkStore()
	s.Put(&LinkMsg{Conv: "c2", ID: "a", Seq: 5, Text: "已确认"})
	s.Put(&LinkMsg{Conv: "c2", ID: "b", Seq: 0, Text: "本地占位"})
	all := s.List("c2", 0)
	if len(all) != 2 {
		t.Fatalf("条数不对: %d", len(all))
	}
	if all[0].Text != "本地占位" {
		t.Fatalf("没有 seq 的消息应该排在前面: %+v", all)
	}
	// 占位不能污染 lastSeq
	if s.LastSeq("c2") != 5 {
		t.Fatalf("lastSeq 被占位污染: %d", s.LastSeq("c2"))
	}
}

func TestLinkMediaAtomicSave(t *testing.T) {
	dir := t.TempDir()
	m := NewLinkMedia(dir)
	data := []byte("hello-image-bytes")
	hash := "ab12cd34"

	if m.Exists(FImage, hash, "a.png") {
		t.Fatal("不该存在")
	}
	p, err := m.Save(FImage, hash, "a.png", data)
	if err != nil {
		t.Fatalf("保存失败: %v", err)
	}
	if !m.Exists(FImage, hash, "a.png") {
		t.Fatal("保存后应该存在")
	}
	// 路径里必须是 hash 命名，不能带原始文件名
	if filepathBase(p) != hash+".png" {
		t.Fatalf("文件名应该是 hash: %s", p)
	}
	// 再存一次同样内容：直接复用，不重写
	if _, err := m.Save(FImage, hash, "a.png", data); err != nil {
		t.Fatalf("重复保存失败: %v", err)
	}
	got, err := m.Read(FImage, hash, "a.png")
	if err != nil || string(got) != string(data) {
		t.Fatalf("读回不一致: %v", err)
	}
	if m.TotalBytes() != int64(len(data)) {
		t.Fatalf("占用统计不对: %d", m.TotalBytes())
	}
}

func TestLinkMediaTrim(t *testing.T) {
	dir := t.TempDir()
	m := NewLinkMedia(dir)
	for _, h := range []string{"aa11", "bb22", "cc33"} {
		if _, err := m.Save(FFile, h, "f.bin", []byte("1234567890")); err != nil {
			t.Fatalf("保存失败: %v", err)
		}
	}
	if m.TotalBytes() != 30 {
		t.Fatalf("占用不对: %d", m.TotalBytes())
	}
	removed := m.Trim(10) // 只留一份
	if removed != 2 {
		t.Fatalf("应该清掉 2 个，实际 %d", removed)
	}
	if m.TotalBytes() > 10 {
		t.Fatalf("清理后仍超限: %d", m.TotalBytes())
	}
}

func filepathBase(p string) string {
	i := len(p) - 1
	for i >= 0 && p[i] != '/' && p[i] != '\\' {
		i--
	}
	return p[i+1:]
}
