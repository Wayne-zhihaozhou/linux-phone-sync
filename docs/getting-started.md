# 首次使用指南

从零开始把「互传（Linux Phone Sync）」跑通：电脑 + 手机在同一 Wi-Fi 下，剪贴板双向同步、文件双向传输。

> 本文只讲**第一次怎么用**。实现原理、踩坑与探索过程见 [copy-detection-a11y.md](copy-detection-a11y.md)。

---

## 0. 准备

| 需要 | 说明 |
|---|---|
| Linux 电脑 | 作为「主机」，需 Python 3.10+（守护进程只用标准库） |
| Android 手机 | `minSdk 24`；**推荐 Android 12+**（复制检测依赖「已复制」Toast，12+ 覆盖最全） |
| 网络 | 电脑与手机连**同一个** Wi-Fi / 局域网 |
| 电脑端剪贴板工具 | X11 用 `xclip`/`xsel`，Wayland 用 `wl-clipboard`（安装脚本可代装） |

---

## 1. 电脑端：安装守护进程（Linux）

在仓库根目录执行：

```bash
cd linux-phone-sync
host/install.sh --with-deps
```

它会：

- 把守护进程装到 `~/.local/share/linux-phone-sync`；
- 生成配置 `~/.config/linux-phone-sync/config.json`；
- 注册并启动 **systemd 用户服务** `linux-phone-sync.service`；
- 安装文件管理器「发送到手机」右键菜单；
- `--with-deps` 会用 `sudo apt` 补齐 `xclip` / `wl-clipboard` / `python3-nautilus` 等依赖（不需要可去掉该参数）。

> 不用 systemd 时可手动前台运行：
> ```bash
> python3 host/daemon.py            # 默认监听 0.0.0.0:5342
> python3 host/daemon.py --help     # 查看 --port / --config 等参数
> ```

确认服务在跑：

```bash
systemctl --user status linux-phone-sync.service
python3 host/send_to_phone.py --status
```

---

## 2. 电脑端：查局域网 IP，放行端口

```bash
hostname -I                # 取第一段的局域网地址，形如 192.168.1.23
# 或
ip -4 addr show | grep inet
```

防火墙需放行 **TCP 5342**（默认端口）：

```bash
sudo ufw allow 5342/tcp                     # Ubuntu/Debian
# firewalld:
# sudo firewall-cmd --add-port=5342/tcp --permanent && sudo firewall-cmd --reload
```

> 端口可在 `~/.config/linux-phone-sync/config.json` 的 `port` 修改；改完 `systemctl --user restart linux-phone-sync`。

> **接收文件后自动打开**：手机传到电脑的文件保存后会用桌面默认程序直接打开（图片看图片、PDF 读 PDF）。若想改为只保存不打开，在 `~/.config/linux-phone-sync/config.json` 里设 `"open_after_receive": false`，或前台运行时加 `--no-auto-open`；改完重启服务。无图形界面的服务器上该开关仅记录日志、不会报错。

---

## 3. 手机端：安装 App

从 [Releases](https://github.com/Wayne-zhihaozhou/linux-phone-sync/releases) 下载 `linux-phone-sync-debug-<版本>.apk` 安装；或自行编译（见下）。

```bash
# 自己编译（debug 包，debug key 签名，可直接侧载）
cd android
export ANDROID_HOME=$HOME/Android/Sdk ANDROID_SDK_ROOT=$HOME/Android/Sdk
./gradlew assembleDebug
# 产物：android/app/build/outputs/apk/debug/linux-phone-sync-debug-0.4.0.apk
```

---

## 4. 手机端：首次授权（最关键）

打开 App，**顶部黄色横幅**会列出缺失的权限，并**自动跳到对应设置页**。逐项开启：

| 权限 | 为什么需要 |
|---|---|
| 无障碍「复制检测」 | **核心**：识别你点了复制，才谈得上同步 |
| 悬浮窗 | 后台读取手机剪贴板 |
| 电池优化白名单 | 后台稳定、不被系统限流 |
| 安装未知应用 | 打开 / 安装收到的安装包（可选） |
| 通知 | 服务状态与「同步剪贴板」按钮（可选） |

全部开启后横幅自动消失。

### 建议：设置成「只授权一次」

vivo / 部分国产 ROM 在 App 被强停或从最近任务划掉时，会**收回无障碍权限**。用一次性 adb 授予写系统设置权限后，App 每次启动会自动把无障碍补回来，无需反复授权：

```bash
adb shell pm grant com.linux.phonesync android.permission.WRITE_SECURE_SETTINGS
```

- 只需执行**一次**，之后可以永久关闭无线调试，不影响、也不耗电；
- 不想用 adb：App「最近文件 → 管理 → 自启动白名单」把本应用加入允许，能减少被收回（但系统强停仍会收回）。

> 开启后可在 App 里回到前台验证：若被系统收回，会提示「已自动恢复无障碍授权」。

---

## 5. 连接电脑

1. 手机 App 顶部输入框填**电脑的局域网 IP**，例如 `192.168.1.23`；
   需要自定义端口时写 `192.168.1.23:5342`（默认就是 5342）。
2. 点「连接」，成功后按钮变为「断开」。

---

## 6. 开始使用

| 方向 / 功能 | 操作 |
|---|---|
| 手机 → 电脑 剪贴板 | 在手机上复制文本（长按复制即可），电脑剪贴板自动更新 |
| 电脑 → 手机 剪贴板 | 在电脑上复制文本，手机剪贴板自动更新 |
| 手机 → 电脑 文件 | App 点「选择文件发送到电脑」，保存到电脑下载目录后自动用默认程序打开（可在配置里关闭） |
| 电脑 → 手机 文件 | 文件管理器里右键文件 / 文件夹 →「发送到手机」（文件夹自动打包 zip） |

> 复制检测覆盖：普通输入框、浏览器、豆包等（有「已复制」Toast 或可访问复制按钮）；微信消息长按菜单依赖「已复制」Toast。完全没有 Toast 的自绘菜单无法感知。

---

## 7. 常见问题

| 现象 | 排查 |
|---|---|
| 手机连不上电脑 | 是否同一 Wi-Fi；IP 填对；电脑 5342 没被防火墙拦；`systemctl --user status linux-phone-sync` |
| 手机复制了但电脑没反应 | 无障碍服务是否开启（看 App 顶部横幅）；vivo 强停后是否被收回；该 App 复制时是否弹「已复制」 |
| 电脑复制了但手机没反应 | 电脑守护进程是否在跑；App 是否已「连接」；`python3 host/send_to_phone.py --status` |
| 微信 / 豆包 复制不同步 | 依赖「已复制」Toast；若该 App 复制不弹 Toast 则无法感知 |
| 电脑重启后不同步 | 用户级服务默认登录后启动；无人登录也要跑可执行 `loginctl enable-linger $USER` |
| 电脑→手机 右键菜单没有「发送到手机」 | 重新执行 `host/install.sh`（不带 `--no-menu`） |

---

## 8. 调试

```bash
# 电脑端
systemctl --user status linux-phone-sync.service
journalctl --user -u linux-phone-sync -f
python3 host/send_to_phone.py --status

# 手机端（需 adb）
adb logcat -s ClipWatcher BgClipboard SyncService
```

关键日志：`手机剪贴板 -> 主机`、`检测到复制`、`读取结束`、`通知/吐司`、`真实选区`、`选区塌缩`。
