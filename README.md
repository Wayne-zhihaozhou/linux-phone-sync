# Linux Phone Sync（互传）

这是一个安卓 + linux 端的应用，请使用 AI 协助你部署本项目。GitHub Release 上也有编译好的文件，提供使用。

- 最新编译版本：[前往 Releases](../../releases/latest)

## 功能

- 剪贴板双向同步
- 文件双向传输

<img src="APP_UI.jpg" style="width: 20%">

## 手机 → 电脑的后台剪贴板同步（一次性启用）

Android 10+ 不允许普通 App 在后台读剪贴板，但系统对 shell（uid 2000）身份有豁免。本项目的做法是：
主机端脚本把 `host/bridge/ClipboardBridge.java` 编译成一个小 dex、推到手机 `/data/local/tmp`，
再以 adb shell 身份用 `app_process` 拉起来；它每 150ms 读一次剪贴板，变化时把内容以 base64
打到 stdout，脚本解码后写进 Linux 剪贴板。这个读取进程运行在手机的系统 shell 身份下，**不在 APK 内**。

```bash
# 手机开启「USB 调试」并连上电脑（或先 adb connect <手机 ip>:<端口>）
python3 host/enable-clipboard-bridge.py            # 前台运行，Ctrl-C 停止
python3 host/enable-clipboard-bridge.py --detach   # 后台运行
python3 host/enable-clipboard-bridge.py --status   # 查看状态
```

- 不需要 root，不需要 Shizuku，不建浮窗、不抢焦点、不需要无障碍权限；
- 手机重启后需要重新运行一次；
- 电脑 → 手机方向始终自动，不依赖这个脚本。

