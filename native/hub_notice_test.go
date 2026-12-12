package main

import "testing"

// 成群的通知不能把聊天记录挤出历史
func TestNoticeDoesNotEvictChat(t *testing.T) {
	r := &Room{Code: "T1", members: map[*WS]*Member{}, virtual: map[string][]map[string]interface{}{}}
	for i := 0; i < 3; i++ {
		r.Push(map[string]interface{}{"kind": "text", "id": "c" + string(rune('a'+i)), "ts": int64(1000 + i)})
	}
	for i := 0; i < historyMax+50; i++ {
		r.Push(map[string]interface{}{"kind": "notice", "id": "n", "ts": int64(2000 + i)})
	}
	chats := 0
	for _, m := range r.History(0) {
		if !isNotice(m) {
			chats++
		}
	}
	if chats != 3 {
		t.Fatalf("聊天记录被挤掉：还剩 %d 条", chats)
	}
	if n := len(r.notices); n != noticeMax {
		t.Fatalf("通知队列上限不对：%d", n)
	}
	// 合并后仍按时间递增
	all := r.History(0)
	for i := 1; i < len(all); i++ {
		if msgTs(all[i]) < msgTs(all[i-1]) {
			t.Fatalf("合并后时间乱序，位置 %d", i)
		}
	}
}
