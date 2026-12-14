@echo off
setlocal
REM ============================================================
REM  Linux Phone Sync - Windows 守护进程启动脚本
REM  前提：本机已安装 Python 3.10+，且 `python` 已在 PATH 中。
REM       （安装时勾选 "Add Python to PATH"）
REM  用法：
REM     start.bat                 用内置默认配置启动
REM     start.bat --config "路径"  指定 JSON 配置文件（可选）
REM  剪贴板同步在 Windows 上走内置 PowerShell，无需额外安装。
REM ============================================================
cd /d "%~dp0"

where python >nul 2>nul
if errorlevel 1 (
    echo [错误] 未检测到 python。请先安装 Python 3.10+ 并勾选 "Add Python to PATH"，
    echo        或在命令里把 python 换成完整路径（如 C:\Python312\python.exe）。
    pause
    exit /b 1
)

if not exist "daemon.py" (
    echo [错误] 未找到 daemon.py，请在 host/ 目录下运行本脚本。
    pause
    exit /b 1
)

echo 正在启动 Linux Phone Sync 守护进程（Ctrl+C 退出）...
python daemon.py %*
endlocal
