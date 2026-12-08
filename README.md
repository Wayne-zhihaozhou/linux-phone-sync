# Linux Phone Sync

一个**仅局域网**的轻量方案：Linux 主机跑 Python 守护进程，安卓手机通过 App 连接，实现
① 主机剪贴板变化 → **自动推送**到手机；② 手机上选文件 → **上传**到主机指定目录。

它没有 KDE Connect 那套设备发现/通知镜像/远程控制等重功能，只保留「剪贴板 + 文件」两条，代码量小、易定制。

---

## 能力与边界（先看这里）

| 方向 | 能力 | 说明 |
|------|------|------|
| 主机 → 手机 | 剪贴板**文本**自动同步 | 到达手机后直接写入本机剪贴板，用户可在任意 App 粘贴；App 内也提供「复制」按钮 |
| 手机 → 主机 | 文件上传到指定目录 | 用户在 App 里选文件（`ACTION_OPEN_DOCUMENT`），流式上传保存 |
| 发现/加密 | 局域网直连、明文 | 无 mDNS 自动发现、无加密；适合可信家庭网络。可扩展（见文末） |

**关于「粘贴」**：安卓出于沙箱限制，外部程序无法把内容塞进用户正在使用的任意 App。本方案的做法是——
到达手机后写入**系统剪贴板**（可随处粘贴）+ 在 App 里展示。这已是安卓能做到的「粘贴」极限；想要更像 KDE Connect
的「专用剪贴板历史页」也可在此基础上改造。

---

## 架构

```
[ Linux 主机 ]                        [ 安卓手机 ]
 daemon.py  ──TCP长连接──────▶  SyncService (前台服务)
   • 轮询剪贴板(./daemon.py)          • 维持连接、自动重连
   • 变化即广播给所有已连设备          • 接收剪贴板→写本机剪贴板+通知
   • 接收手机上传的文件               • 上传用户选中的文件
   systemd 托管 / 前台服务保活
```

协议为简单的**长度前缀帧**（见下），纯文本 JSON 控制 + 二进制文件分片，host/app 两端独立实现、互不依赖第三方库。

### 传输协议（便于二次开发）

`帧 = [uint32 body_length 大端][uint8 op][body...]`
- `op=1` CONTROL：`body` 为 UTF-8 JSON，消息类型有 `hello / ok / clipboard{type,text} / upload_start{filename,size} / upload_ack{ok,path} / upload_done{filename}`。
- `op=2` FILEDATA：`body` 是文件字节块（64KB 分片），先 `upload_start`、再若干 `FILEDATA`、最后 `upload_done`。

---

## 目录结构

```
linux-phone-sync/
├─ host/                     # Linux 端
│  ├─ daemon.py              # 守护进程（仅 Python 标准库）
│  ├─ selftest.py            # 自测：帧协议 + 文件接收 + 剪贴板推送
│  ├─ config.example.json    # 配置示例
│  ├─ systemd/               # systemctl 服务单元
│  └─ .gitignore
└─ android/                  # 安卓端（Kotlin，无第三方依赖）
   └─ app/                   # 前台服务 + 主界面 + Gradle 配置
```

---

## 主机端部署

### 依赖
- Python **3.10+**（仅标准库，`daemon.py` / `selftest.py` 均无需 pip 安装）。
- 剪贴板读取工具（**可选**；缺失时守护进程自动降级为「仅文件传输」，不报错）：
  - X11：`sudo apt install xsel`（或 `xclip`）
  - Wayland：`sudo apt install wayland-utils`（提供 `wl-paste`）

### 快速试用（手动运行）
```bash
cd host
python3 daemon.py --help          # 查看参数
python3 daemon.py                 # 默认监听 0.0.0.0:5342，下载目录 ~/.linux-phone-sync/downloads
# 自定义：
python3 daemon.py --port 9000 --download-dir /mnt/shared/phone-in
```

### 自测（无需手机）
```bash
cd host && python3 selftest.py    # 校验帧协议往返、文件接收、剪贴板推送，5/5 通过
```

### 作为系统服务运行
守护进程用 `systemd` 托管可开机自启、崩溃重启。剪贴板读取需要访问图形会话，**推荐用用户级服务**：

```bash
# 1) 部署文件
sudo mkdir -p /opt/linux-phone-sync/host
sudo cp daemon.py config.example.json /opt/linux-phone-sync/host/
sudo mkdir -p /etc/linux-phone-sync
sudo cp config.example.json /etc/linux-phone-sync/config.json   # 按需编辑端口/目录

# 2) 用用户服务（便于访问剪贴板与家目录），并开启常驻
systemctl --user enable --now linux-phone-sync.service
loginctl enable-linger zhihao        # 让服务在无登录时也运行
journalctl --user -u linux-phone-sync -f   # 查看日志
```
> 若坚持用多用户系统服务（`host/systemd/linux-phone-sync.service`），需确保设置了 `DISPLAY`，且剪贴板工具所在会话可达；否则仅文件传输可用。

---

## 安卓端构建与使用

### 要求
- Android Studio（Ladybug 及以上）导入即可，AS 自带 Gradle wrapper 与 Android SDK。
- 工程配置已锁定：AGP 8.5.2 / Kotlin 1.9.24 / `compileSdk=34` / `minSdk=24` / JDK 17（见 `android/` 下各 `build.gradle.kts`）。
- 若要从命令行构建，需先装 Android SDK（`sdkmanager adb`）并生成 Gradle wrapper：`gradle wrapper`，再 `./gradlew assembleDebug`。

### 步骤
1. Android Studio → *Open* → 选择 `android/` 目录，等待同步完成。
2. 用手机 USB 调试运行，或用模拟器（需与电脑同一局域网）。
3. 在 App 里输入**主机的局域网 IP**（如 `192.168.1.10`，端口默认 5342）→ 点 *连接*。
4. 授权通知权限；状态栏会出现「运行中…」前台服务通知，表示已连通。
5. **接收文件**：点 *选择文件发送到电脑* → 选文件，自动上传到主机下载目录。
6. **剪贴板**：在电脑上复制文本，手机会在通知 + App 内收到，可就地粘贴或点 *复制*。

> 让后台服务稳定存活：在系统 *设置 → 应用 → 自启动 / 电池优化* 中给本 App 放行（否则深度休眠可能被杀，重连会自动恢复）。

---

## 使用流程小结
1. 电脑运行守护进程（`daemon.py` 或 systemd）。
2. 手机与电脑**同一局域网**；App 填电脑 IP → 连接。
3. 之后：电脑复制→手机即时收到；手机上选文件→电脑下载目录即得。

---

## 已知限制 / 注意事项
- **仅明文局域网**，无加密、无认证；不建议暴露到公网/不可信网络（要跨网段可加 Tailscale/ZeroTier，或后续加入 TLS）。
- **剪贴板读取依赖图形会话**：X11 用 xsel/xclip 稳定；Wayland 下第三方读剪贴板受合成器安全策略限制，`wl-paste` 通常可用但非保证。
- **安卓「粘贴」极限**：到达手机即写入系统剪贴板，不能强行粘进用户正在用的 App（平台限制）。
- **后台存活**：依赖前台服务+通知；被强杀后会自动重连，但建议做电池白名单。
- 剪贴板目前仅处理**纯文本**（图片/二进制会跳过并记日志），可在此基础上扩展为文件形式推送。

---

## 可扩展方向
- 主机 → 手机**反向推文件**、手机剪贴板 → 主机同步。
- mDNS/Bonjour 自动发现对端，省去手动填 IP。
- 控制通道加 TLS/签名（参考轻量开源 `jgaa/shared` 的零信任 mTLS 设计）。
- Wayland 下用 D-Bus `org.freedesktop.portal.Clipboard` 读取剪贴板。

---

## 相关参考（更重但功能更全的现成方案）
- [KDE Connect](https://kde.org/products/kdeconnect/) —— 完整但偏重，本方案即为其「剪贴板+文件」的精简自研版。
- [jgaa/shared](https://github.com/jgaa/shared) —— server-less P2P、mTLS 零信任，适合对安全有要求的场景（偏手动传输）。
