#!/usr/bin/env bash
# Linux Phone Sync - 主机端一键安装（用户级，无需 root）
#
#   host/install.sh                 # 安装/更新文件 + systemd 用户服务 + 右键菜单
#   host/install.sh --with-deps     # 额外用 apt 安装剪贴板/菜单依赖（需要 sudo）
#   host/install.sh --no-service    # 只安装文件和右键菜单
#   host/install.sh --no-menu       # 只安装服务和文件
#   PREFIX=/opt/linux-phone-sync host/install.sh
#
# 默认安装到 ~/.local/share/linux-phone-sync，配置在 ~/.config/linux-phone-sync/config.json

set -euo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PREFIX="${PREFIX:-$HOME/.local/share/linux-phone-sync}"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/linux-phone-sync"
CONFIG="$CONFIG_DIR/config.json"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT="$UNIT_DIR/linux-phone-sync.service"

WITH_DEPS=0
DO_SERVICE=1
DO_MENU=1

while [ $# -gt 0 ]; do
    case "$1" in
        --with-deps) WITH_DEPS=1; shift ;;
        --no-service) DO_SERVICE=0; shift ;;
        --no-menu) DO_MENU=0; shift ;;
        --prefix) PREFIX="$2"; shift 2 ;;
        --prefix=*) PREFIX="${1#*=}"; shift ;;
        -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

echo "== Linux Phone Sync 主机端安装 =="
echo "   仓库: $REPO_DIR"
echo "   安装: $PREFIX"
echo "   配置: $CONFIG"

# ------------------------------------------------------------ 依赖检查 ----
MISSING=()
if ! command -v python3 >/dev/null 2>&1; then
    echo "错误: 需要 Python 3.10+" >&2
    exit 1
fi
if [ "${XDG_SESSION_TYPE:-}" = "wayland" ] || [ -n "${WAYLAND_DISPLAY:-}" ]; then
    command -v wl-copy >/dev/null 2>&1 || command -v wl-paste >/dev/null 2>&1 || MISSING+=("wl-clipboard")
else
    command -v xclip >/dev/null 2>&1 || command -v xsel >/dev/null 2>&1 || MISSING+=("xclip")
fi
if command -v nautilus >/dev/null 2>&1; then
    python3 -c 'import gi; gi.require_version("Nautilus", "4.0")' >/dev/null 2>&1 || MISSING+=("python3-nautilus")
fi

if [ ${#MISSING[@]} -gt 0 ]; then
    echo "   缺少依赖: ${MISSING[*]}"
    if [ "$WITH_DEPS" = "1" ]; then
        echo "   正在安装: ${MISSING[*]}"
        if ! sudo -n apt-get install -y "${MISSING[@]}"; then
            echo "   apt 安装失败，请手动执行: sudo apt install ${MISSING[*]}" >&2
        fi
    else
        echo "   剪贴板同步需要这些工具；可重新运行: host/install.sh --with-deps"
        echo "   或手动: sudo apt install ${MISSING[*]}"
    fi
else
    echo "   依赖检查: OK"
fi

# ------------------------------------------------------------ 安装文件 ----
mkdir -p "$PREFIX/host" "$CONFIG_DIR"
install -m 0755 "$REPO_DIR/host/daemon.py" "$PREFIX/host/daemon.py"
install -m 0755 "$REPO_DIR/host/send_to_phone.py" "$PREFIX/host/send_to_phone.py"
install -m 0644 "$REPO_DIR/host/config.example.json" "$PREFIX/host/config.example.json"
[ -f "$REPO_DIR/README.md" ] && install -m 0644 "$REPO_DIR/README.md" "$PREFIX/README.md"
[ -f "$REPO_DIR/host/selftest.py" ] && install -m 0755 "$REPO_DIR/host/selftest.py" "$PREFIX/host/selftest.py"

if [ ! -f "$CONFIG" ]; then
    # 生成一份默认配置；空 control_socket 表示使用守护进程默认路径。
    cat > "$CONFIG" <<'CFG'
{
  "host": "0.0.0.0",
  "port": 5342,
  "download_dir": "",
  "poll_interval": 0.5,
  "control_socket": "",
  "log_file": "",
  "notify": true
}
CFG
    echo "   已创建配置: $CONFIG"
else
    echo "   保留已有配置: $CONFIG"
fi

# ------------------------------------------------------------ 安装服务 ----
if [ "$DO_SERVICE" = "1" ]; then
    mkdir -p "$UNIT_DIR"
    sed -e "s|@PREFIX@|$PREFIX|g" -e "s|@CONFIG@|$CONFIG|g" \
        "$REPO_DIR/host/systemd/linux-phone-sync.service" > "$UNIT"
    echo "   已安装 systemd 用户服务: $UNIT"
    systemctl --user daemon-reload || true
    if systemctl --user enable --now linux-phone-sync.service; then
        echo "   服务已启动: linux-phone-sync.service"
    else
        echo "   服务启动失败，最近日志：" >&2
        journalctl --user -u linux-phone-sync.service -n 30 --no-pager >&2 || true
        echo "   修复后可执行: systemctl --user restart linux-phone-sync.service" >&2
    fi
else
    echo "   跳过 systemd 服务（--no-service）"
fi

# ------------------------------------------------------------ 右键菜单 ----
if [ "$DO_MENU" = "1" ]; then
    "$REPO_DIR/host/install-context-menu.sh" --prefix "$PREFIX" || true
else
    echo "   跳过右键菜单（--no-menu）"
fi

# ------------------------------------------------------------ 状态 ----
sleep 0.5
echo
echo "== 状态 =="
if [ "$DO_SERVICE" = "1" ]; then
    systemctl --user --no-pager --lines=0 status linux-phone-sync.service || true
fi
echo
echo "调试命令："
echo "  python3 \"$PREFIX/host/send_to_phone.py\" --status"
echo "  journalctl --user -u linux-phone-sync -f"
echo
echo "使用：手机 App 填主机 IP -> 连接；电脑复制文本会自动到手机；"
echo "      手机复制文本会自动写入电脑剪贴板；"
echo "      在文件管理器右键文件 -> 「发送到手机」。"
