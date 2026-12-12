package main

import "testing"

func row(seq float64, who, text string) map[string]interface{} {
	return map[string]interface{}{"seq": seq, "who": who, "text": text, "timestamp": float64(1000)}
}

func TestLiveCache(t *testing.T) {
	s := &Server{}
	batch := []map[string]interface{}{row(3, "amoo", "c"), row(1, "me", "a"), row(2, "amoo", "b")}
	s.liveSeed("k1", 3, batch)

	rows, seq, ok := s.liveSince("k1", 0)
	if !ok || len(rows) != 3 || seq != 3 {
		t.Fatalf("全量不对: ok=%v len=%d seq=%d", ok, len(rows), seq)
	}
	// 顺序必须按 seq 升序
	for i, want := range []string{"a", "b", "c"} {
		m, _ := rows[i].(map[string]interface{})
		if m == nil || m["text"] != want {
			t.Fatalf("排序不对: %v", rows)
		}
	}
	// 重复喂同一批：不能变多
	s.liveAdd("k1", 3, batch)
	rows2, _, _ := s.liveSince("k1", 0)
	if len(rows2) != 3 {
		t.Fatalf("重复没去重: %d", len(rows2))
	}
	// 增量只回后面的
	inc, _, _ := s.liveSince("k1", 1)
	if len(inc) != 2 {
		t.Fatalf("增量不对: %d", len(inc))
	}
	// 没缓存要返回 false，让上层去问手机
	if _, _, ok := s.liveSince("nope", 0); ok {
		t.Fatal("空缓存不该返回 true")
	}
}

func TestLiveItemSkipsEmpty(t *testing.T) {
	if liveItem(map[string]interface{}{"seq": float64(1)}) != nil {
		t.Fatal("空消息应该被跳过")
	}
	it := liveItem(row(9, "", "hello"))
	if it == nil || it["who"] != "amoo" {
		t.Fatalf("默认 who 不对: %+v", it)
	}
}
