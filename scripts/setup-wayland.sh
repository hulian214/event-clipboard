#!/usr/bin/env bash
# Linux Wayland 一次性权限配置：
#   1. 把当前用户加入 input 组 —— 才能读 /dev/input/event*（evdev 捕获）
#   2. 安装 udev 规则 —— 让 input 组可写 /dev/uinput（虚拟设备回放）
#
# 安全提示：input 组意味着你账号下的所有进程都能读取全部键盘输入，
# 等价于放开全局击键监听。只在你自己的机器上、理解这一点后再运行。
#
# 用法：bash scripts/setup-wayland.sh   （脚本内部会用 sudo 提权）
set -euo pipefail

if [ "$(id -u)" -eq 0 ]; then
    echo "请不要用 root 直接运行，用普通用户运行，脚本会按需 sudo。" >&2
    exit 1
fi

echo "==> 把 $USER 加入 input 组"
sudo usermod -aG input "$USER"

echo "==> 安装 udev 规则 /etc/udev/rules.d/99-event-clipboard.rules"
echo 'KERNEL=="uinput", GROUP="input", MODE="0660", OPTIONS+="static_node=uinput"' \
    | sudo tee /etc/udev/rules.d/99-event-clipboard.rules >/dev/null
sudo udevadm control --reload-rules
sudo udevadm trigger --name-match=uinput || true
# uinput 模块未加载时手动加载一次（多数发行版会自动加载）
sudo modprobe uinput || true

echo
echo "完成。还差一步：注销并重新登录（组变更要新会话才生效），然后运行："
echo "  java -jar target/event-clipboard-1.0.0.jar"
echo "Wayland 会话下会自动选择 evdev 后端。"
