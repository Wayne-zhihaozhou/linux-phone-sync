#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Linux Phone Sync - 主机「发送到手机」小工具

由文件管理器右键菜单调用（Nautilus / Nemo / Caja / Dolphin / Thunar ...），
通过本机 Unix socket 把选中的文件/文件夹交给守护进程，再推送到已连接的手机。

特点：
  * 不开终端、不开窗口；
  * 守护进程不在 / 手机未连接时，只用桌面通知提示；
  * 文件夹会自动打包成 zip 再发送（由守护进程完成）。

用法：
    python3 send_to_phone.py [--quiet] 文件或文件夹...
    python3 send_to_phone.py --status          # 查看守护进程状态（命令行调试用）
"""

import argparse
import json
import os
import shutil
import socket
import subprocess
import sys
import time
import urllib.parse

APP_NAME = "Linux Phone Sync"
LOG_MAX_BYTES = 1024 * 1024


def control_socket_path() -> str:
    env = os.environ.get("LP_SYNC_CONTROL_SOCKET")
    if env:
        return os.path.abspath(os.path.expanduser(env))
    if sys.platform == "win32":
        # Windows 的 AF_UNIX socket 路径需短且父目录必须存在；用 %TEMP% 最稳。
        base = os.environ.get("TEMP") or os.path.join(os.path.expanduser("~"), "AppData", "Local", "Temp")
        return os.path.join(base, "linux-phone-sync", "control.sock")
    # 优先持久化的 XDG_DATA_HOME（~/.local/share）：/run 会被 systemd-tmpfiles 周期性清理而可能丢失。
    data = os.environ.get("XDG_DATA_HOME") or os.path.join(os.path.expanduser("~"), ".local", "share")
    return os.path.join(data, "linux-phone-sync", "control.sock")


def log_path() -> str:
    cache = os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache")
    return os.path.join(cache, "linux-phone-sync", "send.log")


def log(message: str) -> None:
    try:
        path = log_path()
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if os.path.exists(path) and os.path.getsize(path) > LOG_MAX_BYTES:
            os.replace(path, path + ".1")
        with open(path, "a", encoding="utf-8") as f:
            f.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')} {message}\n")
    except OSError:
        pass


def notify(title: str, body: str) -> None:
    exe = shutil.which("notify-send")
    if not exe:
        return
    try:
        subprocess.run(
            [exe, "-a", APP_NAME, "-i", "phone", title, body],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=3,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        pass


def normalize_path(raw: str) -> str:
    """接受普通路径或 file:// URI。"""
    raw = raw.strip()
    if raw.startswith("file://"):
        parsed = urllib.parse.urlparse(raw)
        return urllib.parse.unquote(parsed.path)
    return os.path.abspath(os.path.expanduser(raw))


def request(req: dict, timeout: float) -> dict:
    path = control_socket_path()
    if not os.path.exists(path):
        raise FileNotFoundError(path)
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect(path)
        s.sendall((json.dumps(req, ensure_ascii=False) + "\n").encode("utf-8"))
        buf = bytearray()
        while b"\n" not in buf:
            chunk = s.recv(4096)
            if not chunk:
                break
            buf += chunk
        line = bytes(buf).split(b"\n", 1)[0]
        if not line:
            raise ConnectionError("守护进程没有返回结果")
        return json.loads(line.decode("utf-8"))
    finally:
        try:
            s.close()
        except OSError:
            pass


def describe_paths(paths) -> str:
    names = [os.path.basename(os.path.normpath(p)) or p for p in paths]
    if len(names) <= 3:
        return "、".join(names)
    return "、".join(names[:3]) + f" 等 {len(names)} 项"


def main() -> int:
    ap = argparse.ArgumentParser(add_help=True, description="发送文件/文件夹到手机")
    ap.add_argument("paths", nargs="*", help="要发送的文件或文件夹")
    ap.add_argument("--quiet", action="store_true", help="成功时不发桌面通知")
    ap.add_argument("--timeout", type=float, default=5.0, help="等待守护进程响应的秒数")
    ap.add_argument("--status", action="store_true", help="只查询守护进程状态")
    args = ap.parse_args()

    sock = control_socket_path()

    if args.status:
        try:
            resp = request({"cmd": "status"}, args.timeout)
        except FileNotFoundError:
            print(f"守护进程未运行（找不到 {sock}）")
            return 2
        except (OSError, ValueError, ConnectionError) as e:
            print(f"无法连接守护进程: {e}")
            return 2
        print(json.dumps(resp, ensure_ascii=False, indent=2))
        return 0 if resp.get("ok") else 1

    paths = []
    seen = set()
    for raw in args.paths:
        p = normalize_path(raw)
        if p and p not in seen:
            seen.add(p)
            paths.append(p)

    if not paths:
        log("没有收到路径参数")
        if not args.quiet:
            notify("发送到手机失败", "没有选中文件")
        return 1

    missing = [p for p in paths if not os.path.exists(p)]
    if missing:
        log(f"路径不存在: {missing}")
        if not args.quiet:
            notify("发送到手机失败", f"文件不存在：{describe_paths(missing)}")
        return 1

    try:
        resp = request({"cmd": "send_file", "paths": paths}, args.timeout)
    except FileNotFoundError:
        log(f"守护进程未运行: {sock}")
        if not args.quiet:
            notify("守护进程未运行", "请先启动 linux-phone-sync 服务，然后再试。")
        return 2
    except (OSError, ValueError, ConnectionError) as e:
        log(f"连接守护进程失败: {e}")
        if not args.quiet:
            notify("发送到手机失败", f"无法连接守护进程：{e}")
        return 2

    if resp.get("ok"):
        log(f"已排队: {paths} -> 响应={resp}")
        if not args.quiet:
            dirs = [p for p in paths if os.path.isdir(p)]
            extra = "（文件夹将打包为 zip）" if dirs else ""
            notify("已发送到手机", f"{describe_paths(paths)}{extra}")
        return 0

    error = resp.get("error")
    log(f"发送失败: {error} {resp}")
    if error == "no_device":
        msg = "手机未连接。请先在手机上打开 App 并点「连接」。"
    elif error == "not_found":
        msg = "文件不存在或没有权限读取。"
    elif error == "no_paths":
        msg = "没有选中文件。"
    else:
        msg = resp.get("message") or f"错误：{error}"
    if not args.quiet:
        notify("发送到手机失败", msg)
    return 1


if __name__ == "__main__":
    sys.exit(main())
