package main

import (
	"encoding/json"
	"testing"
)

// l2 推送进来的消息，任务详情接口必须能读到，且顺序/去重正确
func TestL2FeedsTaskHistory(t *testing.T) {
	s := &Server{}
	conv := "agent:main:bridge"

	frame := map[string]interface{}{
		"t":    "l2",
		"conv": conv,
		"seq":  float64(3),
		"msgs": []interface{}{
			map[string]interface{}{"v": float64(1), "id": "a", "seq": float64(2), "conv": conv, "role": "assistant", "text": "第二条", "ts": float64(2000)},
			map[string]interface{}{"v": float64(1), "id": "b", "seq": float64(1), "conv": conv, "role": "user", "text": "第一条", "ts": float64(1000)},
			map[string]interface{}{"v": float64(1), "id": "c", "seq": float64(3), "conv": conv, "role": "assistant", "text": "第三条", "ts": float64(3000)},
		},
	}
	raw, _ := json.Marshal(frame)
	s.handleLive(string(raw))

	rows, seq, ok := s.liveSince(conv, 0)
	if !ok || len(rows) != 3 {
		t.Fatalf("任务详情缓存没收到 l2 的数据: ok=%v len=%d", ok, len(rows))
	}
	if seq != 3 {
		t.Fatalf("seq 不对: %d", seq)
	}
	want := []string{"第一条", "第二条", "第三条"}
	for i, w := range want {
		m, _ := rows[i].(map[string]interface{})
		if m == nil || m["text"] != w {
			t.Fatalf("顺序错乱，第 %d 条期望 %q，实际 %v", i, w, rows)
		}
	}
	// 增量：只拿 seq>2 的
	inc, _, _ := s.liveSince(conv, 2)
	if len(inc) != 1 {
		t.Fatalf("增量不对: %d", len(inc))
	}
	// 同一条再来一次：不能变多
	s.handleLive(string(raw))
	rows2, _, _ := s.liveSince(conv, 0)
	if len(rows2) != 3 {
		t.Fatalf("重复推送没去重: %d", len(rows2))
	}
}

// 这正是错乱的直接原因：seq 传 int64 时旧代码读成 0，所有消息都变成 seq=0
func TestLiveItemKeepsSeqType(t *testing.T) {
	it := liveItem(map[string]interface{}{
		"who": "me", "text": "x", "seq": int64(7), "ts": int64(1234),
	})
	if it == nil {
		t.Fatal("不该为空")
	}
	if got := itemSeq(it); got != 7 {
		t.Fatalf("int64 的 seq 被丢了: %d", got)
	}
	if it["ts"] != int64(1234) {
		t.Fatalf("int64 的 ts 被丢了: %v", it["ts"])
	}
	// files 也要一路带过去
	it2 := liveItem(map[string]interface{}{
		"who": "me", "text": "带图", "seq": int64(8),
		"files": []interface{}{map[string]interface{}{"kind": "image", "hash": "ab", "name": "a.png"}},
	})
	if it2 == nil || it2["files"] == nil {
		t.Fatal("files 丢了")
	}
}
