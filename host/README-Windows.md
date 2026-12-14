# Windows 部署说明（Linux Phone Sync 主机端）

主机端守护进程 `host/daemon.py` 是 **Python 3 + 纯标准库**，核心传输逻辑本身跨平台。
下面是把它跑在 Windows 上需要做的事。

## 前置条件

- 安装 **Python 3.10+**，安装时务必勾选 **Add Python to PATH**。
- Windows 10/11 自带 `powershell.exe`，剪贴板同步直接用它，**无需 pip 装任何库、无需下载**。

## 启动

双击或运行：

```bat
host\start.bat
```

它会用内置默认配置（监听 `0.0.0.0:5342`，控制口放在 `%TEMP%\linux-phone-sync\control.sock`）启动守护进程。
Ctrl+C 退出。

也可手动：

```bat
cd host
python daemon.py
```

## 剪贴板同步（Windows）

- 代码已内置 Windows 后端：读/写走系统 PowerShell 的 `Get-Clipboard` / `Set-Clipboard`。
- 无需第三方库、无需安装；通过 stdin/stdout 与原有机制复用同一套读写流程。
- 统一按 UTF-8 编解码，避免非拉丁字符经系统代码页乱码。

## 开机自启（替代 systemd）

Linux 上用 systemd 用户服务；Windows 没有 systemd，用**任务计划程序**：

1. 「任务计划程序」→ 创建基本任务 → 触发器选「登录时」。
2. 动作 → 启动程序：
   - 程序/脚本：`C:\...\linux-phone-sync\host\start.bat`（填绝对路径）
   - 起始于：`C:\...\linux-phone-sync\host`

## 已知限制 / 注意事项

- **控制口用 AF_UNIX socket**。Windows 上 Python 3.9+ 支持，但路径要短且父目录必须存在——默认已放到 `%TEMP%` 以满足。若仍报错，可用 `--control-socket "C:\Temp\lps\control.sock"` 显式指定一个短路径（先建好目录）。
- **右键「发送到手机」菜单**：Linux 版用 `install-context-menu.sh` 写 nautilus 菜单；Windows 文件管理器右键扩展不同，需另做（可后续补充 `.reg` + COM 扩展，或先用 `send_to_phone.py` 命令行兜底）：
  ```bat
  python host\send_to_phone.py --file "C:\path\to\file"
  ```
- 剪贴板轮询是「复制后稍延推送」的机制，Windows PowerShell 读取偶有延迟属正常。

## 验证

```bat
python host\selftest.py
```
