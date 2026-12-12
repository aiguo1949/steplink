package main

// 更新包校验相关的判断：选错字段会让「该拒绝的包」被放行，所以单独测。

import (
	"encoding/json"
	"testing"
)

func TestManifestShaPick(t *testing.T) {
	raw := []byte(`{
		"version":"1.0.99",
		"desktop":"http://x/StepLink-v1.0.99.exe",
		"relay":"http://x/StepLink-Relay-v1.0.99.exe",
		"desktop_sha256":"  AAAA  ",
		"relay_sha256":"BBBB"
	}`)
	var m updateManifest
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatal(err)
	}
	if got := m.wantSHA(false); got != "aaaa" {
		t.Fatalf("电脑端应取 desktop_sha256 并转小写去空格，实际 %q", got)
	}
	if got := m.wantSHA(true); got != "bbbb" {
		t.Fatalf("中转端应取 relay_sha256，实际 %q", got)
	}
}

// 清单里没有校验值时必须返回空，调用方据此拒绝更新（不能默默放行）
func TestManifestWithoutShaIsEmpty(t *testing.T) {
	var m updateManifest
	_ = json.Unmarshal([]byte(`{"version":"1.0.99"}`), &m)
	if m.wantSHA(false) != "" || m.wantSHA(true) != "" {
		t.Fatal("没有校验值时应返回空，让上层拒绝更新")
	}
}
