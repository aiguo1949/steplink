# StepX Companion 功能矩阵 → StepLink 落地情况

对照 `github.com/xydzf520/stepx`（v0.2.60，Rust + Tauri，51 个模块，约 5.4 万行）逐项核对。

> 说明：该项目的手机侧全部能力都建立在 **adb 有线/无线调试通道** 和 **scrcpy** 之上；专有能力（背屏、体感游戏、OTA）还依赖 STEPX Neo 固件私有接口。StepLink 是独立实现，不通过 adb 操作手机，因此分三类处理。

图例：
- ✅ 已实现（本轮或之前版本，可运行、已验证）
- 🟡 手机侧能力，需装 APK 才好用（本轮给出接口和降级方案）
- ⛔ 依赖 STEPX Neo 专有固件/系统签名，第三方程序无法移植

---

## 一、Amoo 与工作

| stepx 模块 | 能力 | StepLink |
|---|---|---|
| `amoo.rs` `amoo_gui*` | 桌面端与手机 Amoo 对话、收发文字图片文件 | ✅ 会话 + 手机网页对话 |
| `amoo_workspace.rs` | 工作区文件、导入导出、技能安装 | ✅ 文件管理器（本轮） |
| `amoo_media.rs` | 聊天中的图片/文件缓存与下载 | ✅ 文件传输 + 下载 |
| `amoo_catalog.rs` | 能力/技能目录、模型清单 | ⛔ 依赖手机账号接口 |
| `amoo_usage.rs` | Token 用量与额度 | ⛔ 依赖手机账号接口 |
| `work.rs` | 写作/表格/PPT 生成、本地模型后台 | 🟡 无内置模型，建议接你自己的模型 API |
| `studio*.rs` | Studio 草稿、作品库、浏览器预览 | ⛔ 依赖官方账号 |
| `neo_agent.rs` `gui_agent*.rs` | 手机端 GUI 智能体运行时 | 🟡 已通过「电脑操作」反向实现（手机指挥电脑） |

## 二、文件与空间

| stepx 模块 | 能力 | StepLink |
|---|---|---|
| `storage.rs` | 存储占用、大文件、分类统计 | ✅ 空间分析（本轮） |
| `toolbox.rs`（压缩/去重） | 文档压缩、重复文件清理、还原 | ✅ 重复文件扫描（本轮，按内容哈希） |
| `storage_expansion.rs` | 手机文件迁移到电脑、校验后删原件 | 🟡 需手机侧授权读写，本轮做电脑端落地侧 |
| `work_sync.rs` | 工作区同步 | ✅ 文件上传下载（本轮） |
| `push.rs` | 手机通知中心上桌面、IM 消息汇聚 | ✅ 采集端 APK + 通知历史 |
| `sms.rs` | 短信收发 | ⛔ 需系统短信权限（Play 政策限制） |

## 三、设备与显示

| stepx 模块 | 能力 | StepLink |
|---|---|---|
| `mirror.rs` `mirror_window.rs` | scrcpy 投屏窗口 | 🟡 不依赖 scrcpy，可用浏览器画面流替代（需 APK 采集端） |
| `lan_cast.rs` | 局域网多协议投屏，别人扫码看画面 | 🟡 同上，输出端已具备（浏览器观看页） |
| `backscreen.rs` `backscreen_amoo.rs` | 背屏 LED 矩阵（17×23）绘制与播放 | ⛔ 固件私有接口 |
| `input_method.rs` | 电脑键盘输入到手机 | ⛔ 需 adb 输入注入 |
| `google.rs` | Google Play 安装与兼容性检查 | ⛔ 依赖 GMS 与固件 |
| `ota*.rs` | 官方 OTA 元数据检查、无线推送 | ⛔ 固件私有接口 |
| `device.rs` | 设备识别、传感器、体感游戏 | ⛔ 固件私有接口 |
| `apps.rs` | 应用列表、安装卸载 | 🟡 需 APK 端授权 |
| `app_store.rs` | 6 个上游源的聚合应用商店 | 🟡 电脑侧可做搜索聚合，下载需网络出口 |
| `discovery.rs` `pairing.rs` | mDNS 发现、扫码配对 | ✅ UDP 广播 + 房间号/密钥配对 |
| `reconnect.rs` | 断线重连 | ✅ 指数退避重连（已验证中转重启） |
| `bridge.rs` `companion_link.rs` | 手机伴侣 App 通道 | ✅ WebSocket 长连 |

## 四、桌面侧

| stepx 模块 | 能力 | StepLink |
|---|---|---|
| `desktop_notify.rs` | 系统通知、免打扰 | ✅ 浏览器通知 + 专注/勿扰 |
| `settings.rs` `window_preferences.rs` | 设置项、窗口记忆 | ✅ 参数 + 本地存储 |
| `single_instance.rs` | 单实例 | ✅ 端口占用检测 + 提示 |
| `speech.rs` | 本地朗读 | 🟡 可用系统 TTS |
| `updates.rs` `desktop_update*` | 自更新 | 🟡 手动下载覆盖 |
| `openclaw.rs` | 定时任务与自动化 | ✅ 电脑操作引擎 + 可接外部脚本 |
| `independent_gui.rs` | 独立 GUI 进程 | ✅ 单 exe 直接跑 |

---

## 五、本轮新增（都能直接验证）

1. **文件管理器**：浏览 桌面/文档/下载/图片/音乐/视频，下载、上传、新建文件夹、重命名、删除（删除走二次确认），面包屑导航。
2. **空间分析**：各目录占用、Top 大文件、按内容哈希找重复文件并算出可释放空间。
3. **剪贴板历史**：所有经过 StepLink 传输的剪贴板文本，可搜索、可一键复制回电脑。
4. **会话导出**：把与某台设备的对话导出成 Markdown。
5. **工具箱页面**：`/tool`，与聊天界面同一套视觉；电脑界面上有入口。

安全边界与「电脑操作」一致：只能碰用户目录，越界直接拒绝；删除必须先确认。

## 六、结论

能跑的核心能力都在 StepLink 里了：会话、传输、通知上行、电脑操作、文件管理、空间分析。真正搬不过来的只有三类——背屏 LED、体感游戏/OTA 这类固件私有接口，Google Play 这类依赖 GMS 的能力，以及所有建立在 adb 注入之上的操作（输入注入、scrcpy 投屏）。这三类不是工作量问题，是权限和固件接口的硬边界。
