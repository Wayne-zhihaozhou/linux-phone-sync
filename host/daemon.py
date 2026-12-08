#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Linux Phone Sync - 主机端守护进程

功能（仅局域网）：
  1. 监听 TCP 端口，接受安卓手机建立的长连接。
  2. 轮询本机剪贴板变化，把新的文本剪贴板内容推送给所有已连接的手机。
  3. 接收手机上来的文件，保存到指定目录。

协议（与 app 端一致，纯 stdlib，无第三方依赖）：
  帧格式: [uint32 body_length][uint8 op][body...]
    op=1 CONTROL  -> body 是 UTF-8 JSON 控制消息
    op=2 FILEDATA -> body 是文件字节块（分片流式传输）

设计要点：手机主动连主机并维持长连接，主机可随时主动向手机推送剪贴板，
无需手机轮询，也能绕过大部分「手机在 NAT/后台」的被动可达问题。
"""

import argparse
import json
import logging
import os
import signal
import socket
import struct
import subprocess
import sys
import threading
import time

# ----------------------------- 协议常量 -----------------------------------
OP_CONTROL = 1
OP_FILEDATA = 2
FRAME_HEADER_SIZE = 5  # 4 (length) + 1 (op)
CHUNK_SIZE = 64 * 1024

DEFAULT_HOST = "0.0.0.0"
DEFAULT_PORT = 5342
DEFAULT_POLL_INTERVAL = 0.5          # 剪贴板轮询间隔(秒)
DEFAULT_DOWNLOAD_DIR = os.path.expanduser("~/.linux-phone-sync/downloads")


# ----------------------------- 日志 ---------------------------------------
def setup_logging(log_file: str, verbose: bool) -> None:
    fmt = "%(asctime)s %(levelname)-7s %(message)s"
    handlers = [logging.StreamHandler(sys.stdout)]
    if log_file:
        handlers.append(logging.FileHandler(log_file, encoding="utf-8"))
    logging.basicConfig(
        level=logging.DEBUG if verbose else logging.INFO,
        format=fmt,
        handlers=handlers,
        force=True,
    )
    logging.getLogger().propagate = False


log = logging.getLogger("lp-sync")


# ----------------------------- 剪贴板读取 ----------------------------------
class ClipboardReader:
    """
    轮询式剪贴板读取。优先用 xsel/xclip(X11) 或 wl-paste(Wayland)。
    若所需工具缺失，则跳过剪贴板推送(只保留文件传输)，不会崩溃。
    """

    def __init__(self, poll_interval: float):
        self.poll_interval = poll_interval
        self._last_hash = None
        self._available = False
        self._cmd = None
        self._detect()

    def _detect(self) -> None:
        session_type = (os.environ.get("XDG_SESSION_TYPE") or "").lower()
        wayland = bool(os.environ.get("WAYLAND_DISPLAY"))
        x11 = bool(os.environ.get("DISPLAY"))

        if wayland and session_type != "x11":
            self._cmd = ["wl-paste", "--no-wait"]  # --no-wait 让命令立即返回
            self._available = False  # 首次运行再确认
            log.info("检测到 Wayland 会话，计划使用 wl-paste 读取剪贴板")
        elif x11:
            if _which("xsel"):
                self._cmd = ["xsel", "--clipboard", "--output"]
            elif _which("xclip"):
                self._cmd = ["xclip", "--clipboard", "--selection", "clipboard", "-o"]
            else:
                self._cmd = None
            self._available = bool(self._cmd)
            log.info(f"检测到 X11 会话，剪贴板命令={' '.join(self._cmd)}" if self._cmd
                     else "X11 会话但未找到 xsel/xclip，将跳过剪贴板读取")
        else:
            log.warning("未检测到 X11/Wayland 显示环境；剪贴板读取将被禁用")
            self._available = False

    def _read_raw(self):
        if not self._cmd:
            return None
        try:
            p = subprocess.run(
                self._cmd, capture_output=True, timeout=2, check=False
            )
            return p.stdout
        except (subprocess.SubprocessError, OSError) as e:
            log.debug("剪贴板读取失败: %s", e)
            return None

    def get_new(self):
        """返回新增内容文本；没有变化返回 None。仅支持纯文本。"""
        if not self._available or not self._cmd:
            return None
        raw = self._read_raw()
        if raw is None:
            return None
        # 剪贴板可能是图片/二进制：尝试按 UTF-8 解码，失败视为非文本跳过。
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError:
            self._last_hash = hash(raw)
            log.debug("剪贴板为非文本内容(可能为图片)，跳过推送")
            return None
        if "\x00" in text:  # 含空字节，大概率不是纯文本
            self._last_hash = hash(raw)
            return None
        cur = hash(text)
        if cur == self._last_hash:
            return None
        self._last_hash = cur
        return text


def _which(name):
    for p in os.environ.get("PATH", "").split(os.pathsep):
        cand = os.path.join(p, name)
        if os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    return None


# ----------------------------- 帧读写 --------------------------------------
def read_frame(sock):
    """阻塞读取一整帧，返回 (op, body_bytes)。连接关闭返回 None。"""
    header = _recv_exact(sock, FRAME_HEADER_SIZE)
    if header is None or len(header) < FRAME_HEADER_SIZE:
        return None
    (body_len,) = struct.unpack("!I", header[:4])
    op = header[4]
    body = _recv_exact(sock, body_len) if body_len else b""
    if body is None and body_len:
        return None  # 连接中途断开
    return op, body


def _recv_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None if buf else b""
        buf += chunk
    return bytes(buf)


def write_frame(sock, op, body):
    payload = struct.pack("!I", len(body)) + bytes([op]) + body
    try:
        sock.sendall(payload)
        return True
    except OSError as e:
        log.debug("写入帧失败: %s", e)
        return False


def send_control(sock, msg_dict):
    data = json.dumps(msg_dict).encode("utf-8")
    return write_frame(sock, OP_CONTROL, data)


# ----------------------------- 连接处理 ------------------------------------
class ClientConnection(threading.Thread):
    def __init__(self, sock, addr, download_dir, broadcast_fn, registry):
        super().__init__(daemon=True)
        self.sock = sock
        self.addr = addr
        self.download_dir = download_dir
        self._broadcast = broadcast_fn
        self._registry = registry
        self._upload_fd = None

    def run(self):
        host, port = self.addr
        log.info(f"设备已连接: {host}:{port}")
        try:
            while True:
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
            self._close_upload()
            self._registry.discard(self)
            try:
                self.sock.close()
            except OSError:
                pass
            log.info(f"设备已断开: {host}:{port}（当前在线 {len(self._registry)} 台）")

    # ---- 控制消息 ----
    def _handle_control(self, body):
        try:
            msg = json.loads(body.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            log.warning("收到无法解析的控制消息: %r", body[:80])
            return True

        mtype = msg.get("type")
        if mtype == "hello":
            send_control(self.sock, {"type": "ok"})
            return True
        if mtype == "upload_start":
            ok, path = self._begin_upload(msg)
            send_control(self.sock, {"type": "upload_ack", "ok": ok, "path": path})
            return ok
        if mtype == "upload_done":
            return False  # 收到结束标记即关闭本连接
        log.debug("忽略的控制消息: %s", msg)
        return True

    def _begin_upload(self, msg):
        name = (msg.get("filename") or "download").encode("utf-8").decode("latin1")
        name = os.path.basename(name)  # 防路径穿越
        os.makedirs(self.download_dir, exist_ok=True)
        path = os.path.join(self.download_dir, name)
        self._upload_fd = open(path, "wb")
        log.info(f"开始接收文件: {name} (来自 {self.addr[0]}) -> {path}")
        return True, path

    def _handle_filedata(self, body):
        if self._upload_fd is None:
            log.warning("收到 FILEDATA 但无正在进行的上传，丢弃 %d 字节", len(body))
            return
        try:
            self._upload_fd.write(body)
        except OSError as e:
            log.debug("写文件失败: %s", e)

    def _close_upload(self):
        if self._upload_fd is not None:
            try:
                self._upload_fd.close()
            except OSError:
                pass
            self._upload_fd = None


# ----------------------------- 服务器 --------------------------------------
class SyncServer:
    def __init__(self, host, port, download_dir, poll_interval):
        self.host = host
        self.port = port
        self.download_dir = download_dir
        self.clients = set()
        self._lock = threading.Lock()
        self.clipboard = ClipboardReader(poll_interval)
        self.poll_interval = poll_interval
        self._running = False

    def broadcast_clipboard(self, text):
        dead = []
        with self._lock:
            clients = list(self.clients)
        for c in clients:
            if not send_control(c.sock, {"type": "clipboard", "text": text}):
                dead.append(c)
        # 写失败的连接交给各自线程在关闭时清理，这里只做日志
        if dead:
            log.debug("剪贴板推送失败的客户端 %d 个", len(dead))

    def clipboard_loop(self):
        while self._running:
            text = self.clipboard.get_new()
            if text is not None:
                # 过短或纯空白可能只是空剪贴板事件，过滤掉以减少骚扰
                if text.strip() or len(text) > 1:
                    log.debug("剪贴板变化 -> 推送 %d 台设备", len(self.clients))
                    self.broadcast_clipboard(text)
            time.sleep(self.poll_interval)

    def serve_forever(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.port))
        srv.listen(8)
        self._running = True
        log.info(f"监听 {self.host}:{self.port}，文件保存目录: {self.download_dir}")
        if not self.clipboard._available and self.clipboard._cmd is None:
            log.warning("剪贴板读取不可用；当前仅支持文件接收")

        reg = self.clients
        t = threading.Thread(target=self._accept_loop, args=(srv, reg), daemon=True)
        t.start()
        ct = threading.Thread(target=self.clipboard_loop, daemon=True)
        ct.start()
        try:
            while True:
                time.sleep(3600)  # 主线程保持存活
        except KeyboardInterrupt:
            self.shutdown(srv)

    def _accept_loop(self, srv, reg):
        while self._running:
            try:
                sock, addr = srv.accept()
            except OSError:
                break
            conn = ClientConnection(
                sock, addr, self.download_dir, self.broadcast_clipboard, reg
            )
            with self._lock:
                reg.add(conn)
            conn.start()

    def shutdown(self, srv):
        self._running = False
        try:
            srv.close()
        except OSError:
            pass


def main():
    ap = argparse.ArgumentParser(description="Linux Phone Sync 主机端守护进程")
    ap.add_argument("--host", default=os.environ.get("LP_SYNC_HOST", DEFAULT_HOST))
    ap.add_argument("--port", type=int,
                    default=int(os.environ.get("LP_SYNC_PORT", str(DEFAULT_PORT))))
    ap.add_argument("--download-dir",
                    default=os.environ.get(
                        "LP_SYNC_DOWNLOAD_DIR", DEFAULT_DOWNLOAD_DIR))
    ap.add_argument("--poll-interval", type=float,
                    default=float(os.environ.get("LP_SYNC_POLL_INTERVAL",
                                                 str(DEFAULT_POLL_INTERVAL))))
    ap.add_argument("--config", help="从 JSON 配置文件加载（命令行参数优先）")
    ap.add_argument("--log-file", default=os.environ.get("LP_SYNC_LOG_FILE"))
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args()

    if args.config:
        with open(args.config, encoding="utf-8") as f:
            cfg = json.load(f)
        # 仅用配置文件覆盖「命令行未显式给出」的字段：此处简化为直接以配置为准
        args.host = cfg.get("host", args.host)
        args.port = cfg.get("port", args.port)
        args.download_dir = cfg.get("download_dir", args.download_dir)
        args.poll_interval = cfg.get("poll_interval", args.poll_interval)

    # 配置文件里的相对/家目录路径自动展开；空值回退到默认下载目录
    if not args.download_dir:
        args.download_dir = DEFAULT_DOWNLOAD_DIR
    args.download_dir = os.path.expanduser(args.download_dir)

    setup_logging(args.log_file, args.verbose)
    server = SyncServer(args.host, args.port, args.download_dir, args.poll_interval)

    def _stop(signum, _frame):
        log.info("收到信号 %s，正在关闭...", signum)
        server.shutdown  # 引用以防 linter 删除

    signal.signal(signal.SIGINT, _stop)
    signal.signal(signal.SIGTERM, _stop)

    try:
        server.serve_forever()
    except Exception:
        log.exception("守护进程异常退出")
        sys.exit(1)


if __name__ == "__main__":
    main()
