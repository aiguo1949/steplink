package main

import (
	"os"
	"testing"
)

// 跨端契约：手机端 LinkMsg 产出的 JSON，电脑端必须原样解析出同样的字段
func TestLinkContract(t *testing.T) {
	raw, err := os.ReadFile("/tmp/contract.json")
	if err != nil {
		t.Skip("没有手机端样本，跳过")
	}
	m, err := ParseLinkMsg(raw)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if m.Seq != 207 || m.Conv != "agent:main:demo" || m.Role != "user" {
		t.Fatalf("字段不对: %+v", m)
	}
	if m.Text != "这两个图" {
		t.Fatalf("正文不该带附件行: %q", m.Text)
	}
	if len(m.Files) != 2 {
		t.Fatalf("附件数量不对: %d", len(m.Files))
	}
	if m.Files[0].Kind != FImage || m.Files[0].Hash == "" {
		t.Fatalf("图片附件不对: %+v", m.Files[0])
	}
	if m.Files[1].Kind != FFile || m.Files[1].Name != "报价单.xlsx" {
		t.Fatalf("文件附件不对: %+v", m.Files[1])
	}
	// 同一份数据放进缓存后要能按 seq 取到
	s := NewLinkStore()
	if !s.Put(m) {
		t.Fatal("入库失败")
	}
	if len(s.Since(m.Conv, 206)) != 1 {
		t.Fatal("增量取不到")
	}
}
