# StepLink 项目全貌（接手先读这一页）

> 目的：换会话、换人接手，**三十秒知道现在是什么状态**，不靠猜。
> 这一页只写"现在"，不写历史；历史在 [DEVLOG.md](DEVLOG.md)，规矩在 [RULES.md](RULES.md)。
> 每次发版改这三处：本页的「当前状态」、DEVLOG 追加一条、RULES 若有新规矩就补。

## 当前状态

| 项 | 值 |
|---|---|
| 版本 | **1.0.11**（三端共用；Go 端 `native/main.go` 的 `const version`，安卓 `AndroidManifest.xml` 的 `versionName`） |
| Android versionCode | 188 |
| 最近一次打包 | `android/StepLink-Collector-v1.0.11.apk` |
| Git 头 | 见 `git log -1`；本页不写死哈希，避免过期 |
| 当前进度 | 三端（电脑端 / 中转端 / 安卓端）均已出包，中转端模式识别已加固 |

## 这个项目在哪台机器

| 项 | 值 |
|---|---|
| 源码所在 | 云服务器 `/root/.openclaw/workspace/userdata/164371610426241024/steplink`（跑 Amoo 的这台） |
| 电脑端运行机 | 家里 DELL 台式 100.64.0.10（外网模式） |
| 中转服务 | 阿里云 127.0.0.1，端口 8686，房间 DEMO |
| 位置登记表 | `/root/.openclaw/workspace/userdata/164184424372113408/projects.json` |

> 换机器接手时，先看这张表确认"源码到底在哪"，再跑 `tools/handoff.py`。
> 云服务器的工作区会被环境重置清空，源码改动要及时 commit / 备份。

## 三十秒看懂：一条命令

```bash
python3 tools/handoff.py
```

输出：版本一致性（Go / 安卓 / 包名）、git 头与未提交改动、DEVLOG 最近三条、最近产物、本页摘要。
**任何会话接手项目，第一条命令跑它**，再决定要不要动手。

## 仓库结构

| 目录 | 是什么 |
|---|---|
| `native/` | Go 编写的三端程序（电脑端 / 中转端 / 模式由编译参数和 exe 名决定） |
| `android/` | 安卓 Collector，裸工具链构建（aapt2 + javac + d8 + apksigner，不依赖 Gradle） |
| `web/` `src/` `electron/` | 界面资源与早期 Electron 壳 |
| `tools/` | devlog.py（台账读写）、handoff.py（接手摘要）、check_dist.py（出包自检）、selfcheck.py |
| `docs/` | 全貌（本页）、台账（DEVLOG）、规矩（RULES）、能力矩阵（FEATURES） |
| `dist-v*` | 历史打包产物，只读，别在里面改东西 |

## 构建

```bash
bash native/build.sh                 # 三端 exe，参数已固化，不再手敲 go build
cd android && ./build.sh             # 安卓 APK（会自检 MainActivity.class 是否存在）
python3 tools/check_dist.py          # 出包自检：版本一致、PE 子系统、体积区间
```

## 已知的坑（都踩过，别再踩）

1. **中转端打成电脑端**：`go build` 漏 `-X main.defaultMode=relay` 时，exe 跑起来是电脑端界面。已在 `native/build.sh` 固化参数，并按 exe 文件名兜底。
2. **`content://` 当普通路径**：手机相册选出来的 URI 不是文件路径，用 `File.exists()` 判断必失败，会导致一端显示两张图、另一端只剩色块。取文件要走 `ContentResolver`。
3. **安卓返回键**：targetSdk 34 + 系统 36 下预测性返回会让 `onBackPressed` 根本不触发，必须在清单里显式 `enableOnBackInvokedCallback="false"`。
4. **端侧 shell 白名单**：`grep` / `pm` 不在白名单里，取装机版本不能靠 `dumpsys | grep`；`curl` 不带 FTP 支持，传文件不能靠手机 curl。

## 下一步（按优先级，做完就往下挪）

- [ ] 给 StepLink 加 `upload` 工具：把手机侧文件（基线快照、截图）直接传到 FTP，替代现在"逐条读回云端"的笨办法
- [ ] `ping` 返回应用版本与装机时间，让"装的是哪一版"可查
- [ ] 安卓界面的回归基线（`regress.py` 已有结构对比，缺稳定采集通道）

## 从哪读起

1. 本页（全貌）
2. `docs/RULES.md`（七条硬规矩，开工三步）
3. `./tools/devlog.py tail -n 5`（最近发生过什么、为什么）
4. `docs/FEATURES.md`（功能现在做到哪，哪些受固件限制做不了）
