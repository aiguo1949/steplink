# 设备操作能力从 StepCtrl 迁到 StepLink（2026-11-08）

## 为什么迁

之前所有界面操作都压在 StepCtrl 上：一条链路、一个应用、一套无障碍服务。
用户要求把这部分能力并进 StepLink，只维护一个软件。

## 迁了什么

新增三个文件（`com.steplink.collector`）：

| 文件 | 作用 |
|---|---|
| `DevTools.java` | 真正的执行层：dump / find / tap_text / input_text / swipe / back·home·recents / pkg / apps / open_app / open_url / clipboard / notify / screenshot / set_wallpaper / download / shell |
| `Mailbox.java` | 文件信箱：轮询 `/sdcard/StepLink/cmd/*.json`，执行完把结果写到 `result/<id>.json` |
| `LocalServer` 扩展 | 新增 `POST /tool` 与 `GET /tool/<name>`，把同一套工具暴露成 HTTP，带 token 校验 |

工具名与参数刻意和 StepCtrl 对齐，调用方（agent）的调用逻辑不用重写，只换目录。

## 两条通道

1. **文件信箱（推荐）**：`/sdcard/StepLink/cmd/<id>.json`，400ms 轮询，不依赖网络端口。
2. **本机 HTTP**：`127.0.0.1:8687/tool/<name>?token=...`，token 在 `/sdcard/StepLink/token.txt`。

HTTP 通道对端侧开放了白名单 `curl`，所以 agent 拿到 token 后可以自调。

## 尚未补齐的（别假装有）

- **清缓存**：StepCtrl 有 `clear_cache` 一键三步，StepLink 没有，只能 dump + tap_text 手工点。
- **输入法注入**：StepCtrl 的 `ime_text` 能绕过微信这类屏蔽无障碍节点的输入框，StepLink 目前只有 `input_text`（ACTION_SET_TEXT），写不进去就得让用户手打。
- **设置页直达**：`settings_search` / `settings_open` 没迁，设置类操作要逐层点。

这三项如果实际用起来卡住，再单独补，不提前写。

## 前提与验证

- 需在系统设置里打开 StepLink 的「执行」无障碍服务，`ping` 返回 `a11y:true` 才算就绪。
- 构建：`android/build.sh`（aapt2 + javac + d8 + apksigner，无 Gradle）。
- 本版 `versionCode 135 / versionName 0.9.101`，未在真机安装验证——安装后第一步先 `ping`。
