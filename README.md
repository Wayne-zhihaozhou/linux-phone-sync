# Linux Phone Sync（互传）

在**局域网内**把一台 Linux 主机和一部安卓手机双向打通：剪贴板同步 + 文件互传。

- 主机端是纯 Python 标准库守护进程，不依赖第三方包，无需 root。
- 手机端是一个安卓 App（Kotlin / Android Studio）。

两者只在同一个局域网（同一 WiFi/网段）内通信，所有连接由手机主动发起，主机对外端口默认 `5342`。

---

## 功能

1. **剪贴板双向同步**
   - 主机复制文本 → 守护进程轮询发现变化 → 推送给所有已连接的手机（手机写入自身系统剪贴板）。
   - 手机复制文本 → 手机主动发送 `clipboard` 消息 → 守护进程写回主机系统剪贴板。
   - 两个方向都做了**回环抑制**，不会互相反复推送。

2. **文件双向传输**
   - **手机 → 主机**：手机上上传文件，保存到主机用户的下载目录（默认 XDG `~/下载`）。
   - **主机 → 手机**：在主机文件管理器里右键某个文件 → **「发送到手机」** → 通过本机 Unix socket 把文件推送给已连接的手机。无需终端、无需界面。

3. **持久化 & 自动化**
   - 控制口用 `$XDG_DATA_HOME` 持久化的 Unix socket，避免 `/run` 被清理而丢失连接状态。
   - 支持开机自启（systemd 用户服务）、后台可见性、媒体保存与安装脚本。

---

## 目录结构

```
linux-android-lan/
├── README.md                 # 本文件
├── host/                     # 主机端（Python，仅标准库）
│   ├── daemon.py             # 守护进程：TCP 监听 + 剪贴板 + 文件传输 + socket 控制口
│   ├── send_to_phone.py      # CLI：--status / --send <path...>，供右键菜单调用
│   ├── selftest.py           # 自检测试脚本
│   ├── install.sh            # 主机端一键安装（用户级，无需 root）
│   ├── install-context-menu.sh
│   ├── config.example.json   # 配置样例
│   └── systemd/              # linux-phone-sync.service 用户服务单元
└── android/                  # 手机端（Android Studio / Kotlin）
    └── app/                  # namespace com.linux.phonesync，minSdk 24 / targetSdk 34
```

---

## 主机端安装与运行

### 方式一：一键安装（推荐）

```bash
cd host
./install.sh                 # 安装文件 + systemd 用户服务 + 右键菜单
# 其它可选参数：
#   install.sh --with-deps        # 额外用 apt 安装剪贴板/菜单依赖（需要 sudo）
#   install.sh --no-service       # 只装文件和右键菜单
#   install.sh --no-menu          # 只装服务和文件
#   PREFIX=/opt/linux-phone-sync ./install.sh   # 改安装位置
```

默认安装到 `~/.local/share/linux-phone-sync`，配置写到 `~/.config/linux-phone-sync/config.json`（不存在时自动创建一份）。

### 方式二：手动运行

```bash
python3 host/daemon.py --config host/config.example.json
```

或先自测环境：

```bash
python3 host/selftest.py
```

### 常用调试命令

```bash
python3 "$PREFIX/host/send_to_phone.py" --status      # 查看连接状态
journalctl --user -u linux-phone-sync -f              # 实时看日志
systemctl --user restart linux-phone-sync.service     # 重启服务
```

---

## 配置说明

复制 `host/config.example.json` 到 `~/.config/linux-phone-sync/config.json` 后按需修改：

| 字段            | 含义                                                         |
|-----------------|-------------------------------------------------------------|
| `host`          | 监听地址，默认 `0.0.0.0`                                     |
| `port`          | TCP 端口，默认 `5342`                                        |
| `download_dir`  | 手机上传文件的保存目录，留空则用 XDG 下载目录（`~/下载`）     |
| `poll_interval` | 轮询主机剪贴板的间隔（秒），默认 `0.5`                        |
| `control_socket`| 本机 Unix socket 控制口路径；留空表示使用守护进程默认路径      |
| `log_file`      | 日志文件路径，留空则用标准日志                               |
| `notify`        | 是否弹出桌面通知                                             |

> 剪贴板同步所需的外围工具（`xclip` / `xsel`（X11）或 `wl-copy` / `wl-paste`（Wayland））由守护进程自动探测；若缺失可用 `install.sh --with-deps` 安装。

---

## 手机端配置

用 Android Studio 打开 `android/` 目录并构建即可，或在本机用 Gradle 生成 debug APK：

```bash
cd android
./gradlew assembleDebug          # 输出到 app/build/outputs/apk
```

在 App 里填写**主机 IP**（同一局域网内的主机地址）→ **连接**，随后即可使用剪贴板同步与文件收发。

---

## 通信协议

与 Android 端一致，帧格式：`[uint32 body_length 大端][uint8 op][body...]`

- `op=1` CONTROL → body 为 UTF-8 JSON 控制消息
- `op=2` FILEDATA → body 为文件字节块（每块 ≤ 64KB）

主要控制消息：

**手机 → 主机**：`hello {device, features[]}`、`clipboard {text}`、`upload_start/upload_done`、`download_ack/result`、`ping`
**主机 → 手机**：`clipboard {text, source}`、`download_start/done`、`download_error`

---

## 已知行为 / 注意

- 仅在同一局域网内可用；连接由手机主动建立。
- App 有后台保护策略（如连续未连接超限时自动退出），属于正常设计。
- 主机 → 手机的发送依赖文件管理器右键菜单与 `send_to_phone.py`，无需命令行。
