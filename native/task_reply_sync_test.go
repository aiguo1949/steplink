package main

import "testing"

// 云端回了话，本地任务要收到回执并收尾
func TestSyncAmooRepliesToTask(t *testing.T) {
	s := newTestServer(t)
	tk := s.tasks.Upsert(&Task{Title: "下载壁纸", Detail: "下载壁纸", Source: "desktop", OwnerDevice: s.selfID, Status: "pending"})
	s.tasks.SetOwner(tk.ID, "amoo:key-1")

	payload := map[string]interface{}{
		"log": []interface{}{
			map[string]interface{}{"who": "amoo", "text": "已交给 Amoo，等云端接手"},
			map[string]interface{}{"who": "amoo", "text": "已下载好了，就在桌面上"},
		},
	}
	s.syncAmooRepliesToTask("key-1", payload)

	got := s.tasks.Get(tk.ID)
	if got == nil {
		t.Fatal("任务不见了")
	}
	if got.Status != "done" {
		t.Fatalf("状态应变成 done，实际 %s", got.Status)
	}
	n := 0
	for _, turn := range got.Log {
		if turn.Who == "amoo" && turn.Text == "已下载好了，就在桌面上" {
			n++
		}
	}
	if n != 1 {
		t.Fatalf("云端回复应写入 1 次，实际 %d 次", n)
	}

	// 再同步一次不能写重复
	s.syncAmooRepliesToTask("key-1", payload)
	got = s.tasks.Get(tk.ID)
	n = 0
	for _, turn := range got.Log {
		if turn.Who == "amoo" && turn.Text == "已下载好了，就在桌面上" {
			n++
		}
	}
	if n != 1 {
		t.Fatalf("重复同步后应仍为 1 条，实际 %d 条", n)
	}
}

// 只有占位回执时不能把任务判成做完
func TestAmooPlaceholderNotDone(t *testing.T) {
	s := newTestServer(t)
	tk := s.tasks.Upsert(&Task{Title: "x", Detail: "x", Source: "desktop", OwnerDevice: s.selfID, Status: "pending"})
	s.tasks.SetOwner(tk.ID, "amoo:key-2")
	s.syncAmooRepliesToTask("key-2", map[string]interface{}{
		"log": []interface{}{map[string]interface{}{"who": "amoo", "text": "已交给 Amoo，等云端接手"}},
	})
	if got := s.tasks.Get(tk.ID); got.Status == "done" {
		t.Fatal("只有占位回执不该判成已完成")
	}
}

// 同一句话带不带执行标记都算同一条，不能重复写
func TestSyncDedupIgnoresExecTag(t *testing.T) {
	s := newTestServer(t)
	tk := s.tasks.Upsert(&Task{Title: "x", Detail: "x", Source: "desktop", OwnerDevice: s.selfID, Status: "pending"})
	s.tasks.SetOwner(tk.ID, "amoo:key-3")
	s.tasks.AppendTurn(tk.ID, TaskTurn{Who: "amoo", Text: "收到"})

	s.syncAmooRepliesToTask("key-3", map[string]interface{}{
		"log": []interface{}{
			map[string]interface{}{"who": "amoo", "text": "收到\n\n[执行:openclaw]"},
			map[string]interface{}{"who": "amoo", "text": "收到"},
		},
	})

	n := 0
	for _, turn := range s.tasks.Get(tk.ID).Log {
		if turn.Who == "amoo" {
			n++
		}
	}
	if n != 1 {
		t.Fatalf("应只有 1 条 amoo 消息，实际 %d 条", n)
	}
}
