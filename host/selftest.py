#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
守护进程自测（不依赖真实手机、不依赖 xclip/wl-clipboard）。

覆盖：
  * 帧协议握手
  * 主机 -> 手机 剪贴板推送
  * 手机 -> 主机 剪贴板写入 + 回环抑制
  * 手机 -> 主机 文件上传（含重名自动改名、连接不断开）
  * 主机 -> 手机 文件发送（经本机 Unix socket + send_to_phone.py 同款请求）
  * 文件夹自动打包为 zip
  * 手机未连接时的错误返回

用法: cd host && python3 selftest.py
"""

import importlib.util
import json
import os
import socket
import sys
import tempfile
import threading
import time
import zipfile

_HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, _HERE)


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(name, os.path.join(_HERE, filename))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


daemon = _load("daemon", "daemon.py")
helper = _load("send_to_phone", "send_to_phone.py")


class FakeClipboardTools:
    """把剪贴板换成内存变量，避免测试环境依赖图形会话。"""

    def __init__(self):
        self.session = "fake"
        self.read_cmd = ["fake-read"]
        self.write_cmd = ["fake-write"]
        self.text = ""
        self.writes = []

    def read_text(self):
        return self.text

    def write_text(self, text):
        self.writes.append(text)
        self.text = text
        return True


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def send_control(sock, msg):
    daemon.send_control(sock, msg)


def recv_frame(sock, timeout=5.0):
    sock.settimeout(timeout)
    return daemon.read_frame(sock)


def recv_control_until(sock, wanted, timeout=6.0, ignore_clipboard=False):
    """读取控制帧，直到某个 type；返回 (msg, 收集到的其他消息)。"""
    deadline = time.time() + timeout
    seen = []
    while time.time() < deadline:
        try:
            parsed = recv_frame(sock, timeout=max(0.1, deadline - time.time()))
        except socket.timeout:
            break
        if parsed is None:
            break
        op, body = parsed
        if op != daemon.OP_CONTROL:
            continue
        try:
            msg = json.loads(body.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            continue
        if msg.get("type") == wanted:
            return msg, seen
        if ignore_clipboard and msg.get("type") == "clipboard":
            continue
        seen.append(msg)
    return None, seen


def recv_file(sock, timeout=15.0):
    """接收一次 主机->手机 文件传输；返回 (filename, bytes)。"""
    deadline = time.time() + timeout
    tid = None
    name = None
    data = bytearray()
    while time.time() < deadline:
        parsed = recv_frame(sock, timeout=max(0.1, deadline - time.time()))
        if parsed is None:
            break
        op, body = parsed
        if op == daemon.OP_FILEDATA:
            data += body
            continue
        if op != daemon.OP_CONTROL:
            continue
        msg = json.loads(body.decode("utf-8"))
        mtype = msg.get("type")
        if mtype == "download_start":
            tid = msg["id"]
            name = msg["filename"]
            send_control(
                sock, {"type": "download_ack", "id": tid, "ok": True, "path": name}
            )
        elif mtype == "download_done":
            send_control(
                sock, {"type": "download_result", "id": msg.get("id"), "ok": True,
                       "path": name}
            )
            return name, bytes(data)
        elif mtype == "download_error":
            raise AssertionError(f"host reported download_error: {msg}")
    raise AssertionError("等待 主机->手机 文件超时")


def upload_bytes(sock, filename, payload):
    send_control(sock, {"type": "upload_start", "filename": filename, "size": len(payload)})
    ack, _ = recv_control_until(sock, "upload_ack")
    assert ack is not None, "没有收到 upload_ack"
    assert ack.get("ok") is True, f"upload_ack 失败: {ack}"
    for i in range(0, len(payload), daemon.CHUNK_SIZE):
        daemon.write_frame(sock, daemon.OP_FILEDATA, payload[i:i + daemon.CHUNK_SIZE])
    send_control(sock, {"type": "upload_done", "filename": filename})
    done, _ = recv_control_until(sock, "upload_result")
    assert done is not None and done.get("ok") is True, f"upload_result 失败: {done}"
    return ack, done


def main():
    results = []

    def check(name, cond, detail=""):
        results.append((name, bool(cond)))
        print(f"[{'OK' if cond else 'FAIL'}] {name}" + (f"  ({detail})" if detail and not cond else ""))

    tmp = tempfile.mkdtemp(prefix="lp-sync-test-")
    port = free_port()
    control_socket = os.path.join(tmp, "control.sock")
    os.environ["LP_SYNC_CONTROL_SOCKET"] = control_socket
    tools = FakeClipboardTools()
    server = daemon.SyncServer(
        "127.0.0.1",
        port,
        tmp,
        poll_interval=0.05,
        control_socket=control_socket,
        notify=False,
        clipboard_tools=tools,
    )
    server.start()
    time.sleep(0.2)

    client = None
    try:
        # ---------------- 0. 文件名安全 ----------------
        check("safe_name 去掉路径穿越", daemon.safe_name("../../etc/passwd") == "passwd")
        check("safe_name 处理反斜杠", daemon.safe_name("..\\..\\x.txt") == "x.txt")
        check("safe_name 空名回退", daemon.safe_name("") == "download")

        # XDG 下载目录解析（不依赖当前桌面环境）
        cfg_home = os.path.join(tmp, "xdg-config")
        os.makedirs(cfg_home, exist_ok=True)
        with open(os.path.join(cfg_home, "user-dirs.dirs"), "w", encoding="utf-8") as f:
            f.write('XDG_DOWNLOAD_DIR="$HOME/下载"\n')
        expected = os.path.join(os.path.expanduser("~"), "下载")
        check("解析 user-dirs.dirs 的下载目录",
              daemon._user_dirs_download(cfg_home) == expected,
              str(daemon._user_dirs_download(cfg_home)))

        # ---------------- 1. 握手 / 连接 ----------------
        client = socket.create_connection(("127.0.0.1", port), timeout=5)
        send_control(client, {"type": "hello", "device": "Selftest Phone",
                              "features": ["clipboard", "file_upload", "file_download"]})
        ok, _ = recv_control_until(client, "ok")
        check("hello -> ok", ok is not None and ok.get("version") == daemon.PROTOCOL_VERSION)

        # ---------------- 2. 主机 -> 手机 剪贴板 ----------------
        tools.text = "host-clip-中文-123"
        clip, _ = recv_control_until(client, "clipboard", timeout=5)
        check("主机剪贴板变化被推送", clip is not None and clip.get("text") == "host-clip-中文-123")

        # ---------------- 3. 手机 -> 主机 剪贴板 + 回环抑制 ----------------
        send_control(client, {"type": "clipboard", "text": "phone-clip-456"})
        time.sleep(0.3)
        check("手机剪贴板写入主机", tools.writes and tools.writes[-1] == "phone-clip-456",
              f"writes={tools.writes}")
        check("写入后主机 reader 已记忆该内容（不反弹）",
              server.clipboard.get_new() is None)
        # 等一小段时间，确认没有把同一内容再推回手机
        echo, _ = recv_control_until(client, "clipboard", timeout=0.8)
        check("手机->主机 不会触发回环推送", echo is None)

        # ---------------- 4. 手机 -> 主机 文件上传 ----------------
        payload = ("linux<->android upload test\n").encode("utf-8") * 200
        ack, done = upload_bytes(client, "hello-from-phone.txt", payload)
        saved = done.get("path")
        check("上传文件已保存", bool(saved) and os.path.isfile(saved), str(saved))
        if saved and os.path.isfile(saved):
            with open(saved, "rb") as f:
                check("上传文件内容一致", f.read() == payload)

        # 上传结束后连接应保持（旧版会直接断开）
        send_control(client, {"type": "ping"})
        pong, _ = recv_control_until(client, "pong")
        check("上传后长连接保持", pong is not None)

        # ---------------- 5. 重名上传自动改名 ----------------
        ack1, _ = upload_bytes(client, "same-name.txt", b"one")
        ack2, _ = upload_bytes(client, "same-name.txt", b"two")
        check("重名文件自动改名为 (1)", ack2.get("filename") == "same-name (1).txt",
              str(ack2))
        check("两次上传内容都在", os.path.isfile(ack1["path"]) and os.path.isfile(ack2["path"]))

        # ---------------- 6. 本机控制口 status ----------------
        status = helper.request({"cmd": "status"}, 3)
        check("控制口 status 可用", status.get("ok") and len(status.get("clients", [])) == 1,
              str(status))

        # ---------------- 7. 主机 -> 手机 文件（走 send_to_phone 请求） ----------------
        src = os.path.join(tmp, "host-file.bin")
        host_payload = os.urandom(200 * 1024)
        with open(src, "wb") as f:
            f.write(host_payload)
        resp = helper.request({"cmd": "send_file", "paths": [src]}, 3)
        check("send_to_phone 请求入队", resp.get("ok") is True and resp.get("queued") == 1,
              str(resp))
        name, data = recv_file(client)
        check("主机->手机 文件名正确", name == "host-file.bin", name)
        check("主机->手机 内容一致", data == host_payload, f"{len(data)} vs {len(host_payload)}")

        # ---------------- 8. 主机 -> 手机 文件夹自动打包 ----------------
        folder = os.path.join(tmp, "my-folder")
        os.makedirs(os.path.join(folder, "sub"), exist_ok=True)
        with open(os.path.join(folder, "a.txt"), "w", encoding="utf-8") as f:
            f.write("alpha")
        with open(os.path.join(folder, "sub", "b.txt"), "w", encoding="utf-8") as f:
            f.write("beta")
        resp = helper.request({"cmd": "send_file", "paths": [folder]}, 3)
        check("文件夹发送请求入队", resp.get("ok") is True, str(resp))
        zname, zdata = recv_file(client, timeout=25)
        check("文件夹以 zip 发送", zname == "my-folder.zip", zname)
        zpath = os.path.join(tmp, "received.zip")
        with open(zpath, "wb") as f:
            f.write(zdata)
        with zipfile.ZipFile(zpath) as zf:
            names = set(zf.namelist())
            check("zip 内有 a.txt", "my-folder/a.txt" in names, str(names))
            check("zip 内有 sub/b.txt", "my-folder/sub/b.txt" in names, str(names))

        # ---------------- 9. 无设备错误 ----------------
        client.close()
        client = None
        time.sleep(0.4)
        resp = helper.request({"cmd": "send_file", "paths": [src]}, 3)
        check("无手机时返回 no_device", resp.get("ok") is False and resp.get("error") == "no_device",
              str(resp))
        status = helper.request({"cmd": "status"}, 3)
        check("断开后在线设备为 0", len(status.get("clients", [])) == 0, str(status))

    except Exception as e:
        import traceback
        traceback.print_exc()
        check(f"测试异常: {e}", False)
    finally:
        if client is not None:
            try:
                client.close()
            except OSError:
                pass
        server.shutdown()
        import shutil
        shutil.rmtree(tmp, ignore_errors=True)

    print("\n=== 结果 ===")
    failed = [n for n, c in results if not c]
    print(f"{len(results) - len(failed)}/{len(results)} 通过")
    if failed:
        print("失败:", ", ".join(failed))
        sys.exit(1)
    print("全部通过 ✅")


if __name__ == "__main__":
    main()
