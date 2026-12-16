#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Linux Phone Sync - 主机端守护进程

功能（仅局域网，纯 Python 标准库）：
  1. 监听 TCP 端口，接受安卓手机建立的长连接。
  2. 剪贴板双向同步：
       - 主机复制 -> 轮询到变化 -> 推送所有已连接手机（手机写入系统剪贴板）；
       - 手机复制 -> 手机主动发来 clipboard 消息 -> 守护进程写入主机系统剪贴板。
     两个方向都做了回环抑制，不会互相反复推送。
  3. 文件双向传输：
       - 手机 -> 主机：手机上传，保存到用户自己的下载目录（默认 XDG，如 ~/下载）；
       - 主机 -> 手机：本机文件管理器右键「发送到手机」-> 本机 Unix socket
         -> 守护进程把文件推送给所有已连接手机。无需终端、无需界面。
  4. 本机 Unix socket 控制口（默认 $XDG_DATA_HOME/linux-phone-sync/control.sock），
     只允许当前用户访问，供 send_to_phone.py / 文件管理器右键菜单调用。

协议（与 Android 端一致）：
  帧格式: [uint32 body_length 大端][uint8 op][body...]
    op=1 CONTROL  -> body 是 UTF-8 JSON 控制消息
    op=2 FILEDATA -> body 是文件字节块（每块 <= 64KB）

控制消息：
  手机 -> 主机:
    hello        {device, features[]}          -> ok
    clipboard    {text}                        -> 写入主机剪贴板
    upload_start {filename, size}              -> upload_ack {ok, path}
    [FILEDATA...]
    upload_done  {filename}                    -> upload_result {ok, path}
    download_ack {id, ok, path?}               主机发文件前的确认
    download_result {id, ok, path?}            主机发文件完成后的结果
    ping                                       -> pong
  主机 -> 手机:
    clipboard    {text, source}
    download_start {id, filename, size}        -> 手机 download_ack
    [FILEDATA...]
    download_done  {id, filename}
    download_error {filename, error}
"""

import argparse
import errno
import glob
import hashlib
import json
import logging
import os
import queue
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import zipfile

# ----------------------------- 协议常量 -----------------------------------
OP_CONTROL = 1
OP_FILEDATA = 2
FRAME_HEADER_SIZE = 5          # 4 (length) + 1 (op)
CHUNK_SIZE = 64 * 1024
MAX_FRAME_BYTES = 16 * 1024 * 1024   # 单帧上限，防止恶意/错误长度占满内存
MAX_CLIPBOARD_BYTES = 2 * 1024 * 1024
MAX_LOCAL_REQUEST_BYTES = 1024 * 1024
PROTOCOL_VERSION = 2

DEFAULT_HOST = "0.0.0.0"
DEFAULT_PORT = 5342
DEFAULT_POLL_INTERVAL = 0.5

log = logging.getLogger("lp-sync")


# ----------------------------- 通用小工具 ---------------------------------
def _which(name):
    """在 PATH 中查找可执行文件。"""
    for p in os.environ.get("PATH", "").split(os.pathsep):
        cand = os.path.join(p, name)
        if os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    return None


def _home_dir() -> str:
    return os.path.expanduser("~")


def _user_dirs_download(config_home: str = None):
    """
    解析 XDG 的 user-dirs.dirs，返回其中配置的下载目录。

    例如中文系统里通常是：
        XDG_DOWNLOAD_DIR="$HOME/下载"
    没有配置或解析失败时返回 None。
    """
    config_home = config_home or os.environ.get("XDG_CONFIG_HOME") \
        or os.path.join(_home_dir(), ".config")
    path = os.path.join(config_home, "user-dirs.dirs")
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            for raw in f:
                line = raw.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, value = line.split("=", 1)
                if key.strip() != "XDG_DOWNLOAD_DIR":
                    continue
                value = value.strip()
                if len(value) >= 2 and value[0] == value[-1] == '"':
                    value = value[1:-1]
                value = value.replace("$HOME", _home_dir())
                value = os.path.expanduser(value)
                if value and os.path.isabs(value):
                    return value
    except OSError:
        pass
    return None


def default_download_dir() -> str:
    """
    手机上传文件的默认保存目录：当前 Linux 用户自己的下载目录。

    顺序：
      1. 环境变量 XDG_DOWNLOAD_DIR（如果有）；
      2. `xdg-user-dir DOWNLOAD`（桌面环境自带，中文系统会返回 ~/下载）；
      3. 解析 ~/.config/user-dirs.dirs；
      4. ~/Downloads / ~/下载；
      5. ~/Downloads（不存在则创建）。
    """
    home = _home_dir()

    env = os.environ.get("XDG_DOWNLOAD_DIR")
    if env:
        cand = os.path.abspath(os.path.expanduser(env))
        if cand and cand != home:
            return cand

    exe = _which("xdg-user-dir")
    if exe:
        try:
            p = subprocess.run(
                [exe, "DOWNLOAD"],
                capture_output=True,
                text=True,
                timeout=3,
                check=False,
            )
        except (OSError, subprocess.SubprocessError):
            p = None
        if p is not None and p.returncode == 0 and (p.stdout or "").strip():
            cand = os.path.abspath(os.path.expanduser(p.stdout.strip()))
            # 没配置下载目录时 xdg-user-dir 会回退到 $HOME，不要直接把文件撒到家目录。
            if cand and cand != home:
                return cand

    cand = _user_dirs_download()
    if cand and cand != home:
        return cand

    for name in ("Downloads", "下载"):
        cand = os.path.join(home, name)
        if os.path.isdir(cand):
            return cand
    return os.path.join(home, "Downloads")


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8", "replace")).hexdigest()


def safe_name(name, fallback="download"):
    """把对端传来的文件名变成安全的单层文件名（防路径穿越）。"""
    if not isinstance(name, str):
        name = str(name or "")
    # Windows 风格分隔符也一并去掉
    name = name.replace("\\", "/").split("/")[-1]
    # 去掉控制字符和 NUL；保留中文/空格等正常字符
    name = "".join(ch for ch in name if ch >= " " and ch != "\x7f")
    name = name.strip().strip(".")
    if not name or name in (".", ".."):
        name = fallback
    if len(name) > 200:
        base, ext = os.path.splitext(name)
        name = base[: 200 - len(ext)] + ext
    return name


def unique_name(directory, name):
    """在目录中找一个不冲突的文件名。"""
    base, ext = os.path.splitext(name)
    candidate = name
    i = 1
    while os.path.exists(os.path.join(directory, candidate)):
        candidate = f"{base} ({i}){ext}"
        i += 1
    return candidate


def notify_desktop(title: str, body: str, urgency: str = "normal") -> None:
    """尽力发桌面通知；没有 notify-send/DBus 时安静失败。"""
    exe = _which("notify-send")
    if not exe:
        return
    try:
        subprocess.run(
            [exe, "-a", "Linux Phone Sync", "-i", "phone", "-u", urgency, title, body],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=3,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        pass


# ----------------------------- 会话环境探测 -------------------------------
def _iter_x11_sockets():
    """返回 [(display, socket 路径)]，按 socket 修改时间从新到旧。

    重新登录后显示号会变（:0 -> :2），最新的那个 socket 才是当前会话。
    """
    base = "/tmp/.X11-unix"
    try:
        names = os.listdir(base)
    except OSError:
        return []
    found = []
    for name in names:
        if not (name.startswith("X") and name[1:].isdigit()):
            continue
        path = os.path.join(base, name)
        try:
            mtime = os.path.getmtime(path)
        except OSError:
            mtime = 0.0
        found.append((":" + name[1:], path, mtime))
    found.sort(key=lambda item: item[2], reverse=True)
    return [(display, path) for display, path, _ in found]


def _x11_display_alive(display: str) -> bool:
    """DISPLAY 指向的 X socket 是否还在。"""
    if not display:
        return False
    num = display.split(":")[-1].split(".")[0]
    return os.path.exists(os.path.join("/tmp/.X11-unix", "X" + num))


def _iter_wayland_sockets():
    runtime = os.environ.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}"
    try:
        names = os.listdir(runtime)
    except OSError:
        return []
    return sorted(
        name for name in names
        if name.startswith("wayland-") and not name.endswith(".lock")
    )


def _wayland_socket_alive(name: str) -> bool:
    if not name:
        return False
    runtime = os.environ.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}"
    return os.path.exists(os.path.join(runtime, name))


def prepare_session_environment(force: bool = False) -> None:
    """
    以 systemd 用户服务启动时，环境里可能没有 DISPLAY/XAUTHORITY/DBUS。
    这里尽力从当前登录会话里自动发现，方便剪贴板和桌面通知工作。

    force=True 用于「用户重新登录/切换会话」之后：此时旧的 DISPLAY 还留在进程环境里，
    但对应的 X socket 早就没了，必须校验后重新挑一个可用的显示。
    """
    uid = os.getuid()
    runtime = os.environ.get("XDG_RUNTIME_DIR") or f"/run/user/{uid}"

    if not os.environ.get("DBUS_SESSION_BUS_ADDRESS"):
        bus = f"/run/user/{uid}/bus"
        if os.path.exists(bus):
            os.environ["DBUS_SESSION_BUS_ADDRESS"] = f"unix:path={bus}"

    wayland = os.environ.get("WAYLAND_DISPLAY")
    if wayland and not _wayland_socket_alive(wayland):
        wayland = None
    if not wayland:
        sockets = _iter_wayland_sockets()
        wayland = sockets[0] if sockets else None
    if wayland:
        os.environ["WAYLAND_DISPLAY"] = wayland
    elif force:
        os.environ.pop("WAYLAND_DISPLAY", None)

    display = os.environ.get("DISPLAY")
    if display and not _x11_display_alive(display):
        if force:
            log.info("DISPLAY=%s 对应的 X socket 已不存在，重新探测当前会话", display)
        display = None
    if not display:
        sockets = _iter_x11_sockets()
        display = sockets[0][0] if sockets else None
    if display:
        os.environ["DISPLAY"] = display
    elif force:
        os.environ.pop("DISPLAY", None)

    if os.environ.get("DISPLAY"):
        auth = os.environ.get("XAUTHORITY")
        if auth and not os.path.isfile(auth):
            auth = None
        if not auth:
            candidates = [os.path.expanduser("~/.Xauthority")]
            candidates += sorted(glob.glob(f"/run/user/{uid}/*/Xauthority"))
            candidates += sorted(glob.glob(f"/run/user/{uid}/*Xauthority*"))
            for cand in candidates:
                if os.path.isfile(cand):
                    os.environ["XAUTHORITY"] = cand
                    break

    log.debug(
        "会话环境: DISPLAY=%r WAYLAND_DISPLAY=%r XAUTHORITY=%r DBUS=%r",
        os.environ.get("DISPLAY"),
        os.environ.get("WAYLAND_DISPLAY"),
        os.environ.get("XAUTHORITY"),
        os.environ.get("DBUS_SESSION_BUS_ADDRESS"),
    )


# ----------------------------- 剪贴板读写 ---------------------------------
def _looks_like_display_error(text: str) -> bool:
    """判断工具报错是「连不上显示服务器」而不是「剪贴板为空/无选区」。"""
    low = (text or "").lower()
    return any(
        needle in low
        for needle in (
            "can't open display",
            "cannot open display",
            "unable to open display",
            "failed to connect to display",
            "failed to connect to a wayland server",
            "no wayland display",
            "could not connect to wayland",
            "compositor does not provide",
            "error: xdg_runtime_dir not set",
            "no such file or directory",
        )
    )


class ClipboardTools:
    """
    X11 用 xclip/xsel，Wayland 用 wl-clipboard。
    读取和写入分别探测；任一不可用时只禁用对应方向，不影响文件传输。

    两个坑（都是实测踩过的）：
      1. 工具「装了」不等于「能用」。用户重新登录后 X 显示号会从 :0 变成 :2，
         xclip 还在 PATH 里，但一跑就报 `Error: Can't open display: :0`。
         所以这里用真实调用来探测，并在失败时刷新会话环境后重试一次。
      2. xclip/wl-copy 会 fork 子进程持有选区，用 stderr=PIPE 会一直等到超时，
         因此 stderr 统一收集到临时文件里（普通文件，子进程继承也不会卡住）。
    """

    def __init__(self):
        self.session = None
        self.read_cmd = None
        self.write_cmd = None
        self._last_refresh = 0.0
        self._read_warned = False
        self._write_warned = False
        self._write_fail_notified = False
        self._detect(force_env=True)

    # -- 执行 ------------------------------------------------------------
    def _exec(self, cmd, data=None, timeout=3.0):
        """返回 (returncode, stdout, stderr)。data 非 None 表示写入。"""
        with tempfile.TemporaryFile() as err:
            try:
                p = subprocess.run(
                    cmd,
                    input=data,
                    stdout=subprocess.PIPE if data is None else subprocess.DEVNULL,
                    stderr=err,
                    timeout=timeout,
                    check=False,
                )
            except subprocess.TimeoutExpired:
                return -9, b"", "timeout"
            except OSError as e:
                return -1, b"", str(e)
            err.seek(0)
            return p.returncode, p.stdout or b"", err.read().decode("utf-8", "replace").strip()

    def _probe_read(self, read_cmd):
        """真实跑一次读取命令，确认它能连上显示服务器。"""
        rc, out, err = self._exec(read_cmd, timeout=2.0)
        if rc == 0 or out:
            return True
        return not _looks_like_display_error(err)

    # -- 探测 ------------------------------------------------------------
    def _pick(self, session):
        """按会话类型给出 (read_cmd, write_cmd)，工具不存在的位置是 None。"""
        if session == "wayland":
            wl_paste = _which("wl-paste")
            wl_copy = _which("wl-copy")
            return (
                [wl_paste, "--no-newline", "--no-wait"] if wl_paste else None,
                [wl_copy] if wl_copy else None,
            )
        xclip = _which("xclip")
        xsel = _which("xsel")
        if xclip:
            return (
                [xclip, "-selection", "clipboard", "-o"],
                [xclip, "-selection", "clipboard", "-in"],
            )
        if xsel:
            return ([xsel, "--clipboard", "--output"], [xsel, "--clipboard", "--input"])
        return (None, None)

    def _detect(self, force_env: bool = False):
        prepare_session_environment(force=force_env)
        has_x11 = bool(os.environ.get("DISPLAY"))
        has_wayland = bool(os.environ.get("WAYLAND_DISPLAY"))
        session_hint = (os.environ.get("XDG_SESSION_TYPE") or "").lower()
        order = ["wayland", "x11"] if (
            session_hint == "wayland" or (has_wayland and not has_x11)
        ) else ["x11", "wayland"]

        chosen = None
        tried = []
        for session in order:
            if session == "x11" and not has_x11:
                continue
            if session == "wayland" and not has_wayland:
                continue
            read_cmd, write_cmd = self._pick(session)
            if not read_cmd and not write_cmd:
                tried.append((session, "工具未安装"))
                continue
            if read_cmd and self._probe_read(read_cmd):
                chosen = (session, read_cmd, write_cmd)
                break
            if not read_cmd:
                chosen = (session, None, write_cmd)
                break
            tried.append((session, "无法连接显示服务器"))

        if chosen:
            self.session, self.read_cmd, self.write_cmd = chosen
        else:
            self.session, self.read_cmd, self.write_cmd = None, None, None

        if self.read_cmd:
            log.info("剪贴板读取: %s", " ".join(self.read_cmd))
        if self.write_cmd:
            log.info("剪贴板写入: %s", " ".join(self.write_cmd))
        if not self.read_cmd:
            log.warning("手机 -> 主机剪贴板同步不可用：%s", self._diagnose(tried))
        if not self.write_cmd:
            log.warning("主机 -> 手机剪贴板同步不可用：%s", self._diagnose(tried))

    @staticmethod
    def _diagnose(tried) -> str:
        if not tried:
            return "没有检测到图形会话（DISPLAY / WAYLAND_DISPLAY 都为空），剪贴板同步只在图形登录后可用"
        parts = []
        missing_tool = False
        for session, reason in tried:
            if reason == "工具未安装":
                missing_tool = True
            if session == "x11":
                parts.append(f"X11（DISPLAY={os.environ.get('DISPLAY') or '未设置'}）{reason}")
            else:
                parts.append(
                    f"Wayland（WAYLAND_DISPLAY={os.environ.get('WAYLAND_DISPLAY') or '未设置'}）{reason}"
                )
        message = "；".join(parts)
        if missing_tool:
            message += "。可安装 xclip（X11，如 `sudo apt install xclip`）或 wl-clipboard（Wayland）"
        return message

    def _refresh_session(self, reason: str) -> bool:
        """显示环境失效时刷新一次（5 秒内只做一次，避免刷日志）。"""
        now = time.monotonic()
        if now - self._last_refresh < 5.0:
            return False
        self._last_refresh = now
        old_display = os.environ.get("DISPLAY")
        self._detect(force_env=True)
        if self.read_cmd or self.write_cmd:
            log.info(
                "已刷新剪贴板会话环境（原因：%s；DISPLAY %s -> %s）",
                reason,
                old_display or "无",
                os.environ.get("DISPLAY") or "无",
            )
            self._read_warned = False
            self._write_warned = False
            return True
        return False

    # -- 读 --------------------------------------------------------------
    def read_text(self, _retry: bool = True):
        """读取剪贴板文本；非文本/空/失败返回 None。"""
        if not self.read_cmd:
            return None
        rc, raw, err = self._exec(self.read_cmd, timeout=2.0)
        if rc != 0 and not raw:
            if _retry and _looks_like_display_error(err) and self._refresh_session("读剪贴板失败"):
                return self.read_text(_retry=False)
            if not self._read_warned:
                self._read_warned = True
                log.warning(
                    "读取主机剪贴板失败（%s）：%s",
                    " ".join(self.read_cmd),
                    err or f"返回 {rc}",
                )
            return None
        self._read_warned = False
        if not raw:
            return ""
        if len(raw) > MAX_CLIPBOARD_BYTES:
            log.warning("剪贴板内容过大（%d 字节），已跳过", len(raw))
            return None
        if b"\x00" in raw:
            log.debug("剪贴板含空字节，按二进制内容跳过")
            return None
        try:
            return raw.decode("utf-8")
        except UnicodeDecodeError:
            log.debug("剪贴板不是 UTF-8 文本（可能是图片），跳过")
            return None

    # -- 写 --------------------------------------------------------------
    def write_text(self, text: str, _retry: bool = True) -> bool:
        """把文本写入系统剪贴板。"""
        if not self.write_cmd:
            return False
        data = text.encode("utf-8")
        if len(data) > MAX_CLIPBOARD_BYTES:
            log.warning("要写入剪贴板的文本过大（%d 字节），已跳过", len(data))
            return False

        rc, _, err = self._exec(self.write_cmd, data=data, timeout=5.0)
        if rc == -9:
            # 正常情况下不会走到这里；工具坚持在前台持有选区时数据通常已写入，
            # 按成功处理，避免误报。
            log.debug("剪贴板写入工具未在 5 秒内退出（可能在前台持有选区）")
            return True
        if rc != 0:
            if _retry and _looks_like_display_error(err) and self._refresh_session("写剪贴板失败"):
                return self.write_text(text, _retry=False)
            if not self._write_warned:
                self._write_warned = True
                log.warning(
                    "无法写入主机剪贴板（%s 返回 %d）：%s",
                    " ".join(self.write_cmd),
                    rc,
                    err or "无错误输出",
                )
            return False
        self._write_warned = False
        self._write_fail_notified = False
        return True

    def take_failure_notice(self) -> bool:
        """一次失败爆发里只让上层弹一次桌面通知，避免每复制一次就弹一次。"""
        if self._write_fail_notified:
            return False
        self._write_fail_notified = True
        return True

class ClipboardReader:
    """轮询式剪贴板读取，并记忆上次看到的摘要用于去重/回环抑制。"""

    def __init__(self, poll_interval: float, tools: ClipboardTools):
        self.poll_interval = poll_interval
        self.tools = tools
        self._last_digest = None
        self._lock = threading.Lock()

    @property
    def available(self) -> bool:
        return bool(self.tools.read_cmd)

    def get_new(self):
        """返回新文本；没有变化返回 None。"""
        if not self.available:
            return None
        text = self.tools.read_text()
        if text is None:
            return None
        digest = sha256_text(text)
        with self._lock:
            if digest == self._last_digest:
                return None
            self._last_digest = digest
        return text

    def mark_seen(self, text: str) -> None:
        """标记为「已经是最新内容」，避免轮询把它又推回手机。"""
        with self._lock:
            self._last_digest = sha256_text(text)

    def is_current(self, text: str) -> bool:
        with self._lock:
            return self._last_digest == sha256_text(text)


class ClipboardWriter:
    """写入系统剪贴板，并记住最后写入的内容。"""

    def __init__(self, tools: ClipboardTools):
        self.tools = tools
        self._last_digest = None
        self._lock = threading.Lock()

    @property
    def available(self) -> bool:
        return bool(self.tools.write_cmd)

    def take_failure_notice(self) -> bool:
        """失败通知去重：返回 True 表示「这一轮失败还没弹过通知」。"""
        fn = getattr(self.tools, "take_failure_notice", None)
        return fn() if callable(fn) else True

    def write_text(self, text: str) -> bool:
        if not self.available:
            return False
        digest = sha256_text(text)
        with self._lock:
            if digest == self._last_digest:
                return True
            ok = self.tools.write_text(text)
            if ok:
                self._last_digest = digest
            return ok


# ----------------------------- 帧读写 --------------------------------------
def _recv_exact(sock, n: int):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return bytes(buf)


def read_frame(sock):
    """阻塞读取一整帧，返回 (op, body_bytes)；连接关闭/出错返回 None。"""
    header = _recv_exact(sock, FRAME_HEADER_SIZE)
    if header is None or len(header) < FRAME_HEADER_SIZE:
        return None
    (body_len,) = struct.unpack("!I", header[:4])
    op = header[4]
    if body_len > MAX_FRAME_BYTES:
        log.warning("帧长度异常（%d 字节），关闭连接", body_len)
        return None
    body = _recv_exact(sock, body_len) if body_len else b""
    if body is None:
        return None
    return op, body


def write_frame(sock, op: int, body: bytes) -> bool:
    payload = struct.pack("!I", len(body)) + bytes([op]) + body
    try:
        sock.sendall(payload)
        return True
    except OSError as e:
        log.debug("写入帧失败: %s", e)
        return False


def send_control(sock, msg_dict) -> bool:
    """直接向 socket 写一条控制消息（测试/单线程场景使用）。"""
    data = json.dumps(msg_dict, ensure_ascii=False).encode("utf-8")
    return write_frame(sock, OP_CONTROL, data)


# ----------------------------- 接收上传 ------------------------------------
class IncomingUpload:
    """手机 -> 主机的一次上传：先写临时文件，完成后原子改名。"""

    def __init__(self, server, filename: str, size):
        self.server = server
        self.original_name = safe_name(filename or "download")
        self.size = size if isinstance(size, int) and size >= 0 else None
        os.makedirs(server.download_dir, exist_ok=True)
        self.final_name = server.names.reserve(server.download_dir, self.original_name)
        self.final_path = os.path.join(server.download_dir, self.final_name)
        fd, self.tmp_path = tempfile.mkstemp(
            prefix=".lp-upload-", suffix=".part", dir=server.download_dir
        )
        self.fd = os.fdopen(fd, "wb")
        self.received = 0
        self._finished = False
        self._cleaned = False
        self._next_progress = 10 * 1024 * 1024
        log.info(
            "开始接收文件: %s（预期 %s 字节）-> %s",
            self.original_name,
            self.size if self.size is not None else "未知",
            self.final_path,
        )

    def write(self, data: bytes) -> None:
        if self._finished or self.fd is None:
            return
        self.fd.write(data)
        self.received += len(data)
        if self.received >= self._next_progress:
            log.info("接收中 %s: %.1f MB", self.final_name, self.received / 1048576)
            self._next_progress += 10 * 1024 * 1024

    def finish(self):
        if self._finished:
            return None
        self._finished = True
        assert self.fd is not None
        self.fd.close()
        self.fd = None
        if self.size is not None and self.received != self.size:
            self.abort()
            raise IOError(
                f"文件不完整：收到 {self.received} 字节，预期 {self.size} 字节"
            )
        try:
            os.replace(self.tmp_path, self.final_path)
        except OSError:
            self._cleanup_files()
            raise
        self._cleaned = True
        log.info("文件接收完成: %s（%d 字节）", self.final_path, self.received)
        return self.final_path

    def _cleanup_files(self):
        if self._cleaned:
            return
        self._cleaned = True
        if self.fd is not None:
            try:
                self.fd.close()
            except OSError:
                pass
            self.fd = None
        try:
            os.unlink(self.tmp_path)
        except OSError:
            pass
        self.server.names.release(self.final_name)

    def abort(self):
        self._finished = True
        self._cleanup_files()


class NameReserver:
    """给同时进行的多个上传预留最终文件名，避免互相覆盖。"""

    def __init__(self):
        self._lock = threading.Lock()
        self._names = set()

    def reserve(self, directory: str, name: str) -> str:
        base, ext = os.path.splitext(name)
        with self._lock:
            candidate = name
            i = 1
            while (
                candidate.lower() in self._names
                or os.path.exists(os.path.join(directory, candidate))
            ):
                candidate = f"{base} ({i}){ext}"
                i += 1
            self._names.add(candidate.lower())
            return candidate

    def release(self, name: str) -> None:
        with self._lock:
            self._names.discard(name.lower())


# ----------------------------- 客户端连接 ----------------------------------
class ClientConnection(threading.Thread):
    def __init__(self, sock, addr, server):
        super().__init__(daemon=True)
        self.sock = sock
        self.addr = addr
        self.server = server
        self.hello = {}
        self.features = set()
        self._out_q = queue.Queue()
        self._closed = threading.Event()
        self._writer = threading.Thread(target=self._writer_loop, daemon=True)
        self._upload = None
        self._upload_lock = threading.Lock()
        self._ack_lock = threading.Lock()
        self._pending_acks = {}

    # ---- 生命周期 ----
    def run(self):
        host, port = self.addr
        log.info("设备已连接: %s:%s", host, port)
        self._writer.start()
        try:
            while not self._closed.is_set():
                parsed = read_frame(self.sock)
                if parsed is None:
                    break
                op, body = parsed
                if op == OP_CONTROL:
                    if not self._handle_control(body):
                        break
                elif op == OP_FILEDATA:
                    self._handle_filedata(body)
                else:
                    log.warning("未知帧类型 op=%s，丢弃", op)
        except OSError as e:
            log.debug("连接异常关闭 %s:%s: %s", host, port, e)
        finally:
            self.close()
            self.server.remove_client(self)
            log.info(
                "设备已断开: %s:%s（当前在线 %d 台）",
                host,
                port,
                self.server.client_count(),
            )

    def close(self):
        if self._closed.is_set():
            return
        self._closed.set()
        try:
            self._out_q.put_nowait(None)
        except Exception:
            pass
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass
        with self._upload_lock:
            up, self._upload = self._upload, None
        if up is not None:
            up.abort()
        with self._ack_lock:
            for ev, _ in self._pending_acks.values():
                ev.set()
            self._pending_acks.clear()

    # ---- 发送队列 ----
    def enqueue_control(self, msg: dict) -> bool:
        if self._closed.is_set():
            return False
        data = json.dumps(msg, ensure_ascii=False).encode("utf-8")
        self._out_q.put((OP_CONTROL, data))
        return True

    def enqueue_file(self, path: str) -> bool:
        if self._closed.is_set():
            return False
        self._out_q.put(("file", path))
        return True

    def _writer_loop(self):
        try:
            while not self._closed.is_set():
                item = self._out_q.get()
                if item is None:
                    break
                try:
                    if isinstance(item, tuple) and item[0] == "file":
                        self._send_file(item[1])
                    else:
                        op, body = item
                        if not write_frame(self.sock, op, body):
                            break
                except Exception:
                    log.exception("发送单个任务失败，继续下一条")
        except Exception:
            log.exception("发送线程异常")
        finally:
            self.close()

    def _send_control_direct(self, msg: dict) -> bool:
        data = json.dumps(msg, ensure_ascii=False).encode("utf-8")
        return write_frame(self.sock, OP_CONTROL, data)

    def _send_file(self, path: str):
        """在发送线程里把一个文件（或文件夹打包后）发给手机。"""
        cleanup_dir = None
        send_path = path
        try:
            if os.path.isdir(path):
                log.info("正在打包文件夹: %s", path)
                send_path, cleanup_dir = zip_directory(path)
                if send_path is None:
                    self._send_control_direct(
                        {"type": "download_error", "filename": os.path.basename(path),
                         "error": "zip_failed"}
                    )
                    return
            if not os.path.isfile(send_path):
                self._send_control_direct(
                    {"type": "download_error", "filename": os.path.basename(send_path),
                     "error": "not_a_file"}
                )
                return
            name = os.path.basename(send_path)
            size = os.path.getsize(send_path)
            tid = uuid.uuid4().hex

            ack_event = threading.Event()
            ack_result = {}
            with self._ack_lock:
                self._pending_acks[tid] = (ack_event, ack_result)
            try:
                if not self._send_control_direct(
                    {"type": "download_start", "id": tid, "filename": name, "size": size}
                ):
                    return
                # 新手机在打开存储后会立即 ack；老版本不会 ack，等 4 秒后继续，
                # 保证向后兼容。
                ack_event.wait(4.0)
                if ack_result.get("ok") is False:
                    log.warning("手机拒绝接收 %s: %s", name, ack_result.get("error"))
                    self.server.notify(
                        "发送到手机失败", f"{name}: {ack_result.get('error') or '手机拒绝接收'}"
                    )
                    return
            finally:
                with self._ack_lock:
                    self._pending_acks.pop(tid, None)

            sent = 0
            try:
                with open(send_path, "rb") as f:
                    while not self._closed.is_set():
                        chunk = f.read(CHUNK_SIZE)
                        if not chunk:
                            break
                        if not write_frame(self.sock, OP_FILEDATA, chunk):
                            log.warning("发送 %s 时连接断开", name)
                            return
                        sent += len(chunk)
            except OSError as e:
                log.warning("读取/发送文件失败 %s: %s", send_path, e)
                self._send_control_direct(
                    {"type": "download_error", "filename": name, "error": "read_failed"}
                )
                return

            if sent != size:
                log.warning("发送 %s 不完整：%d/%d", name, sent, size)
                return
            self._send_control_direct(
                {"type": "download_done", "id": tid, "filename": name, "size": size}
            )
            log.info("已发送文件到手机 %s: %s（%d 字节）", self.addr[0], name, size)
        finally:
            if cleanup_dir:
                shutil.rmtree(cleanup_dir, ignore_errors=True)

    # ---- 接收控制消息 ----
    def _handle_control(self, body: bytes) -> bool:
        try:
            msg = json.loads(body.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            log.warning("收到无法解析的控制消息: %r", body[:80])
            return True
        if not isinstance(msg, dict):
            return True

        mtype = msg.get("type")
        if mtype == "hello":
            self.hello = msg
            feats = msg.get("features")
            self.features = set(feats) if isinstance(feats, list) else set()
            self.enqueue_control(
                {
                    "type": "ok",
                    "server": "linux-phone-sync",
                    "version": PROTOCOL_VERSION,
                }
            )
            log.info(
                "握手: %s（%s），特性=%s",
                msg.get("device") or self.addr[0],
                self.addr[0],
                ",".join(sorted(self.features)) or "未声明",
            )
            return True

        if mtype == "clipboard":
            text = msg.get("text")
            if isinstance(text, str):
                self.server.on_remote_clipboard(self, text)
            return True

        if mtype == "upload_start":
            self._begin_upload(msg)
            return True

        if mtype == "upload_done":
            self._finish_upload(msg)
            return True

        if mtype in ("download_ack", "download_result"):
            self._on_download_ack(msg)
            return True

        if mtype == "ping":
            self.enqueue_control({"type": "pong"})
            return True

        if mtype == "error":
            log.warning("手机报告错误: %s", msg.get("message") or msg)
            return True

        log.debug("忽略的控制消息: %s", msg)
        return True

    # ---- 手机 -> 主机 文件 ----
    def _begin_upload(self, msg: dict):
        with self._upload_lock:
            if self._upload is not None:
                log.warning("上一个上传尚未结束，丢弃旧连接的上传状态")
                self._upload.abort()
                self._upload = None
            try:
                self._upload = IncomingUpload(
                    self.server, msg.get("filename") or "download", msg.get("size")
                )
            except OSError as e:
                log.warning("无法创建上传文件: %s", e)
                self.enqueue_control({"type": "upload_ack", "ok": False, "error": "open_failed"})
                return
            up = self._upload
        self.enqueue_control(
            {
                "type": "upload_ack",
                "ok": True,
                "path": up.final_path,
                "filename": up.final_name,
            }
        )

    def _handle_filedata(self, body: bytes):
        with self._upload_lock:
            up = self._upload
        if up is None:
            log.warning("收到 FILEDATA 但无正在进行的上传，丢弃 %d 字节", len(body))
            return
        try:
            up.write(body)
        except OSError as e:
            log.warning("写上传文件失败: %s", e)
            with self._upload_lock:
                if self._upload is up:
                    self._upload = None
            up.abort()
            self.enqueue_control({"type": "upload_result", "ok": False, "error": "write_failed"})

    def _finish_upload(self, msg: dict):
        with self._upload_lock:
            up, self._upload = self._upload, None
        if up is None:
            return
        try:
            path = up.finish()
        except (OSError, IOError) as e:
            log.warning("上传完成但保存失败: %s", e)
            self.enqueue_control({"type": "upload_result", "ok": False, "error": str(e)})
            return
        if self.server.auto_open:
            self.server._open_file(path)
        self.enqueue_control(
            {"type": "upload_result", "ok": True, "path": path, "filename": os.path.basename(path)}
        )
        self.server.notify("已收到手机文件", os.path.basename(path))

    def _on_download_ack(self, msg: dict):
        tid = msg.get("id")
        with self._ack_lock:
            entry = self._pending_acks.get(tid)
        if entry:
            ev, result = entry
            result.update(msg)
            ev.set()
            return
        if msg.get("type") == "download_result":
            if msg.get("ok"):
                log.info("手机确认收到文件: %s", msg.get("path") or msg.get("filename") or "")
            else:
                log.warning("手机保存文件失败: %s", msg.get("error") or msg)


def zip_directory(path: str):
    """把文件夹打包成临时 zip（保留顶层文件夹名），返回 (zip_path, tmp_dir)。"""
    base = os.path.basename(os.path.normpath(path)) or "folder"
    base = safe_name(base, "folder")
    tmpdir = tempfile.mkdtemp(prefix="lp-sync-zip-")
    zip_path = os.path.join(tmpdir, base + ".zip")
    parent = os.path.dirname(os.path.abspath(path))
    try:
        with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED, allowZip64=True) as zf:
            for root, _dirs, files in os.walk(path):
                for fname in files:
                    full = os.path.join(root, fname)
                    if os.path.islink(full):
                        log.debug("打包时跳过符号链接: %s", full)
                        continue
                    rel = os.path.relpath(full, parent)
                    try:
                        zf.write(full, rel)
                    except OSError as e:
                        log.warning("打包跳过无法读取的文件 %s: %s", full, e)
    except (OSError, zipfile.BadZipFile) as e:
        log.warning("打包文件夹失败 %s: %s", path, e)
        shutil.rmtree(tmpdir, ignore_errors=True)
        return None, None
    log.info("文件夹已打包: %s -> %s", path, zip_path)
    return zip_path, tmpdir


# ----------------------------- 本机控制口 ----------------------------------
class LocalControlServer(threading.Thread):
    """Unix domain socket 控制口，供右键菜单脚本调用。"""

    def __init__(self, path: str, handler):
        super().__init__(daemon=True)
        self.path = path
        self.handler = handler
        self._sock = None
        self._running = False
        self._stop = threading.Event()

    def start_server(self):
        parent = os.path.dirname(self.path)
        if parent:
            created = not os.path.isdir(parent)
            os.makedirs(parent, mode=0o700, exist_ok=True)
            # 只收紧我们自己创建的目录（或专用的 linux-phone-sync 目录），
            # 绝不能把 /tmp 这种共享目录 chmod 成 0700。
            if created or os.path.basename(parent) == "linux-phone-sync":
                try:
                    os.chmod(parent, 0o700)
                except OSError:
                    pass
        if os.path.exists(self.path):
            # 如果已有守护进程在监听，直接报错；否则清掉陈旧 socket。
            probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            probe.settimeout(0.2)
            try:
                probe.connect(self.path)
                probe.close()
                raise RuntimeError(f"控制口已被占用（守护进程可能已在运行）: {self.path}")
            except (ConnectionRefusedError, FileNotFoundError, socket.timeout, OSError):
                pass
            finally:
                try:
                    probe.close()
                except OSError:
                    pass
            try:
                os.unlink(self.path)
            except FileNotFoundError:
                pass

        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.bind(self.path)
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass
        s.listen(8)
        s.settimeout(0.5)
        self._sock = s
        self._running = True
        log.info("本机控制口: %s", self.path)
        self.start()

    def run(self):
        while self._running and not self._stop.is_set():
            try:
                conn, _ = self._sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle, args=(conn,), daemon=True).start()

    def _handle(self, conn):
        try:
            conn.settimeout(5.0)
            buf = bytearray()
            while b"\n" not in buf and len(buf) < MAX_LOCAL_REQUEST_BYTES:
                chunk = conn.recv(4096)
                if not chunk:
                    break
                buf += chunk
            if not buf:
                return
            line = bytes(buf).split(b"\n", 1)[0]
            try:
                req = json.loads(line.decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                resp = {"ok": False, "error": "bad_request"}
            else:
                try:
                    resp = self.handler(req)
                except Exception as e:
                    log.exception("处理本机控制请求失败")
                    resp = {"ok": False, "error": "internal", "message": str(e)}
            conn.sendall((json.dumps(resp, ensure_ascii=False) + "\n").encode("utf-8"))
        except OSError as e:
            log.debug("控制口连接失败: %s", e)
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def stop(self):
        self._stop.set()
        self._running = False
        if self._sock:
            try:
                self._sock.close()
            except OSError:
                pass
        try:
            os.unlink(self.path)
        except OSError:
            pass


# ----------------------------- 服务器 --------------------------------------
class SyncServer:
    def __init__(
        self,
        host: str,
        port: int,
        download_dir: str,
        poll_interval: float = DEFAULT_POLL_INTERVAL,
        control_socket: str = None,
        notify: bool = True,
        notify_fn=None,
        clipboard_tools=None,
        auto_open: bool = True,
    ):
        self.host = host
        self.port = port
        # 空值表示「用户自己的下载目录」，由 default_download_dir() 在运行时决定，
        # 这样中文系统的 ~/下载、英文系统的 ~/Downloads 都能自动适配。
        self.download_dir = os.path.abspath(
            os.path.expanduser(download_dir or default_download_dir())
        )
        self.poll_interval = poll_interval
        self.control_socket = control_socket or default_control_socket()
        self.notify_enabled = notify
        self._notify_fn = notify_fn or notify_desktop
        # 手机文件接收完成后是否自动用桌面默认程序打开（由配置/命令行开关控制）
        self.auto_open = auto_open

        self.clients = set()
        self._clients_lock = threading.Lock()
        self.names = NameReserver()

        tools = clipboard_tools or ClipboardTools()
        self.clipboard = ClipboardReader(poll_interval, tools)
        self.clipboard_writer = ClipboardWriter(tools)

        self._stop = threading.Event()
        self._tcp_sock = None
        self._local = None
        self._threads = []
        self._started = False
        self._remote_digest = None
        self._remote_lock = threading.Lock()

    # ---- 生命周期 ----
    def start(self):
        if self._started:
            return
        os.makedirs(self.download_dir, exist_ok=True)
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.port))
        srv.listen(16)
        srv.settimeout(0.5)
        self._tcp_sock = srv

        # 先读一次当前剪贴板，避免刚启动就把旧内容推给刚连上的手机
        try:
            self.clipboard.get_new()
        except Exception:
            log.debug("预读剪贴板失败", exc_info=True)

        self._started = True
        self._threads = [
            threading.Thread(target=self._accept_loop, daemon=True),
            threading.Thread(target=self.clipboard_loop, daemon=True),
        ]
        for t in self._threads:
            t.start()

        try:
            self._local = LocalControlServer(self.control_socket, self.handle_local_request)
            self._local.start_server()
        except Exception:
            self.shutdown()
            raise

        log.info(
            "监听 %s:%d，文件保存目录: %s，剪贴板读取=%s 写入=%s",
            self.host,
            self.port,
            self.download_dir,
            "可用" if self.clipboard.available else "不可用",
            "可用" if self.clipboard_writer.available else "不可用",
        )

    def serve_forever(self):
        self.start()
        self._stop.wait()

    def shutdown(self):
        if not self._started:
            return
        self._started = False
        self._stop.set()
        log.info("正在关闭...")
        if self._tcp_sock:
            try:
                self._tcp_sock.close()
            except OSError:
                pass
        with self._clients_lock:
            clients = list(self.clients)
        for c in clients:
            c.close()
        with self._clients_lock:
            self.clients.clear()
        if self._local:
            self._local.stop()
        for t in self._threads:
            t.join(timeout=2)
        self._threads = []
        log.info("已关闭")

    # ---- 客户端管理 ----
    def client_count(self) -> int:
        with self._clients_lock:
            return len(self.clients)

    def remove_client(self, conn):
        with self._clients_lock:
            self.clients.discard(conn)

    def _accept_loop(self):
        while not self._stop.is_set():
            try:
                sock, addr = self._tcp_sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            except OSError:
                pass
            conn = ClientConnection(sock, addr, self)
            with self._clients_lock:
                self.clients.add(conn)
                count = len(self.clients)
            conn.start()
            log.info("新设备连接，当前在线 %d 台", count)

    # ---- 剪贴板：主机 -> 手机 ----
    def clipboard_loop(self):
        while not self._stop.is_set():
            text = None
            try:
                text = self.clipboard.get_new()
            except Exception:
                log.exception("读取剪贴板异常")
            if text:
                if len(text.encode("utf-8", "replace")) > MAX_CLIPBOARD_BYTES:
                    log.warning("主机剪贴板内容过大，跳过推送")
                else:
                    n = self.broadcast_control(
                        {"type": "clipboard", "text": text, "source": "host"}
                    )
                    if n:
                        log.info("主机剪贴板 -> 手机（%d 台，%d 字符）", n, len(text))
            self._stop.wait(self.poll_interval)

    # ---- 剪贴板：手机 -> 主机 ----
    def on_remote_clipboard(self, conn, text: str):
        if not text:
            return
        if len(text.encode("utf-8", "replace")) > MAX_CLIPBOARD_BYTES:
            log.warning("手机剪贴板内容过大，已忽略")
            return
        digest = sha256_text(text)
        write_ok = True
        with self._remote_lock:
            if digest == self._remote_digest:
                log.debug("重复的手机剪贴板内容，忽略")
                return
            self._remote_digest = digest
            if self.clipboard.is_current(text):
                log.debug("手机剪贴板与主机一致，不重复写入")
            else:
                write_ok = self.clipboard_writer.write_text(text)
                if write_ok:
                    self.clipboard.mark_seen(text)
                    log.info("手机剪贴板 -> 主机（%d 字符）", len(text))
                else:
                    # 具体原因（工具缺失 / 连不上显示服务器 / 已自动刷新会话）由
                    # ClipboardTools 负责记录，这里不再重复输出容易误导的猜测。
                    log.debug("写入主机剪贴板未成功，详见剪贴板工具的告警")
        if not write_ok and self.clipboard_writer.take_failure_notice():
            self.notify(
                "剪贴板同步失败",
                "无法写入主机剪贴板，请查看主机日志（journalctl --user -u linux-phone-sync）",
                urgency="normal",
            )
        # 同步给其它手机（不回发给来源设备）
        self.broadcast_control(
            {"type": "clipboard", "text": text, "source": "phone"}, exclude=conn
        )

    # ---- 广播 ----
    def broadcast_control(self, msg: dict, exclude=None) -> int:
        with self._clients_lock:
            clients = list(self.clients)
        sent = 0
        for c in clients:
            if c is exclude:
                continue
            if c.enqueue_control(msg):
                sent += 1
        return sent

    # ---- 本机控制口命令 ----
    def handle_local_request(self, req: dict) -> dict:
        if not isinstance(req, dict):
            return {"ok": False, "error": "bad_request"}
        cmd = req.get("cmd")
        if cmd == "status":
            with self._clients_lock:
                clients = [
                    {"addr": f"{c.addr[0]}:{c.addr[1]}", "device": c.hello.get("device")}
                    for c in self.clients
                ]
            return {
                "ok": True,
                "version": PROTOCOL_VERSION,
                "clients": clients,
                "clipboard_read": self.clipboard.available,
                "clipboard_write": self.clipboard_writer.available,
                "download_dir": self.download_dir,
                "control_socket": self.control_socket,
                "auto_open": self.auto_open,
            }
        if cmd == "ping":
            return {"ok": True}
        if cmd == "send_file":
            paths = req.get("paths")
            if not isinstance(paths, list) or not paths:
                return {"ok": False, "error": "no_paths"}
            return self.send_files(paths)
        return {"ok": False, "error": "unknown_command", "cmd": cmd}

    def send_files(self, paths) -> dict:
        with self._clients_lock:
            clients = list(self.clients)
        if not clients:
            return {
                "ok": False,
                "error": "no_device",
                "message": "手机未连接：请先在手机上打开 App 并连接主机",
            }
        valid = []
        invalid = []
        for raw in paths:
            if not isinstance(raw, str):
                invalid.append(str(raw))
                continue
            p = os.path.abspath(os.path.expanduser(raw))
            if os.path.exists(p):
                valid.append(p)
            else:
                invalid.append(raw)
        if not valid:
            return {"ok": False, "error": "not_found", "invalid": invalid}
        queued = 0
        for c in clients:
            for p in valid:
                if c.enqueue_file(p):
                    queued += 1
        log.info(
            "本机发送请求: %d 个文件 -> %d 台设备（排队 %d 个传输）",
            len(valid),
            len(clients),
            queued,
        )
        return {
            "ok": True,
            "queued": queued,
            "files": len(valid),
            "devices": len(clients),
            "invalid": invalid,
        }

    # ---- 通知 ----
    def notify(self, title: str, body: str, urgency: str = "normal") -> None:
        if not self.notify_enabled:
            return
        try:
            self._notify_fn(title, body, urgency)
        except TypeError:
            try:
                self._notify_fn(title, body)
            except Exception:
                pass
        except Exception:
            pass

    # ---- 接收后自动打开 ----
    @staticmethod
    def _find_open_command():
        """在 PATH 中查找桌面「打开文件」命令，返回 (可执行名, 是否需带 open 子命令)。"""
        candidates = [
            ("xdg-open", False),
            ("gio", True),
            ("kde-open5", False),
            ("kde-open6", False),
        ]
        for name, needs_open in candidates:
            if _which(name):
                return (name, needs_open)
        return None

    @staticmethod
    def _session_env(base_env: dict) -> dict:
        """给「打开文件」子进程补齐会话显示/总线环境。

        服务若在图形登录前启动，os.environ 里可能缺 DISPLAY/WAYLAND_DISPLAY/XAUTHORITY；
        这里参照 prepare_session_environment() 的探测方式再补一次，避免 xdg-open 因缺少
        这些变量而静默失败（图片打不开且看不出原因）。
        """
        env = dict(base_env)
        uid = os.getuid()
        runtime = env.get("XDG_RUNTIME_DIR") or f"/run/user/{uid}"

        if not env.get("DBUS_SESSION_BUS_ADDRESS"):
            bus = os.path.join(runtime, "bus")
            if os.path.isfile(bus):
                env["DBUS_SESSION_BUS_ADDRESS"] = f"unix:path={bus}"

        if not env.get("WAYLAND_DISPLAY") and os.path.exists(
            os.path.join(runtime, "wayland0")
        ):
            env["WAYLAND_DISPLAY"] = "wayland0"

        display = env.get("DISPLAY")
        if not display:
            for num in range(0, 3):
                if os.path.exists(os.path.join("/tmp/.X11-unix", f"X{num}")):
                    display = f":{num}"
                    break
        if display:
            env["DISPLAY"] = display
            if not env.get("XAUTHORITY"):
                candidates = []
                gdm_xauth = os.path.join(runtime, "gdm", "Xauthority")
                if os.path.exists(gdm_xauth):
                    candidates.append(gdm_xauth)
                candidates += sorted(glob.glob(f"{runtime}/*/Xauthority"))
                candidates += sorted(glob.glob(f"{runtime}/*Xauthority*"))
                for cand in candidates:
                    if os.path.exists(cand):
                        env["XAUTHORITY"] = cand
                        break
        return env

    def _open_file(self, path: str) -> None:
        """用桌面默认程序打开文件（xdg-open 等）。只后台启动，失败不影响传输。

        会捕获子进程 stderr 并记入日志：若仍打不开，可从日志看到 xdg-open 的真实报错
        （例如「No protocol specified」这类显示环境缺失/鉴权失败的提示）。
        """
        found = self._find_open_command()
        if not found:
            log.warning("未找到文件打开命令（如 xdg-open），跳过自动打开: %s", path)
            return
        name, needs_open = found
        cmd = [name, "open", path] if needs_open else [name, path]

        # os.environ 已含当前会话显示变量；此处再兜底补一次，覆盖「服务在登录前启动」场景。
        env = self._session_env(os.environ)

        err_path = None
        try:
            fd, err_path = tempfile.mkstemp(prefix=".lp-open-", suffix=".log")
            os.close(fd)
            # start_new_session 让子进程脱离守护进程会话；stderr 写临时文件以便排查。
            with open(err_path, "w", encoding="utf-8", errors="replace") as err_fh:
                proc = subprocess.Popen(
                    cmd,
                    stdout=subprocess.DEVNULL,
                    stderr=err_fh,
                    env=env,
                    start_new_session=True,
                )
            # xdg-open 通常很快返回；最多等数秒拿到退出码与报错，避免静默失败。
            rc = proc.wait(timeout=5)
            if rc != 0 and err_path and os.path.isfile(err_path):
                try:
                    with open(err_path, "r", encoding="utf-8", errors="replace") as ef:
                        detail = ef.read().strip()
                except OSError:
                    detail = ""
                log.warning(
                    "自动打开文件返回码=%s: %s%s", rc, path,
                    f"（{detail}）" if detail else "",
                )
            else:
                log.info("已用默认程序打开文件: %s", path)
        except (OSError, subprocess.SubprocessError) as e:
            log.warning("自动打开文件异常: %s (%s)", path, e)
        finally:
            if err_path and os.path.isfile(err_path):
                try:
                    os.unlink(err_path)
                except OSError:
                    pass


def default_control_socket() -> str:
    env = os.environ.get("LP_SYNC_CONTROL_SOCKET")
    if env:
        return os.path.abspath(os.path.expanduser(env))
    # 与 send_to_phone.py 保持一致：优先持久化的 XDG_DATA_HOME（~/.local/share）。
    # /run 会被 systemd-tmpfiles 周期性清理而可能丢失 socket，导致客户端找不到控制口。
    data = os.environ.get("XDG_DATA_HOME") or os.path.join(os.path.expanduser("~"), ".local", "share")
    return os.path.join(data, "linux-phone-sync", "control.sock")


# ----------------------------- 日志 ---------------------------------------
def setup_logging(log_file: str, verbose: bool) -> None:
    fmt = "%(asctime)s %(levelname)-7s %(message)s"
    handlers = [logging.StreamHandler(sys.stdout)]
    if log_file:
        try:
            os.makedirs(os.path.dirname(os.path.abspath(log_file)), exist_ok=True)
        except OSError:
            pass
        handlers.append(logging.FileHandler(log_file, encoding="utf-8"))
    logging.basicConfig(
        level=logging.DEBUG if verbose else logging.INFO,
        format=fmt,
        handlers=handlers,
        force=True,
    )
    logging.getLogger().propagate = False


# ----------------------------- 入口 ---------------------------------------
def main():
    default_download = default_download_dir()
    ap = argparse.ArgumentParser(description="Linux Phone Sync 主机端守护进程")
    ap.add_argument("--host", default=None,
                    help=f"监听地址（默认 {DEFAULT_HOST}）")
    ap.add_argument("--port", type=int, default=None,
                    help=f"监听端口（默认 {DEFAULT_PORT}）")
    ap.add_argument("--download-dir", default=None,
                    help=f"手机上传文件保存目录（默认用户下载目录 {default_download}）")
    ap.add_argument("--poll-interval", type=float, default=None,
                    help=f"剪贴板轮询间隔秒（默认 {DEFAULT_POLL_INTERVAL}）")
    ap.add_argument("--control-socket", default=None,
                    help="本机 Unix socket 控制口路径")
    ap.add_argument("--config", help="从 JSON 配置文件加载（命令行优先，其次配置，最后环境变量）")
    ap.add_argument("--log-file", default=None)
    ap.add_argument("--no-notify", action="store_true", help="禁用桌面通知")
    ap.add_argument("--no-auto-open", action="store_true",
                    help="手机文件接收完成后不自动打开（默认会自动打开）")
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args()

    cfg = {}
    if args.config:
        with open(os.path.expanduser(args.config), encoding="utf-8") as f:
            cfg = json.load(f)
        if not isinstance(cfg, dict):
            raise SystemExit("配置文件必须是 JSON 对象")

    def pick(cli_value, cfg_key, env_key, default):
        if cli_value is not None:
            return cli_value
        if cfg.get(cfg_key) not in (None, ""):
            return cfg[cfg_key]
        env_value = os.environ.get(env_key)
        if env_value not in (None, ""):
            return env_value
        return default

    host = pick(args.host, "host", "LP_SYNC_HOST", DEFAULT_HOST)
    port = int(pick(args.port, "port", "LP_SYNC_PORT", DEFAULT_PORT))
    download_dir = pick(
        args.download_dir, "download_dir", "LP_SYNC_DOWNLOAD_DIR", default_download
    )
    poll_interval = float(
        pick(args.poll_interval, "poll_interval", "LP_SYNC_POLL_INTERVAL",
             DEFAULT_POLL_INTERVAL)
    )
    control_socket = pick(
        args.control_socket, "control_socket", "LP_SYNC_CONTROL_SOCKET", None
    ) or default_control_socket()
    log_file = pick(args.log_file, "log_file", "LP_SYNC_LOG_FILE", None)
    notify_enabled = bool(cfg.get("notify", True)) and not args.no_notify
    auto_open = bool(cfg.get("open_after_receive", True)) and not args.no_auto_open

    if not download_dir:
        download_dir = default_download
    download_dir = os.path.abspath(os.path.expanduser(str(download_dir)))
    control_socket = os.path.abspath(os.path.expanduser(str(control_socket)))

    setup_logging(log_file, args.verbose)
    prepare_session_environment()

    log.info("Linux Phone Sync host daemon v%d", PROTOCOL_VERSION)
    server = SyncServer(
        host=host,
        port=port,
        download_dir=download_dir,
        poll_interval=poll_interval,
        control_socket=control_socket,
        notify=notify_enabled,
        auto_open=auto_open,
    )

    stop = threading.Event()

    def _stop(signum, _frame):
        log.info("收到信号 %s，正在关闭...", signum)
        stop.set()

    signal.signal(signal.SIGINT, _stop)
    signal.signal(signal.SIGTERM, _stop)

    try:
        server.start()
    except OSError as e:
        log.error("启动失败: %s", e)
        return 1
    except RuntimeError as e:
        log.error("启动失败: %s", e)
        return 1

    try:
        while not stop.wait(1.0):
            pass
    except KeyboardInterrupt:
        pass
    finally:
        server.shutdown()
    return 0


if __name__ == "__main__":
    sys.exit(main())
