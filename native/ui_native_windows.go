//go:build windows && steplink_gui

package main

// 原生桌面外壳：程序自己持有窗口（WebView2），点右上角关闭就是退出。
// 页面仍然是本机 127.0.0.1 上的同一份界面，前端代码一行没改。

import (
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"

	webview2 "github.com/jchv/go-webview2"
)

const nativeShell = true

// silentWindow 为真时，拿不到窗口也不弹提示框（中转端在服务器上跑，没人点确定）
var silentWindow = false

var (
	user32              = syscall.NewLazyDLL("user32.dll")
	procGetWindowRect   = user32.NewProc("GetWindowRect")
	procMessageBoxW     = user32.NewProc("MessageBoxW")
	procIsWindow        = user32.NewProc("IsWindow")
	procFindWindowW     = user32.NewProc("FindWindowW")
	procSetForeground   = user32.NewProc("SetForegroundWindow")
	procDpiCtx          = user32.NewProc("SetProcessDpiAwarenessContext")
	procGetDpiForSystem = user32.NewProc("GetDpiForSystem")
)

// init 必须在建窗口之前把 DPI 感知打开，否则高缩放屏幕上整窗被系统拉伸，字会发虚
func init() {
	// DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
	if err := procDpiCtx.Find(); err == nil {
		if r, _, _ := procDpiCtx.Call(^uintptr(3)); r != 0 {
			return
		}
	}
	// 老系统退一步用 shcore 的进程级 DPI 感知
	if shcore := syscall.NewLazyDLL("shcore.dll"); shcore.Load() == nil {
		proc := shcore.NewProc("SetProcessDpiAwareness")
		if err := proc.Find(); err == nil {
			_, _, _ = proc.Call(2) // PROCESS_PER_MONITOR_DPI_AWARE
		}
	}
}

// systemDPI 当前主屏 DPI（96 = 100%）
func systemDPI() uint {
	if err := procGetDpiForSystem.Find(); err == nil {
		if r, _, _ := procGetDpiForSystem.Call(); r >= 96 && r <= 480 {
			return uint(r)
		}
	}
	return 96
}

type winRect struct{ Left, Top, Right, Bottom int32 }

type uiWin struct {
	W uint `json:"w"`
	H uint `json:"h"`
}

func uiWinFile() string { return filepath.Join(userConfigDir(), "ui-window.json") }

func loadUISize() uiWin {
	var st uiWin
	if b, err := os.ReadFile(uiWinFile()); err == nil {
		_ = json.Unmarshal(b, &st)
	}
	if st.W < 640 || st.H < 480 {
		// 没存过尺寸：按当前屏幕缩放给个合适的默认值（96 DPI 下 1280x860）
		scale := systemDPI()
		st.W = 1280 * scale / 96
		st.H = 860 * scale / 96
	}
	if st.W > 8000 || st.H > 8000 {
		st.W, st.H = 1280, 860
	}
	return st
}

func msgBox(title, text string) {
	t, _ := syscall.UTF16PtrFromString(title)
	m, _ := syscall.UTF16PtrFromString(text)
	_, _, _ = procMessageBoxW.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)), 0x40)
}

// 注入到每个页面的小脚本：外链交给系统浏览器打开，
// window.open 不再冒出 WebView 的子窗口。
const shellJS = `(function(){
  window.__steplinkNative = true;
  function abs(u){ try { return new URL(u, location.href).href; } catch (e) { return u; } }
  function ext(u){ try { if (u && window.steplinkOpenExternal) window.steplinkOpenExternal(abs(u)); } catch (e) {} }
  var _open = window.open;
  window.open = function(u){ if (u) { ext(u); return null; } return _open ? _open.apply(window, arguments) : null; };
  document.addEventListener('click', function(e){
    var el = e.target;
    while (el && el.tagName !== 'A') el = el.parentElement;
    if (el && el.href && (el.target === '_blank' || el.getAttribute('data-ext') === '1')) {
      e.preventDefault(); ext(el.href);
    }
  }, true);
})();`

// runNativeShell 建原生窗口并阻塞在消息循环里，窗口关闭后返回
func runNativeShell(url, title string) {
	// 窗口和消息循环必须留在同一个系统线程上
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	st := loadUISize()
	w := webview2.NewWithOptions(webview2.WebViewOptions{
		AutoFocus: true,
		DataPath:  filepath.Join(os.Getenv("LOCALAPPDATA"), "StepLink", "webview2"),
		WindowOptions: webview2.WindowOptions{
			Title:  title,
			Width:  st.W,
			Height: st.H,
			Center: true,
		},
	})
	if w == nil {
		// 机器上没有 WebView2 运行时：说清楚，别默默失败
		log.Printf("WebView2 运行时不可用，改用浏览器打开界面")
		if !silentWindow {
			// 中转端常跑在服务器上，没人守在那儿点确定，弹框会把进程卡死
			msgBox(title, "这台电脑缺少 WebView2 运行时，界面暂时用默认浏览器打开。\n\n"+
				"想用原生窗口：安装 Microsoft Edge WebView2 Runtime（微软官网免费，几百 KB 的引导包即可），装完重新启动本程序。")
		}
		openBrowser(url)
		return
	}

	mainHWND.Store(uintptr(w.Window()))
	w.Init(shellJS)
	_ = w.Bind("steplinkOpenExternal", func(u string) string {
		go openBrowser(u)
		return ""
	})
	w.Navigate(url)

	hwnd := uintptr(w.Window())
	go saveWinSize(hwnd)
	go watchWindowGone(hwnd)

	w.Run()
	// 窗口没了就一定要把进程带走，别留下看不见的残留
	if studioHWND != 0 {
		_, _, _ = procShowWindow.Call(studioHWND, swHide)
	}
	w.Destroy()
	os.Exit(0)
}

// watchWindowGone 兜底：窗口句柄失效了就必须退出进程
// （消息循环因为某些原因没返回时，也不至于留在后台）
func watchWindowGone(hwnd uintptr) {
	time.Sleep(1500 * time.Millisecond) // 建窗阶段还没就绪，先让它一会儿
	for {
		time.Sleep(500 * time.Millisecond)
		if hwnd == 0 {
			continue
		}
		if ok, _, _ := procIsWindow.Call(hwnd); ok != 0 {
			continue
		}
		time.Sleep(300 * time.Millisecond)
		os.Exit(0)
	}
}

// saveWinSize 记住窗口大小：每 2 秒看一眼，变了就落盘，下次按同样大小打开
func saveWinSize(hwnd uintptr) {
	var last uiWin
	for {
		time.Sleep(2 * time.Second)
		if hwnd == 0 {
			continue
		}
		var r winRect
		if ok, _, _ := procGetWindowRect.Call(hwnd, uintptr(unsafe.Pointer(&r))); ok == 0 {
			continue
		}
		cw := uint(r.Right - r.Left)
		ch := uint(r.Bottom - r.Top)
		if cw < 640 || ch < 480 {
			continue
		}
		if cw == last.W && ch == last.H {
			continue
		}
		last = uiWin{W: cw, H: ch}
		if b, err := json.Marshal(last); err == nil {
			_ = os.MkdirAll(userConfigDir(), 0o755)
			_ = os.WriteFile(uiWinFile(), b, 0o644)
		}
	}
}

func openAppWindow(url string) { openAppWindowTitled(url, "StepLink · 电脑端") }

func openAppWindowTitled(url, title string) {
	log.Printf("%s 界面：%s", title, url)
	runNativeShell(url, title)
}

/* ---------------- studio stepx：内嵌浏览器（无边框浮层 + 独立存储） ---------------- */

var (
	procSetParent        = user32.NewProc("SetParent")
	procClientToScreen   = user32.NewProc("ClientToScreen")
	procGetWindowLongPtr = user32.NewProc("GetWindowLongPtrW")
	procSetWindowLongPtr = user32.NewProc("SetWindowLongPtrW")
	procSetWindowPos     = user32.NewProc("SetWindowPos")
	procShowWindow       = user32.NewProc("ShowWindow")
	procInvalidateRect   = user32.NewProc("InvalidateRect")

	mainHWND atomic.Uintptr

	studioMu       sync.Mutex
	studioWV       webview2.WebView
	studioHWND     uintptr
	studioCreating bool
	studioShown    bool
	studioReadyCh  chan bool
)

const (
	gwlpStyle      = uintptr(^uintptr(15)) // GWLP_STYLE = -16
	gwlpOwner      = uintptr(^uintptr(7))  // GWLP_HWNDPARENT = -8
	wsChild        = 0x40000000
	wsVisible      = 0x10000000
	wsClipSiblings = 0x04000000
	wsClipChildren = 0x02000000
	wsPopup        = 0x80000000
	wsCaption      = 0x00C00000
	wsThickFrame   = 0x00040000
	wsSysMenu      = 0x00080000
	wsMinimizeBox  = 0x00020000
	wsMaximizeBox  = 0x00010000
	swpNoActivate  = 0x0010
	swpFrameChange = 0x0020
	swpShowWindow  = 0x0040
	swpNoZOrder    = 0x0004
	swHide         = 0
	swShow         = 5
)

// studioEnsure 建内嵌浏览器（只建一次），返回是否可用
func studioEnsure() bool {
	studioMu.Lock()
	if studioWV != nil {
		studioMu.Unlock()
		return true
	}
	if studioCreating {
		ch := studioReadyCh
		studioMu.Unlock()
		return <-ch
	}
	parent := mainHWND.Load()
	if parent == 0 {
		studioMu.Unlock()
		return false
	}
	ready := make(chan bool, 1)
	studioCreating = true
	studioReadyCh = ready
	studioMu.Unlock()

	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()

		w := webview2.NewWithOptions(webview2.WebViewOptions{
			AutoFocus: true,
			Debug:     true, // 打开默认右键菜单（含「刷新」），studio 按浏览器那套用
			DataPath:  filepath.Join(os.Getenv("LOCALAPPDATA"), "StepLink", "webview2-studio"),
			WindowOptions: webview2.WindowOptions{
				Title:  "studio stepx",
				Width:  1200,
				Height: 800,
			},
		})
		if w == nil {
			studioMu.Lock()
			studioCreating = false
			studioMu.Unlock()
			ready <- false
			return
		}
		// studio 页面要用自己的 window.open / 弹窗，这里不注入外壳脚本
		w.Init("")

		hwnd := uintptr(w.Window())
		// 不设成子窗口（子窗口拿不到键盘焦点，输入框打不了字），
		// 改成无边框浮层窗，并把主窗口设成它的所有者：
		// 看起来贴在内容区，层级上永远压在主窗口上面，跟着最小化和移动。
		_, _, _ = procSetWindowLongPtr.Call(hwnd, gwlpOwner, parent)
		style, _, _ := procGetWindowLongPtr.Call(hwnd, gwlpStyle)
		style &^= wsCaption | wsThickFrame | wsSysMenu | wsMinimizeBox | wsMaximizeBox | wsChild
		style |= wsPopup | wsVisible | wsClipSiblings
		_, _, _ = procSetWindowLongPtr.Call(hwnd, gwlpStyle, style)
		_, _, _ = procSetWindowPos.Call(hwnd, 0, 0, 0, 1200, 800,
			uintptr(swpFrameChange|swpNoZOrder))
		_, _, _ = procInvalidateRect.Call(hwnd, 0, 1)

		studioMu.Lock()
		studioWV = w
		studioHWND = hwnd
		studioCreating = false
		studioMu.Unlock()

		w.Navigate("https://studio.stepx.com")
		ready <- true

		w.Run()

		studioMu.Lock()
		studioWV = nil
		studioHWND = 0
		studioMu.Unlock()
	}()

	ok := <-ready
	if !ok {
		studioMu.Lock()
		studioCreating = false
		studioMu.Unlock()
	}
	return ok
}

// studioShowAt 把内嵌浏览器铺到指定矩形（主窗口客户区里的像素），并显示出来
func studioShowAt(x, y, w, h int) bool {
	if !studioEnsure() {
		return false
	}
	studioMu.Lock()
	hwnd := studioHWND
	studioShown = true
	studioMu.Unlock()
	if hwnd == 0 || w < 50 || h < 50 {
		return false
	}
	pt := struct{ X, Y int32 }{int32(x), int32(y)}
	if parent := mainHWND.Load(); parent != 0 {
		_, _, _ = procClientToScreen.Call(parent, uintptr(unsafe.Pointer(&pt)))
	}
	_, _, _ = procSetWindowPos.Call(hwnd, 0, uintptr(uint32(pt.X)), uintptr(uint32(pt.Y)),
		uintptr(w), uintptr(h), uintptr(swpShowWindow|swpNoActivate))
	_, _, _ = procShowWindow.Call(hwnd, swShow)
	return true
}

// studioHideWin 切走时藏起来，别挡着别的页面
func studioHideWin() {
	studioMu.Lock()
	hwnd := studioHWND
	studioShown = false
	studioMu.Unlock()
	if hwnd != 0 {
		_, _, _ = procShowWindow.Call(hwnd, swHide)
	}
}

// studioReloadWin 让 studio 页面重新加载
func studioReloadWin() {
	studioMu.Lock()
	w := studioWV
	studioMu.Unlock()
	if w != nil {
		w.Navigate("https://studio.stepx.com")
	}
}

// focusExistingWindow 已经有一份在跑时，把它的窗口叫到前面来，别再开第二个进程
func focusExistingWindow(title string) bool {
	t, err := syscall.UTF16PtrFromString(title)
	if err != nil {
		return false
	}
	h, _, _ := procFindWindowW.Call(0, uintptr(unsafe.Pointer(t)))
	if h == 0 {
		return false
	}
	_, _, _ = procShowWindow.Call(h, 9) // SW_RESTORE
	_, _, _ = procSetForeground.Call(h)
	return true
}
