#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
手机 → 电脑剪贴板同步：一条命令，不用 root，也不用装第二个 App。

工作原理
--------
Android 10+ 不允许普通 App 在后台读剪贴板（AOSP ClipboardService.clipboardAccessAllowed），
但系统对 shell（uid 2000）有豁免：com.android.shell 持有 READ_CLIPBOARD_IN_BACKGROUND。
本脚本把读取器 bridge/ClipboardBridge.java 编译成一个小 dex（首次几秒，之后用缓存），
推到手机 /data/local/tmp 后以 shell 身份拉起来：

    adb push lp-sync-bridge.dex /data/local/tmp/
    adb shell 'CLASSPATH=/data/local/tmp/lp-sync-bridge.dex app_process /system/bin \
        --nice-name=lp-sync-bridge com.linux.phonesync.bridge.ClipboardBridge'

（不能用 APK 本身当 classpath：Android 14 上会 ClassNotFoundException → SIGABRT。）

它每 150ms 读一次剪贴板，变化时把内容以 base64 打到 stdout，本脚本解码后写进 Linux 剪贴板。
读取进程运行在手机的系统 shell 身份下，**不建浮窗、不抢焦点、不需要无障碍权限**，
对手机界面零影响；也不需要 root、不需要 Shizuku。

用法
----
    python3 host/enable-clipboard-bridge.py            # 前台运行（Ctrl-C 停止）
    python3 host/enable-clipboard-bridge.py --detach   # 后台运行
    python3 host/enable-clipboard-bridge.py --status   # 看状态
    python3 host/enable-clipboard-bridge.py --watch    # 守护模式：断了自动重连（推荐配 systemd）

手机重启后 adb 授权必然失效，但 `--watch` 守护模式会自动重新发现设备并重启读取器，
所以只要「无线调试」开关还开着（以及手机回到同一网络），你什么都不用做。
手机没插数据线时，脚本会用「无线调试」的 mDNS 广播自动 adb connect。
"""

import argparse
import base64
import os
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
BRIDGE_CLASS = "com.linux.phonesync.bridge.ClipboardBridge"
BRIDGE_SRC = os.path.join(HERE, "bridge", "ClipboardBridge.java")
PROC_NAME = "lp-sync-bridge"
# 读取器编译成一个独立 dex 推到手机（不能直接用 APK 当 classpath：Android 14 会 SIGABRT）
REMOTE_DEX = "/data/local/tmp/lp-sync-bridge.dex"
CACHE_DIR = os.path.join(
    os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), "linux-phone-sync"
)
LOCAL_DEX = os.path.join(CACHE_DIR, "lp-sync-bridge.dex")

# systemd 下 stdout 不是终端，Python 默认块缓冲会让日志「看起来卡住」，这里强制行缓冲
for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(line_buffering=True)
    except Exception:
        pass

RUNTIME_DIR = os.environ.get("XDG_RUNTIME_DIR") or "/tmp"
PID_FILE = os.path.join(RUNTIME_DIR, "linux-phone-sync-adb-clipboard.pid")
LOG_FILE = os.path.join(RUNTIME_DIR, "linux-phone-sync-adb-clipboard.log")

READY_MARK = "LPBRIDGE ready"
CLIP_MARK = "LPCLIP "


# ---------------------------------------------------------------- 基础设施

def find_adb(explicit=None) -> str:
    for path in (
        explicit,
        os.environ.get("ADB"),
        shutil.which("adb"),
        os.path.expanduser("~/Android/Sdk/platform-tools/adb"),
        os.path.expanduser("~/Android/platform-tools/adb"),
        "/usr/lib/android-sdk/platform-tools/adb",
        "/opt/android-sdk/platform-tools/adb",
    ):
        if path and os.path.isfile(path) and os.access(path, os.X_OK):
            return path
    sys.exit("找不到 adb。请安装 android-tools-adb，或用 --adb /path/to/adb 指定。")


def adb_run(adb: str, args, serial="", timeout=30):
    cmd = [adb] + (["-s", serial] if serial else []) + args
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)


def connected_devices(adb: str):
    out = adb_run(adb, ["devices"]).stdout
    devices = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    return devices


def try_mdns_connect(adb: str) -> None:
    """手机没插线时，用无线调试的 mDNS 广播自动 adb connect。"""
    try:
        out = adb_run(adb, ["mdns", "services"], timeout=10).stdout
    except Exception:
        return
    for line in out.splitlines():
        if "_adb-tls-connect._tcp" not in line:
            continue
        addr = line.split()[-1]
        print(f"· 发现无线调试设备 {addr}，正在连接…", flush=True)
        try:
            result = adb_run(adb, ["connect", addr], timeout=15)
            output = (result.stdout + result.stderr).strip()
            if output:
                print(f"  adb: {output}", flush=True)
            if "failed to authenticate" in output or "unauthorized" in output:
                print(
                    "  ⚠ 这台电脑还没和手机配对。请在手机上：开发者选项 → 无线调试 → "
                    "「使用配对码配对设备」，然后在电脑上执行 adb pair <ip>:<配对端口>。",
                    flush=True,
                )
        except Exception as exc:
            print(f"  adb connect 失败：{exc}", flush=True)


QUIET = os.environ.get("LP_SYNC_QUIET") == "1"


def pick_serial(adb: str, serial: str) -> str:
    devices = connected_devices(adb)
    if not devices and QUIET:
        print("· 等待手机出现（插上数据线，或打开无线调试）…", flush=True)
    if not devices:
        try_mdns_connect(adb)
        devices = connected_devices(adb)
    if serial:
        if serial not in devices:
            sys.exit(f"设备 {serial} 不在线（当前：{devices or '空'}）")
        return serial
    if not devices:
        if QUIET:
            # 守护模式：阻塞等待设备出现，一旦插线/重连立刻继续，不用退避轮询
            while not devices:
                try:
                    try_mdns_connect(adb)
                    adb_run(adb, ["wait-for-device"], timeout=120)
                except Exception:
                    pass
                devices = connected_devices(adb)
            print(f"· 手机已出现：{devices}", flush=True)
            return devices[0] if not serial else serial
        sys.exit(
            "没有检测到手机。请任选一种方式：\n"
            "  1. USB 数据线连接，并在手机上打开「开发者选项 → USB 调试」；\n"
            "  2. 手机「无线调试」打开后，先执行 adb connect <ip>:<端口>。"
        )
    if len(devices) > 1:
        sys.exit(f"检测到多台设备：{devices}，请用 -s <serial> 指定。")
    return devices[0]


def find_sdk_path(kind: str):
    """在 Android SDK 里找 d8 / android.jar。"""
    for sdk in (
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        os.path.expanduser("~/Android/Sdk"),
        os.path.expanduser("~/Android/sdk"),
    ):
        if not sdk or not os.path.isdir(sdk):
            continue
        if kind == "d8":
            base = os.path.join(sdk, "build-tools")
            if os.path.isdir(base):
                for version in sorted(os.listdir(base), reverse=True):
                    candidate = os.path.join(base, version, "d8")
                    if os.path.isfile(candidate) and os.access(candidate, os.X_OK):
                        return candidate
        else:
            base = os.path.join(sdk, "platforms")
            if os.path.isdir(base):
                for platform in sorted(os.listdir(base), reverse=True):
                    candidate = os.path.join(base, platform, "android.jar")
                    if os.path.isfile(candidate):
                        return candidate
    return None


def ensure_dex():
    """把 bridge/ClipboardBridge.java 编译成单文件 dex（有缓存，源码变了才重编）。"""
    if (os.path.isfile(LOCAL_DEX) and os.path.isfile(BRIDGE_SRC)
            and os.path.getmtime(LOCAL_DEX) >= os.path.getmtime(BRIDGE_SRC)):
        return LOCAL_DEX

    javac = shutil.which("javac")
    d8 = find_sdk_path("d8")
    android_jar = find_sdk_path("android.jar")
    if not (javac and d8 and android_jar):
        print(
            "✗ 编译手机端读取器需要 javac + Android SDK（build-tools 的 d8、platforms 的 android.jar）。\n"
            f"  当前：javac={javac} d8={d8} android.jar={android_jar}",
            flush=True,
        )
        return None

    work = os.path.join(CACHE_DIR, "build")
    shutil.rmtree(work, ignore_errors=True)
    classes = os.path.join(work, "classes")
    dex_dir = os.path.join(work, "dex")
    os.makedirs(classes, exist_ok=True)
    os.makedirs(dex_dir, exist_ok=True)
    os.makedirs(CACHE_DIR, exist_ok=True)

    print("· 编译手机端读取器…", flush=True)
    result = subprocess.run(
        [javac, "-source", "8", "-target", "8", "-bootclasspath", android_jar,
         "-nowarn", "-d", classes, BRIDGE_SRC],
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        print("✗ javac 失败：" + (result.stderr or result.stdout).strip()[:800], flush=True)
        return None

    class_files = []
    for root, _dirs, files in os.walk(classes):
        class_files += [os.path.join(root, name) for name in files if name.endswith(".class")]
    result = subprocess.run(
        [d8, "--min-api", "26", "--output", dex_dir] + class_files,
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        print("✗ d8 失败：" + (result.stderr or result.stdout).strip()[:800], flush=True)
        return None

    built = os.path.join(dex_dir, "classes.dex")
    if not os.path.isfile(built):
        print("✗ d8 没有产出 dex", flush=True)
        return None
    shutil.copyfile(built, LOCAL_DEX)
    return LOCAL_DEX


# ---------------------------------------------------------------- 剪贴板

class LinuxClipboard:
    """优先复用 daemon.py 里已经踩过坑的剪贴板实现（X11/Wayland 自动探测）。"""

    def __init__(self):
        self._tools = None
        try:
            sys.path.insert(0, HERE)
            import daemon as daemon_module  # noqa: WPS433
            self._tools = daemon_module.ClipboardTools()
            if not self._tools.write_cmd:
                print("⚠ 找不到可用的剪贴板工具（需要 xclip / xsel / wl-copy），只打印不写入。")
                self._tools = None
        except Exception as exc:  # pragma: no cover - 兜底
            print(f"⚠ 无法复用 daemon.py 的剪贴板实现（{exc}），退回直接调用工具。")

    def _fallback_write(self, text: str) -> bool:
        candidates = []
        if os.environ.get("WAYLAND_DISPLAY") and shutil.which("wl-copy"):
            candidates.append(["wl-copy"])
        if shutil.which("xclip"):
            candidates.append(["xclip", "-selection", "clipboard", "-in"])
        if shutil.which("xsel"):
            candidates.append(["xsel", "--clipboard", "--input"])
        for cmd in candidates:
            try:
                subprocess.run(cmd, input=text.encode(), timeout=3,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
                return True
            except Exception:
                continue
        return False

    def write(self, text: str) -> bool:
        if self._tools is not None:
            return self._tools.write_text(text)
        return self._fallback_write(text)


# ---------------------------------------------------------------- 主流程

def remote_command() -> str:
    return f"CLASSPATH={REMOTE_DEX} app_process /system/bin --nice-name={PROC_NAME} {BRIDGE_CLASS}"


def run_stream(adb: str, serial: str, once: bool = False) -> int:
    dex = ensure_dex()
    if dex is None:
        return 1

    clipboard = LinuxClipboard()
    print(f"· 设备: {serial}")
    push = adb_run(adb, ["push", dex, REMOTE_DEX], serial=serial)
    if push.returncode != 0:
        sys.exit("推送读取器失败：" + (push.stdout + push.stderr).strip()[:400])
    print("· 正在以手机的系统 shell 身份启动剪贴板读取器…", flush=True)

    proc = subprocess.Popen(
        [adb, "-s", serial, "shell", remote_command()],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )

    ready = False
    written = 0
    try:
        for raw in proc.stdout:
            line = raw.rstrip("\n")
            if not line:
                continue
            if line.startswith(READY_MARK):
                ready = True
                print("✓ 已就绪：手机复制的内容会立刻写进本机剪贴板。", flush=True)
                print("（手机重启后需要重新运行本脚本；Ctrl-C 停止。）")
                continue
            if line.startswith(CLIP_MARK):
                encoded = line[len(CLIP_MARK):].strip()
                try:
                    text = base64.b64decode(encoded).decode("utf-8", "replace")
                except Exception:
                    continue
                if not text:
                    continue
                preview = text.replace("\n", " ")
                if len(preview) > 40:
                    preview = preview[:40] + "…"
                if clipboard.write(text):
                    written += 1
                    print(f"→ 已同步到本机剪贴板：{preview}", flush=True)
                else:
                    print(f"✗ 写入本机剪贴板失败：{preview}", flush=True)
                if once:
                    return 0
                continue
            # 其它输出（异常堆栈等）原样透出，便于排查
            print(f"[手机] {line}", flush=True)
    except KeyboardInterrupt:
        print("\n已停止。")
        return 0
    finally:
        try:
            proc.terminate()
        except Exception:
            pass

    code = proc.wait()
    if not ready:
        print(
            "✗ 读取器没能启动（退出码 %s）。排查：\n"
            "  1. 手机是否允许 adb shell 启动进程（个别厂商 ROM 会限制）；\n"
            "  2. 读取器依赖 /data/local/tmp 可写，检查 adb shell 权限；\n"
            "  3. 把上面的输出发出来。" % code
        )
    return 1 if not ready else 0


def read_pid():
    try:
        with open(PID_FILE, "r", encoding="utf-8") as handle:
            return int(handle.read().strip())
    except Exception:
        return None


def alive(pid) -> bool:
    if not pid:
        return False
    try:
        os.kill(pid, 0)
        return True
    except Exception:
        return False


def do_status() -> int:
    pid = read_pid()
    if alive(pid):
        print(f"运行中（pid={pid}），日志：{LOG_FILE}")
        return 0
    print("未运行。运行 python3 host/enable-clipboard-bridge.py --detach 可后台启动。")
    return 1


def do_stop(adb: str, serial: str) -> int:
    pid = read_pid()
    if alive(pid):
        try:
            os.kill(pid, 15)
        except Exception:
            pass
    try:
        adb_run(adb, ["shell", f"pkill -f {BRIDGE_CLASS}"], serial=serial, timeout=10)
    except Exception:
        pass
    try:
        os.remove(PID_FILE)
    except Exception:
        pass
    print("已停止。")
    return 0


def do_detach(argv) -> int:
    log = open(LOG_FILE, "ab")
    proc = subprocess.Popen(
        [sys.executable, os.path.abspath(__file__)] + [a for a in argv if a != "--detach"],
        stdout=log, stderr=log, start_new_session=True, cwd=HERE,
    )
    with open(PID_FILE, "w", encoding="utf-8") as handle:
        handle.write(str(proc.pid))
    time.sleep(1.5)
    print(f"已在后台启动（pid={proc.pid}），日志：{LOG_FILE}")
    print("查看状态：python3 host/enable-clipboard-bridge.py --status")
    return 0


def watch_loop(argv) -> int:
    """守护模式：子进程掉了就重新发现设备、重新拉起读取器。

    子进程自己有完整的「找设备 → adb connect → 启读取器 → 流式同步」流程，
    所以每次重启都相当于重新执行一遍一条命令，但不需要人参与。
    """
    base = [a for a in argv if a not in ("--watch", "--detach")]
    backoff = 5
    while True:
        started = time.time()
        print(f"· 启动读取器（{time.strftime('%H:%M:%S')}）…", flush=True)
        try:
            env = dict(os.environ, LP_SYNC_QUIET="1", PYTHONUNBUFFERED="1")
            rc = subprocess.call([sys.executable, os.path.abspath(__file__)] + base,
                                 cwd=HERE, env=env)
        except KeyboardInterrupt:
            print("\n已停止。")
            return 0
        except Exception as exc:
            print(f"· 启动失败：{exc}", flush=True)
            rc = 1
        if rc == 0:
            # 正常退出（用户 Ctrl-C 或 --once），不重连
            return 0
        lived = time.time() - started
        if lived > 60:
            backoff = 5
        print(f"· 连接已断开（运行 {lived:.0f}s），{backoff}s 后重试…", flush=True)
        try:
            time.sleep(backoff)
        except KeyboardInterrupt:
            print("\n已停止。")
            return 0
        backoff = min(backoff * 2, 120)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="手机 → 电脑剪贴板同步（adb/shell 身份读取，无需 root、无需 Shizuku）"
    )
    parser.add_argument("-s", "--serial", default=os.environ.get("ANDROID_SERIAL", ""),
                        help="adb 设备序列号（多设备时必填）")
    parser.add_argument("--adb", default=None, help="adb 可执行文件路径")
    parser.add_argument("--detach", action="store_true", help="后台运行")
    parser.add_argument("--watch", action="store_true",
                        help="守护模式：断线/手机重启后自动重连（适合配 systemd 常驻）")
    parser.add_argument("--once", action="store_true", help="只同步一次就退出（调试用）")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--status", action="store_true", help="查看是否在运行")
    group.add_argument("--stop", action="store_true", help="停止运行")
    args = parser.parse_args()

    if args.status:
        return do_status()

    adb = find_adb(args.adb)

    if args.watch:
        return do_detach(sys.argv[1:]) if args.detach else watch_loop(sys.argv[1:])

    serial = pick_serial(adb, args.serial)

    if args.stop:
        return do_stop(adb, serial)
    if args.detach:
        return do_detach(sys.argv[1:])
    return run_stream(adb, serial, once=args.once)




if __name__ == "__main__":
    sys.exit(main())
