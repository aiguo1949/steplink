package main

// 电脑操作引擎的解析与执行测试：用临时 HOME 跑，不碰真实用户目录。

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func newTestAgent(t *testing.T) (*Agent, string) {
	t.Helper()
	home := t.TempDir()
	for _, d := range []string{"Desktop", "Documents", "Downloads", "Pictures"} {
		if err := os.MkdirAll(filepath.Join(home, d), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	return NewAgent(), home
}

func TestCreateFolder(t *testing.T) {
	a, home := newTestAgent(t)
	cases := []string{
		"在桌面新建一个叫周报的文件夹",
		"帮我创建文件夹 项目资料 在桌面",
		"在桌面建个文件夹叫测试目录",
		"桌面新建文件夹「素材库」",
		"新建一个文件夹，名字是 备份",
	}
	for _, c := range cases {
		res := a.Exec(c, "dev1")
		if !res.OK {
			t.Fatalf("[%s] 失败: %s", c, res.Text)
		}
	}
	ents, _ := os.ReadDir(filepath.Join(home, "Desktop"))
	if len(ents) < 3 {
		t.Fatalf("桌面只创建了 %d 个文件夹", len(ents))
	}
	if _, err := os.Stat(filepath.Join(home, "Desktop", "周报")); err != nil {
		t.Fatalf("周报 没建出来")
	}
}

func TestCreateFileWithContent(t *testing.T) {
	a, home := newTestAgent(t)
	res := a.Exec("在文档新建一个叫备忘.txt 的文件，内容写上今天开会", "dev1")
	if !res.OK {
		t.Fatalf("失败: %s", res.Text)
	}
	data, err := os.ReadFile(filepath.Join(home, "Documents", "备忘.txt"))
	if err != nil {
		t.Fatalf("文件没写出来: %v", err)
	}
	if !strings.Contains(string(data), "今天开会") {
		t.Fatalf("内容不对: %s", string(data))
	}
}

func TestList(t *testing.T) {
	a, _ := newTestAgent(t)
	a.Exec("在桌面新建一个叫甲文件夹的文件夹", "d")
	a.Exec("在桌面新建一个叫乙文件夹的文件夹", "d")
	res := a.Exec("看看桌面上有什么", "d")
	if !res.OK || !strings.Contains(res.Text, "甲文件夹") {
		t.Fatalf("列表不对: %s", res.Text)
	}
}

func TestRename(t *testing.T) {
	a, home := newTestAgent(t)
	a.Exec("在桌面新建一个叫旧名字的文件夹", "d")
	res := a.Exec("把桌面上的旧名字重命名为新名字", "d")
	if !res.OK {
		t.Fatalf("失败: %s", res.Text)
	}
	if _, err := os.Stat(filepath.Join(home, "Desktop", "新名字")); err != nil {
		t.Fatalf("没改名: %v", err)
	}
}

func TestDeleteNeedsConfirm(t *testing.T) {
	a, home := newTestAgent(t)
	a.Exec("在桌面新建一个叫待删的文件夹", "d")
	res := a.Exec("删除桌面上的待删", "d")
	if !res.OK || !res.NeedConfirm {
		t.Fatalf("应该要求确认: %+v", res)
	}
	if _, err := os.Stat(filepath.Join(home, "Desktop", "待删")); err != nil {
		t.Fatalf("确认前就被删了")
	}
	res2 := a.Exec("确认", "d")
	if !res2.OK {
		t.Fatalf("确认后删除失败: %s", res2.Text)
	}
	if _, err := os.Stat(filepath.Join(home, "Desktop", "待删")); !os.IsNotExist(err) {
		t.Fatalf("没删掉")
	}
}

func TestDeleteCancel(t *testing.T) {
	a, home := newTestAgent(t)
	a.Exec("在桌面新建一个叫别删的文件夹", "d")
	a.Exec("删除桌面上的别删", "d")
	a.Exec("取消", "d")
	if _, err := os.Stat(filepath.Join(home, "Desktop", "别删")); err != nil {
		t.Fatalf("取消了却被删了")
	}
}

func TestGuardOutsideRoots(t *testing.T) {
	a, _ := newTestAgent(t)
	res := a.Exec("新建文件夹叫 hack 到 C:\\Windows\\System32", "d")
	if res.OK {
		t.Fatalf("越界居然成功了: %s", res.Text)
	}
}

func TestCopyMove(t *testing.T) {
	a, home := newTestAgent(t)
	a.Exec("在桌面新建一个叫源目录的文件夹", "d")
	os.WriteFile(filepath.Join(home, "Desktop", "源目录", "a.txt"), []byte("hi"), 0o644)
	res := a.Exec("把桌面上的源目录复制到文档", "d")
	if !res.OK {
		t.Fatalf("复制失败: %s", res.Text)
	}
	if _, err := os.Stat(filepath.Join(home, "Documents", "源目录", "a.txt")); err != nil {
		t.Fatalf("没复制过去")
	}
}

func TestFindAndSysinfo(t *testing.T) {
	a, home := newTestAgent(t)
	os.WriteFile(filepath.Join(home, "Desktop", "简历2026.pdf"), []byte("x"), 0o644)
	res := a.Exec("搜一下简历", "d")
	if !res.OK || !strings.Contains(res.Text, "简历2026.pdf") {
		t.Fatalf("搜索不对: %s", res.Text)
	}
	info := a.Exec("电脑状态", "d")
	if !info.OK || !strings.Contains(info.Text, "CPU") {
		t.Fatalf("状态不对: %s", info.Text)
	}
}

func TestRunCmdBlocked(t *testing.T) {
	a, _ := newTestAgent(t)
	res := a.Exec("执行命令 format C:", "d")
	if res.OK {
		t.Fatalf("危险命令被放行了")
	}
}

func TestUnknown(t *testing.T) {
	a, _ := newTestAgent(t)
	res := a.Exec("今天天气怎么样", "d")
	if res.OK {
		t.Fatalf("不该当成操作: %s", res.Text)
	}
}
