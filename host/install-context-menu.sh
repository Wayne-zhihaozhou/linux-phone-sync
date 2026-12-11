#!/usr/bin/env bash
# 安装「发送到手机」文件管理器右键菜单（无需 root）。
# 用法:
#   host/install-context-menu.sh [--prefix DIR] [--no-restart]
# 默认 prefix: ~/.local/share/linux-phone-sync

set -euo pipefail

PREFIX="${PREFIX:-$HOME/.local/share/linux-phone-sync}"
RESTART=1

while [ $# -gt 0 ]; do
    case "$1" in
        --prefix)
            PREFIX="$2"; shift 2 ;;
        --prefix=*)
            PREFIX="${1#*=}"; shift ;;
        --no-restart)
            RESTART=0; shift ;;
        -h|--help)
            sed -n '2,7p' "$0"; exit 0 ;;
        *)
            echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

HELPER="$PREFIX/host/send_to_phone.py"
PYTHON="$(command -v python3 || true)"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"

if [ -z "$PYTHON" ]; then
    echo "错误: 找不到 python3" >&2
    exit 1
fi
if [ ! -f "$HELPER" ]; then
    echo "错误: 找不到 $HELPER，请先运行 host/install.sh" >&2
    exit 1
fi

echo "== 安装右键菜单 =="
echo "    helper: $HELPER"

# ---------------------------------------------------------------- Nautilus --
if command -v nautilus >/dev/null 2>&1; then
    EXT_DIR="$DATA_HOME/nautilus-python/extensions"
    SCRIPT_DIR="$DATA_HOME/nautilus/scripts"
    mkdir -p "$EXT_DIR" "$SCRIPT_DIR"

    cat > "$EXT_DIR/linux-phone-sync.py" <<PYEOF
# -*- coding: utf-8 -*-
# Linux Phone Sync - Nautilus 右键「发送到手机」
import os
import subprocess

import gi
gi.require_version("Nautilus", "4.0")
from gi.repository import Nautilus, GObject

SEND_HELPER = "$HELPER"
PYTHON = "$PYTHON"


def _dbg(msg):
    # 只在扩展出错时写日志，便于排查
    try:
        cache = os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache")
        path = os.path.join(cache, "linux-phone-sync", "extension.log")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "a", encoding="utf-8") as f:
            f.write(msg + "\n")
    except Exception:
        pass


class SendToPhoneExtension(GObject.GObject, Nautilus.MenuProvider):
    def _send(self, _menu, files):
        paths = []
        for f in files:
            if f.get_uri_scheme() != "file":
                continue
            try:
                p = f.get_location().get_path()
            except Exception:
                p = None
            if p:
                paths.append(p)
        if not paths:
            return
        try:
            subprocess.Popen(
                [PYTHON, SEND_HELPER] + paths,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
        except Exception as e:
            _dbg("Popen failed: %r" % (e,))

    def get_file_items(self, *args):
        # Nautilus 4.0: args = [files]；3.x: args = [window, files]
        files = args[-1]
        if not files:
            return ()
        if not any(f.get_uri_scheme() == "file" for f in files):
            return ()
        item = Nautilus.MenuItem(
            name="linux-phone-sync::send_to_phone",
            label="发送到手机",
            tip="通过 Linux Phone Sync 发送到手机",
            icon="",
        )
        item.connect("activate", self._send, files)
        return (item,)
PYEOF
    echo "   [Nautilus] 已安装 Python 扩展"

    # 兼容没有 python3-nautilus 的情况：脚本菜单里也能用
    cat > "$SCRIPT_DIR/发送到手机" <<SCRIPTEOF
#!/bin/sh
exec "$PYTHON" "$HELPER" "\$@"
SCRIPTEOF
    chmod +x "$SCRIPT_DIR/发送到手机"
    echo "   [Nautilus] 已安装脚本回退项（右键 → 脚本 → 发送到手机）"

    if ! python3 -c 'import gi; gi.require_version("Nautilus", "4.0")' >/dev/null 2>&1; then
        echo "   提示: 未安装 python3-nautilus，直接右键项不可用。"
        echo "         Ubuntu/Debian: sudo apt install python3-nautilus"
    fi
fi

# ------------------------------------------------------------------- Nemo --
if command -v nemo >/dev/null 2>&1; then
    NEMO_DIR="$DATA_HOME/nemo/actions"
    mkdir -p "$NEMO_DIR"
    cat > "$NEMO_DIR/linux-phone-sync.nemo_action" <<NEMOEOF
[Nemo Action]
Name=发送到手机
Comment=通过 Linux Phone Sync 发送到手机
Exec=$PYTHON "$HELPER" %F
Icon-Name=phone
Selection=notnone
Extensions=any;
NEMOEOF
    echo "   [Nemo] 已安装 Actions 项"
fi

# ------------------------------------------------------------------- Caja --
if command -v caja >/dev/null 2>&1; then
    CAJA_DIR="$HOME/.config/caja/scripts"
    mkdir -p "$CAJA_DIR"
    cat > "$CAJA_DIR/发送到手机" <<SCRIPTEOF
#!/bin/sh
exec "$PYTHON" "$HELPER" "\$@"
SCRIPTEOF
    chmod +x "$CAJA_DIR/发送到手机"
    echo "   [Caja] 已安装脚本"
fi

# ---------------------------------------------------------------- Dolphin --
if command -v dolphin >/dev/null 2>&1; then
    DOLPHIN_DIR="$DATA_HOME/kio/servicemenus"
    mkdir -p "$DOLPHIN_DIR"
    cat > "$DOLPHIN_DIR/linux-phone-sync.desktop" <<DOLPHINEOF
[Desktop Entry]
Type=Service
ServiceTypes=KonqPopupMenu/Plugin
MimeType=all/all;
Actions=SendToPhone;
X-KDE-Priority=TopLevel
Icon=phone

[Desktop Action SendToPhone]
Name=发送到手机
Icon=phone
Exec=$PYTHON "$HELPER" %F
DOLPHINEOF
    echo "   [Dolphin] 已安装 ServiceMenu"
fi

# ----------------------------------------------------------------- Thunar --
if command -v thunar >/dev/null 2>&1; then
    TUCA="$HOME/.config/Thunar/uca.xml"
    mkdir -p "$(dirname "$TUCA")"
    if [ ! -f "$TUCA" ]; then
        cat > "$TUCA" <<'THUNAR_INIT'
<?xml version="1.0" encoding="UTF-8"?>
<actions>
</actions>
THUNAR_INIT
    fi
    LP_SYNC_HELPER="$HELPER" LP_SYNC_PYTHON="$PYTHON" TUCA="$TUCA" python3 - <<'PYEOF'
import os
import xml.etree.ElementTree as ET

path = os.environ["TUCA"]
helper = os.environ["LP_SYNC_HELPER"]
python = os.environ["LP_SYNC_PYTHON"]
tree = ET.parse(path)
root = tree.getroot()
if root.tag != "actions":
    raise SystemExit("Thunar uca.xml 根节点不是 <actions>")
if any(a.findtext("unique-id") == "linux-phone-sync" for a in root.findall("action")):
    print("   [Thunar] 已存在，跳过")
else:
    a = ET.SubElement(root, "action")
    for tag, text in [
        ("icon", "phone"),
        ("name", "发送到手机"),
        ("submenu", ""),
        ("unique-id", "linux-phone-sync"),
        ("command", f'{python} "{helper}" %F'),
        ("description", "通过 Linux Phone Sync 发送到手机"),
        ("range", ""),
        ("patterns", "*"),
    ]:
        ET.SubElement(a, tag).text = text
    for tag in ("directories", "audio-files", "image-files", "other-files",
                "text-files", "video-files"):
        ET.SubElement(a, tag)
    tree.write(path, encoding="UTF-8", xml_declaration=True)
    print("   [Thunar] 已安装 Custom Action")
PYEOF
fi

# ---------------------------------------------------------------- PCManFM --
if command -v pcmanfm >/dev/null 2>&1 || command -v pcmanfm-qt >/dev/null 2>&1; then
    PCM_DIR="$DATA_HOME/file-manager/actions"
    mkdir -p "$PCM_DIR"
    cat > "$PCM_DIR/linux-phone-sync.desktop" <<PCMEOF
[Desktop Entry]
Type=Action
Name=发送到手机
Icon=phone
Profiles=send-to-phone;

[X-Action-Profile send-to-phone]
MimeTypes=all/all;
Exec=$PYTHON "$HELPER" %F
PCMEOF
    echo "   [PCManFM] 已安装 Action"
fi

# ------------------------------------------------------------ 重启 Nautilus --
if [ "$RESTART" = "1" ] && command -v nautilus >/dev/null 2>&1; then
    if pgrep -u "$(id -u)" -x nautilus >/dev/null 2>&1; then
        echo "   正在重启 Nautilus 以加载扩展（已打开的文件窗口会关闭）..."
        nautilus -q >/dev/null 2>&1 || true
        sleep 0.4
        (setsid nautilus --gapplication-service >/dev/null 2>&1 &) || true
    fi
fi

echo "== 完成 =="
echo "在文件管理器里选中文件/文件夹 → 右键 → 「发送到手机」。"
echo "（Nautilus 若没有直接项，可用 右键 → 脚本 → 发送到手机）"
