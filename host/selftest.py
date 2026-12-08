#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""守护进程自测：不依赖 xclip/wl-paste，只校验帧协议 + 文件接收 + 剪贴板推送。
用法: python selftest.py（在 host/ 目录下运行）"""
import importlib.util
import json
import os
import socket
import sys
import threading
import tempfile

_HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, _HERE)

spec = importlib.util.spec_from_file_location("daemon", os.path.join(_HERE, "daemon.py"))
daemon = importlib.util.module_from_spec(spec)
spec.loader.exec_module(daemon)


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def send_control(sock, msg):
    daemon.send_control(sock, msg)


def recv_frame_expect(sock, op=None, timeout=3.0):
    sock.settimeout(timeout)
    parsed = daemon.read_frame(sock)
    if parsed is None:
        return None
    got_op, body = parsed
    if op is not None and got_op != op:
        raise AssertionError(f"期望 op={op}, 收到 op={got_op}")
    return (got_op, body)


def main():
    tmp = tempfile.mkdtemp(prefix="lp-sync-test-")
    port = free_port()
    server = daemon.SyncServer("127.0.0.1", port, tmp, poll_interval=0.01)

    results = []

    def check(name, cond):
        results.append((name, cond))
        print(f"[{'OK' if cond else 'FAIL'}] {name}")

    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()
    import time
    time.sleep(0.3)

    # 1) 帧协议往返
    with socket.create_connection(("127.0.0.1", port)) as s:
        send_control(s, {"type": "hello"})
        ack = recv_frame_expect(s, daemon.OP_CONTROL)
        check("hello -> ok 应答", ack is not None and json.loads(ack[1])["type"] == "ok")

        # 2) 文件接收（手机 -> 主机）
        fname = "hello-from-phone.txt"
        payload = ("linux<->android file transfer test\n").encode("utf-8") * 100
        send_control(s, {"type": "upload_start", "filename": fname, "size": len(payload)})
        ack2 = recv_frame_expect(s, daemon.OP_CONTROL)
        check("upload_ack 应答", ack2 is not None and json.loads(ack2[1]).get("ok") is True)
        for i in range(0, len(payload), daemon.CHUNK_SIZE):
            daemon.write_frame(s, daemon.OP_FILEDATA, payload[i:i + daemon.CHUNK_SIZE])
        send_control(s, {"type": "upload_done", "filename": fname})
        time.sleep(0.3)
        saved = os.path.join(tmp, fname)
        check("文件已保存到下载目录", os.path.isfile(saved))
        if os.path.isfile(saved):
            with open(saved, "rb") as f:
                check("文件大小/内容一致", f.read() == payload)

    # 3) 剪贴板推送（主机 -> 手机）：用确定性 mock 读取器模拟「剪贴板变化」，
    #    让 clipboard_loop 第一次 get_new() 返回新内容并触发广播。
    reader = daemon.ClipboardReader(0.01)
    reader._available = True
    state = {"n": 0}

    def fake_get():
        if state["n"] == 0:
            state["n"] += 1
            return "clip-hello-123"
        return None

    reader.get_new = fake_get
    server.clipboard = reader

    with socket.create_connection(("127.0.0.1", port)) as s:
        s.settimeout(3.0)
        text = None
        for _ in range(100):
            got = daemon.read_frame(s)
            if got is None:
                break
            op, body = got
            if op == daemon.OP_CONTROL and json.loads(body).get("type") == "clipboard":
                text = json.loads(body)["text"]
                break
        check("剪贴板变化被推送且内容一致", text == "clip-hello-123")

    print("\n=== 结果 ===")
    failed = [n for n, c in results if not c]
    print(f"{len(results) - len(failed)}/{len(results)} 通过")
    if failed:
        print("失败:", ", ".join(failed))
        sys.exit(1)
    print("全部通过 ✅")


if __name__ == "__main__":
    main()
