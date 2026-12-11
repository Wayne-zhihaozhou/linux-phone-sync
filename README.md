# Linux Phone Sync

一个**仅局域网**的双向同步小工具：Linux 主机跑 Python 守护进程，安卓手机通过 App 连接。

- **剪贴板双向自动**
  - 主机复制 → 手机系统剪贴板；
  - 手机复制 → 主机系统剪贴板，直接在电脑上 `Ctrl+V` 即可，不用看手机、不用打开面板。
- **文件双向**
  - 手机选文件 → 上传到主机指定目录；
  - 主机文件管理器里**右键文件 →「发送到手机」**，文件保存到手机 `Download/LinuxPhoneSync`，不需要命令行、不需要界面。
- 仅局域网直连，无第三方 Python 依赖；Android 端也没有第三方网络库。

---

## 能力与边界（先看这里）

| 方向 | 能力 | 说明 |
|------|------|------|
| 主机 → 手机 | 剪贴板文本自动同步 | 主机剪贴板变化后推送，手机收到即写入系统剪贴板 |
| 手机 → 主机 | 剪贴板文本自动同步 | 手机复制后经长连接发到主机，守护进程写入主机系统剪贴板 |
| 手机 → 主机 | 文件上传 | App 内选文件（支持多选），保存到当前 Linux 用户的下载目录（默认 XDG，如 `~/下载`） |
| 主机 → 手机 | 文件发送 | 文件管理器右键「发送到手机」，手机保存到 `Download/LinuxPhoneSync`；App 首页「最近收到的文件」保留最近 500 条，点通知或列表项均可打开/安装 |
| 主机 → 手机 | 文件夹发送 | 右键文件夹会自动打包成 zip 再发送 |
| 发现 / 加密 | 手动填 IP、明文 | 无 mDNS、无认证、无 TLS；适合可信家庭局域网 |

### 关于 Android 10+ 的后台剪贴板

Android 10 起，系统只允许**当前有焦点的 App** 或默认输入法读取剪贴板。Android 12 起更进一步：**连「剪贴板变化」回调都只发给有焦点的 App**，所以后台服务既读不到内容，也收不到复制事件。这是系统限制，不是本项目的问题。

本项目的处理方式：

- App 打开/在前台时：直接读取，监听复制事件，即时同步；
- App 在后台时：如果授予了「显示在其他应用上层」权限，App 会常驻一个 **1×1 像素、几乎透明的悬浮窗**（平时不可获焦/不可触摸），每 2 秒临时让它获焦一次来读取剪贴板，读完立即恢复。窗口只创建一次，避免每次轮询都触发系统的「显示在其他应用上层」提醒；默认每 2 秒轮询一次，可在 App 首页「后台剪贴板轮询间隔」中调到 1～10 秒；
- 不授予悬浮窗权限时：手机 → 主机的剪贴板只在 App 前台时同步。

> 轮询这一瞬间会短暂抢占焦点，可能让正在输入的键盘/游戏轻微卡顿。间隔越短同步越快、打扰也越明显；打字或玩游戏时可以把间隔调大。部分厂商系统（MIUI/HyperOS、EMUI、ColorOS、OriginOS 等）还会额外限制悬浮窗焦点或后台，遇到问题请把本 App 加入电池白名单/自启动白名单。

---

## 架构

```
[ Linux 主机 ]                                    [ 安卓手机 ]
  daemon.py  ──────── TCP 长连接 :5342 ────────▶  SyncService（前台服务）
    • 轮询主机剪贴板，变化即推送                       • 维持连接、断线自动重连
    • 接收手机剪贴板 → 写入主机系统剪贴板               • 接收主机剪贴板 → 写入本机剪贴板
    • 接收手机上传的文件                               • 监听本机复制（前台直接读 / 后台悬浮窗）
    • 把本机文件推送给手机                             • 接收主机文件 → 保存到 Download
    • 本机 Unix socket 控制口                          • 上传手机文件到主机
         ▲
         │  send_to_phone.py
   文件管理器右键「发送到手机」
```

守护进程同时监听：

1. **TCP 端口**（默认 `0.0.0.0:5342`）：给手机连；
2. **本机 Unix socket**（默认 `$XDG_RUNTIME_DIR/linux-phone-sync/control.sock`）：
   只允许当前用户访问，给右键菜单脚本/命令行用。右键菜单不会开终端，也不会开窗口。

### 传输协议

`帧 = [uint32 body_length 大端][uint8 op][body...]`

- `op=1 CONTROL`：UTF-8 JSON 控制消息；
- `op=2 FILEDATA`：文件字节块，每块最大 64 KB。

控制消息：

| 方向 | type | 作用 |
|------|------|------|
| 手机 → 主机 | `hello {device, features}` | 握手，主机回 `ok` |
| 手机 → 主机 | `clipboard {text}` | 手机剪贴板变化，主机写入系统剪贴板 |
| 主机 → 手机 | `clipboard {text, source}` | 主机剪贴板变化 |
| 手机 → 主机 | `upload_start {filename, size}` | 开始上传，主机回 `upload_ack {ok, path}` |
| 手机 → 主机 | `upload_done {filename}` | 上传结束，主机回 `upload_result {ok, path}` |
| 主机 → 手机 | `download_start {id, filename, size}` | 开始发文件，手机回 `download_ack {id, ok}` |
| 主机 → 手机 | `download_done {id, filename}` | 文件发送结束 |
| 主机 → 手机 | `download_error {filename, error}` | 发送失败 |
| 手机 → 主机 | `download_result {id, ok, path}` | 手机保存结果 |
| 双向 | `ping` / `pong` | 保活/调试 |

两个方向都做了 **SHA-256 回环抑制**：手机收到主机剪贴板后写入本机剪贴板，不会再原样发回；主机写入手机剪贴板后，也不会再被轮询推回。

### 本机控制口协议

`send_to_phone.py` 向 Unix socket 发送一行 JSON，守护进程回一行 JSON：

```json
{"cmd": "send_file", "paths": ["/home/me/a.pdf", "/home/me/b.zip"]}
{"ok": true, "queued": 2, "files": 2, "devices": 1, "invalid": []}
```

还支持：

```json
{"cmd": "status"}
{"cmd": "ping"}
```

---

## 主机端安装

### 依赖

- Python **3.10+**（只用标准库）；
- 剪贴板工具（缺了只会禁用剪贴板同步，不影响文件传输）：
  - X11：`xclip` 或 `xsel`
  - Wayland：`wl-clipboard`（提供 `wl-paste` / `wl-copy`）
- Nautilus 直接右键项需要 `python3-nautilus`；没有它时仍可用「右键 → 脚本 → 发送到手机」。

推荐直接用安装脚本，它会检查并提示缺失依赖：

```bash
cd linux-phone-sync
./host/install.sh --with-deps
```

`--with-deps` 会用 `sudo apt install` 补装当前会话需要的依赖；没有 sudo 时可省略，手动安装。

### 安装脚本做了什么

- 复制守护进程/helper 到 `~/.local/share/linux-phone-sync/`；
- 创建配置 `~/.config/linux-phone-sync/config.json`（已存在则不覆盖）；
- 安装并启动 systemd **用户服务**：
  `~/.config/systemd/user/linux-phone-sync.service`；
- 安装文件管理器右键菜单（Nautilus/Nemo/Caja/Dolphin/Thunar/PCManFM 中已安装的那些）；
- 安装 Nautilus 的 Python 扩展 + `脚本` 菜单回退项。

常用命令：

```bash
systemctl --user status linux-phone-sync
journalctl --user -u linux-phone-sync -f
python3 ~/.local/share/linux-phone-sync/host/send_to_phone.py --status
```

### 手动运行（调试）

```bash
cd host
python3 daemon.py --help
python3 daemon.py                 # 默认 0.0.0.0:5342
python3 daemon.py --port 9000 --download-dir /mnt/shared/phone-in
```

### 自测（不需要手机）

```bash
cd host
python3 selftest.py
```

覆盖：握手、主机→手机剪贴板、手机→主机剪贴板与回环抑制、手机→主机文件（含重名改名）、
主机→手机文件（走和右键菜单相同的 Unix socket 请求）、文件夹 zip、XDG 下载目录解析、无设备错误。
当前 **24/24 通过**。

### 右键「发送到手机」

- **Nautilus**：选中文件/文件夹 → 右键 →「发送到手机」。
  - 如果当前 Nautilus 版本没显示直接项，用 **右键 → 脚本 → 发送到手机**（安装脚本一定会装这个回退项）。
  - 更新扩展后需要重启 Nautilus 才会加载：`nautilus -q`，下次打开文件管理器会自动重启。
- **Nemo**：右键 →「发送到手机」（`~/.local/share/nemo/actions/`）。
- **Caja**：右键 → 脚本 → 发送到手机。
- **Dolphin**：右键 →「发送到手机」（ServiceMenu）。
- **Thunar**：右键 →「发送到手机」（Custom Action）。
- **PCManFM**：右键 →「发送到手机」（Action）。

所有入口最终都调用同一个 helper：

```bash
python3 ~/.local/share/linux-phone-sync/host/send_to_phone.py [--quiet] 文件或文件夹...
```

- 不开终端、不开窗口；
- 手机没连接/守护进程没运行，只用桌面通知提示；
- 文件夹由守护进程自动打包成 zip；
- 成功/失败都会写 `~/.cache/linux-phone-sync/send.log` 方便排查。

> 多台手机同时连接时，文件会发送给所有在线设备。

---

## 安卓端

### 构建

**Android Studio**：打开 `android/` 目录，等待 Gradle 同步，直接 Run。

**命令行**：

```bash
cd android
./gradlew assembleDebug
```

- 需要 Android SDK Platform 34、Build-Tools 34.0.0、JDK 17；
- `android/local.properties` 里写 `sdk.dir=/path/to/Android/Sdk`（Android Studio 会自动生成；该文件已 gitignore）；
- 当前已构建好的 APK：
  `android/app/build/outputs/apk/debug/app-debug.apk`（约 3.2 MB，debug 签名）。

安装：

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

### 首次使用

1. 手机与电脑连同一个局域网；
2. 打开 App，填电脑的局域网 IP（可带端口，如 `192.168.1.10:5342`），点「连接」；
3. 允许通知权限（前台服务通知、文件到达提醒）；
4. **重要**：点「授予后台剪贴板权限」，在系统设置里允许「显示在其他应用上层」。
   这是 Android 10+ 后台读剪贴板的唯一免 root 方案；授予后 App 会在后台按
   「后台剪贴板轮询间隔」（默认 2 秒）自动同步你在其他 App 里复制的内容；
5. 建议在系统设置里允许本 App 自启动/不限制电池，避免后台被厂商系统杀掉；
6. 连接成功后状态栏会有「Linux Phone Sync」前台服务通知。

### 使用流程

- **电脑复制 → 手机**：电脑上正常复制，手机剪贴板立即更新，随便找个输入框粘贴即可；
- **手机复制 → 电脑**：手机上正常复制，电脑上直接 `Ctrl+V`；
- **手机文件 → 电脑**：App 点「选择文件发送到电脑」→ 选文件（可多选），保存到当前 Linux
  用户的下载目录（默认由 XDG 决定，中文系统通常是 `~/下载`）；
- **电脑文件 → 手机**：电脑文件管理器右键文件 →「发送到手机」，手机保存到
  `Download/LinuxPhoneSync` 并弹通知；**点通知（或通知上的「打开」）会打开 App 并打开该文件**。
  收到的文件同时进入 App 首页「最近收到的文件」：点按打开，长按或点右侧「⋮」可移除记录/删除文件；
  右上角「管理」可清理「今天」之前的旧文件，或只清空列表（不删除文件）。
  收到 APK 时通知文字是「点按安装」，第一次需要先在通知上点「允许安装」，或在 App 启动时弹出的
  「需要允许安装应用」提示中点「去设置」，在系统设置里允许本 App 安装未知应用；
- **电脑文件夹 → 手机**：右键文件夹，自动打包为 `<文件夹名>.zip` 再发送。

---

## 配置

`~/.config/linux-phone-sync/config.json`：

```json
{
  "host": "0.0.0.0",
  "port": 5342,
  "download_dir": "",
  "poll_interval": 0.5,
  "control_socket": "",
  "log_file": "",
  "notify": true
}
```

| 字段 | 说明 |
|------|------|
| `host` | 监听地址；只想本机/局域网某网卡可改 |
| `port` | TCP 端口，和手机 App 里填的一致 |
| `download_dir` | 手机上传保存目录；空 = 自动使用当前用户的下载目录（`xdg-user-dir DOWNLOAD`，中文系统通常是 `~/下载`，否则 `~/Downloads`） |
| `poll_interval` | 主机剪贴板轮询间隔（秒） |
| `control_socket` | 本机 Unix socket 路径；空 = 默认路径 |
| `log_file` | 日志文件；空 = 只输出到 journald/stdout |
| `notify` | 是否发桌面通知（收到手机文件、错误等） |

默认控制口：

```
$XDG_RUNTIME_DIR/linux-phone-sync/control.sock
# 没有 XDG_RUNTIME_DIR 时：
~/.cache/linux-phone-sync/control.sock
```

---

## 故障排查

### 右键没有「发送到手机」

1. 确认已装 `python3-nautilus`：
   ```bash
   sudo apt install python3-nautilus
   ```
2. 更新/重启 Nautilus：
   ```bash
   nautilus -q
   ```
   下次打开文件管理器会自动重启并加载扩展。
3. 直接用回退项：**右键 → 脚本 → 发送到手机**（不需要重启，已安装即可用）。
4. 查看扩展错误日志：
   `~/.cache/linux-phone-sync/extension.log`
5. 手动验证 helper：
   ```bash
   python3 ~/.local/share/linux-phone-sync/host/send_to_phone.py --status
   python3 ~/.local/share/linux-phone-sync/host/send_to_phone.py 某个文件
   ```

### 手机没连接 / 发送失败

```bash
systemctl --user status linux-phone-sync
python3 ~/.local/share/linux-phone-sync/host/send_to_phone.py --status
journalctl --user -u linux-phone-sync -n 50 --no-pager
```

- `clients: []` 表示手机没连上：检查手机 App 是否已点「连接」、IP/端口是否正确、防火墙是否放行 5342；
- `no_device`：同上；
- 端口被占用：改配置里的 `port`，手机端也改成一样的端口。

### 主机 → 手机剪贴板不工作

- 确认主机装了 `xclip`/`xsel`（X11）或 `wl-clipboard`（Wayland）：
  ```bash
  xclip -selection clipboard -o     # X11
  wl-paste --no-newline            # Wayland
  ```
- 看守护进程启动日志里「剪贴板读取/写入」是否为「可用」；
- systemd 用户服务一般能拿到 `DISPLAY`/`XAUTHORITY`；如果日志里显示没有显示环境，
  在服务里加 `Environment=DISPLAY=:0` 和
  `Environment=XAUTHORITY=/run/user/1000/gdm/Xauthority`（按实际改）。

### 手机 → 主机剪贴板不工作

- Android 10+ 必须授予「显示在其他应用上层」权限（App 首页有按钮）；
- 不授权时，只有 App 在前台时才能同步；
- 后台同步靠轮询，复制后最多等一个「后台剪贴板轮询间隔」（默认 2 秒）再到电脑粘贴；
- 如果打字/游戏被轮询打扰，把首页的间隔调大（最长 10 秒）；
- 部分厂商系统会拦截悬浮窗焦点或后台，给 App 加自启动/电池白名单；
- 看手机日志确认悬浮窗是否拿到了焦点：
  `adb logcat -s SyncService` 里如果出现「悬浮窗未能获得焦点 / 仍不可读」，
  说明该系统限制了悬浮窗焦点，需要在系统设置里允许后台弹窗/悬浮窗，或改用 Shizuku 方案。

### 手机收不到文件 / 文件保存失败

- 确认手机 App 已连接，且通知权限已给（失败会有通知）；
- Android 10+ 保存到 `Download/LinuxPhoneSync` 不需要存储权限；
- Android 9 及以下如果没有给存储权限，会退到 App 专属目录，通知里会显示实际路径；
- 同名文件会自动改名，不会覆盖。

### 收到的 APK 点通知装不上

- Android 8 起安装 APK 需要「安装未知应用」授权，这是系统安全限制，不是文件没收到；
- 点通知上的「允许安装」，或在 App 启动时弹出的「需要允许安装应用」提示中点「去设置」，
  在系统设置里允许本 App 安装未知应用，再点一次通知里的「安装」或首页「最近收到的文件」中对应的 APK；
- 已经装过本 App 的旧版本时，新 APK 会覆盖升级，签名一致即可。

### 文件上传中断

- 守护进程会在连接断开时删除临时 `.part` 文件，不会留下半截文件；
- 上传完成后才原子改名为正式文件名；
- 重名会自动变成 `name (1).ext`。

---

## 安全说明

- **仅明文局域网**：无 TLS、无认证、无配对码；不要在不可信网络/公网暴露 5342 端口。
- 手机连上后即可读写主机剪贴板、上传文件；请只在可信家庭/办公局域网使用。
- 本机控制口是 Unix domain socket，权限 `0600`，所在目录 `0700`，只允许当前用户调用。
- 收到的文件名会做路径穿越清洗，保存目录不会被 `../` 逃逸。
- 文件夹发送会打包成 zip，不跟随符号链接。
- 如要跨网段，建议套 Tailscale/ZeroTier，或在 TCP 层加 TLS。

---

## 已知限制

- 剪贴板只同步**纯文本**；图片/文件不会走剪贴板通道（图片可右键当文件发）。
- 剪贴板有大小保护：主机约 2 MB，手机约 1 M 字符，超出会跳过并记日志。
- Android 10+ 后台读剪贴板依赖「悬浮窗抢焦点 + 轮询」，轮询瞬间可能让当前输入法/游戏短暂失焦；
  这是系统限制下的折中，默认每 2 秒一次，可在 App 首页调大间隔。
- 剪贴板同步本身不再弹 App 通知；Android 12+ 读取剪贴板时系统可能显示一次「已粘贴」隐私提示，
  这是系统 UI，App 无法关闭。
- 主机向手机发文件是**广播给所有在线手机**；没有做按设备选择。
- 大文件夹打包/大文件发送会占用该连接的发送队列；期间该手机的剪贴板推送会排队。
- Nautilus 的部分版本可能不显示 Python 扩展的直接菜单项，此时用「脚本」回退项。
- 没有实现 mDNS 自动发现，需要手动填 IP。
- 「最近收到的文件」最多保留 500 条记录；记录被挤出列表后，文件仍留在 `Download/LinuxPhoneSync`，只是不再显示在 App 里。

---

## 开发与测试

- 主机：纯 Python 标准库；`host/selftest.py` 不依赖手机和图形环境（剪贴板用 mock）。
- 实测过：X11 + xclip 下双向剪贴板、双向文件、文件夹 zip、右键 helper 全链路。
- 安卓：`./gradlew assembleDebug`，`./gradlew lintDebug` 通过（0 error；仅 targetSdk 34 的提示）。
- 协议改动时请同时更新 `host/daemon.py`、`host/selftest.py`、`SyncService.kt` 的常量与消息处理。

### 手动验收清单

1. 电脑复制一段中文/英文，手机任意输入框粘贴，内容一致；
2. 手机复制一段文字（先授予悬浮窗权限，退到桌面或其他 App 再复制），
   等待一个轮询间隔后电脑 `Ctrl+V`，内容一致；
3. 手机 App 选一个文件发送，电脑用户的下载目录（如 `~/下载`）出现同名文件，大小/内容一致；
4. 电脑文件管理器右键文件 →「发送到手机」，手机 `Download/LinuxPhoneSync` 出现文件并弹通知；
   点通知或「打开」能直接用系统查看器打开文件；
5. 右键一个文件夹，手机收到 `<文件夹名>.zip`，解压内容完整；
6. 两端连续互相复制，不会出现来回反弹/重复推送。

---

## 相关参考

- [KDE Connect](https://kde.org/products/kdeconnect/)：功能更全的现成方案；本项目是其「剪贴板 + 文件」的精简自研版。
- [UniClipboard Android 剪贴板访问说明](https://github.com/uniclipboard/uniclipboard)：Android 10+ 后台剪贴板的悬浮窗/Shizuku 方案参考。
- [nautilus-python](https://gnome.pages.gitlab.gnome.org/nautilus-python/)：Nautilus 扩展 API。
