#!/usr/bin/env bash
# Pi 端一键部署脚本 —— ChirpStack v4 + CN470 + RAK2287
# 用法：SSH 到 Pi 后，直接：bash pi_setup.sh
# 前置：RAK 官方镜像已烧录、Pi 已联网、LoRa 天线已接 RAK2287

set -euo pipefail

PROJECT_DIR="/opt/lorawan"
GLOBAL_CONF=""  # 运行时探测

echo "=============================================="
echo " LoRaWAN PoC · Pi 一键部署"
echo "=============================================="

# ---------- 0. 基础信息 ----------
echo "[0/8] 环境探测"
echo "  uname: $(uname -m)"
echo "  os:    $(. /etc/os-release && echo "$PRETTY_NAME")"
echo "  kernel: $(uname -r)"
echo "  mem:   $(free -h | awk '/^Mem:/ {print $2}')"
echo "  disk:  $(df -h / | awk 'NR==2 {print $4}') 可用"

if [[ "$(uname -m)" != "aarch64" && "$(uname -m)" != "armv7l" ]]; then
  echo "  ⚠ 非 ARM 架构，但继续执行"
fi

# ---------- 1. Docker 安装 ----------
echo ""
echo "[1/8] Docker 安装检查"
if command -v docker &>/dev/null; then
  echo "  ✓ Docker 已装: $(docker --version)"
else
  echo "  安装 Docker Engine (官方 get.docker.com) ..."
  curl -fsSL https://get.docker.com | sh
  sudo usermod -aG docker "$USER"
  echo "  ✓ 安装完成。下次登录生效，当前会话：newgrp docker"
fi

if command -v docker &>/dev/null; then
  echo "  ✓ Docker Compose: $(docker compose version 2>/dev/null || docker-compose --version)"
fi

# ---------- 2. Docker 国内镜像加速 ----------
echo ""
echo "[2/8] Docker daemon 国内镜像加速（合并式变更）"
DAEMON_JSON="/etc/docker/daemon.json"
if [[ -f "$DAEMON_JSON" ]]; then
  # 合并已有配置，只追加 registry-mirrors（不覆盖已有 proxy/dns 等）
  python3 -c "
import json, sys
with open('$DAEMON_JSON') as f: cfg = json.load(f)
cfg['registry-mirrors'] = [
  'https://docker.1panel.live',
  'https://hub.rat.dev',
  'https://docker.m.daocloud.io'
]
# 弱网优化
cfg['max-concurrent-downloads'] = 3
cfg['max-concurrent-uploads'] = 3
print(json.dumps(cfg, indent=2))
" | sudo tee "$DAEMON_JSON" >/dev/null
else
  sudo mkdir -p /etc/docker
  sudo tee "$DAEMON_JSON" >/dev/null <<'JSON'
{
  "registry-mirrors": [
    "https://docker.1panel.live",
    "https://hub.rat.dev",
    "https://docker.m.daocloud.io"
  ],
  "max-concurrent-downloads": 3,
  "max-concurrent-uploads": 3
}
JSON
fi
sudo systemctl daemon-reload
sudo systemctl restart docker
echo "  ✓ daemon.json 已更新并重启"

# ---------- 3. 生成 API secret ----------
echo ""
echo "[3/8] 生成 ChirpStack API secret"
API_SECRET=$(openssl rand -base64 32)
echo "  secret: $API_SECRET"

# ---------- 4. 拉取项目文件 ----------
echo ""
echo "[4/8] 拉取项目文件"
sudo mkdir -p "$PROJECT_DIR"
cd "$PROJECT_DIR"

# 优先用 git，没有就用 curl 从 workspace 同步
if [[ -d "/path/to/your/local/project" ]]; then
  # 开发中：直接复制本地工作目录（Windows 下不可用，留占位）
  echo "  请手动把 LoRaWAN4ESP32S3/ 目录整个 scp 到 $PROJECT_DIR"
else
  echo "  ℹ 项目文件需要手动同步：在本机执行"
  echo "    scp -r LoRaWAN4ESP32S3/* pi@<PI_IP>:$PROJECT_DIR/"
  echo "  同步完成后重新运行本脚本，或手动继续"
fi
echo "  等文件到位后手动执行："
echo "    cd $PROJECT_DIR && sed -i 's|REPLACE_WITH_OPENSSL_RAND_BASE64_32|$API_SECRET|g' chirpstack/chirpstack.toml"
echo "    cd $PROJECT_DIR && mkdir -p data/postgres data/redis data/mosquitto"

# ---------- 5. 网关 global_conf.json 补丁 ----------
echo ""
echo "[5/8] 探测并补丁 RAK2287 global_conf.json"
GLOBAL_CONF=$(sudo find / -name "global_conf.json" -type f 2>/dev/null | head -1)
if [[ -z "$GLOBAL_CONF" ]]; then
  echo "  ⚠ 没找到 global_conf.json，跳过。请在下面路径手动查找："
  echo "    sudo find / -name global_conf.json"
else
  echo "  找到: $GLOBAL_CONF"
  echo "  备份: ${GLOBAL_CONF}.bak"
  sudo cp "$GLOBAL_CONF" "${GLOBAL_CONF}.bak"

  # 关键补丁：server_address、serv_port、频率表、tx_power
  sudo python3 -c "
import json
with open('$GLOBAL_CONF') as f: cfg = json.load(f)
cfg['gateway_conf']['server_address'] = '127.0.0.1'
cfg['gateway_conf']['serv_port_up'] = 1700
cfg['gateway_conf']['serv_port_down'] = 1700
cfg['gateway_conf']['lbt_test'] = False  # SX1302 无 LBT
# CN470 子带 0：470.3 ~ 471.7 MHz, 8 信道
cfg['gateway_conf']['tx_power'] = 19.15
# 重写 frequency_plan
freqs = [
  (470300000, 125),
  (470500000, 125),
  (470700000, 125),
  (470900000, 125),
  (471100000, 125),
  (471300000, 125),
  (471500000, 125),
  (471700000, 125),
]
channels = []
for i, (freq, bw) in enumerate(freqs):
  channels.append({
    'if': 0,
    'freq': freq,
    'bandwidth': bw,
    'spreading': 'SF7toSF12',
    'impl_use': 'implicit',
    'implicit_length': 8,
    'implicit_moder': '1/4',
    'implicit_crc_en': True,
    'implicit_ldr_en': False,
  })
cfg['gateway_conf']['channels'] = channels
# 写入
with open('$GLOBAL_CONF', 'w') as f:
  json.dump(cfg, f, indent=2)
"
  echo "  ✓ CN470 子带 0 补丁已应用"

  # 获取网关 EUI
  GATEWAY_EUI=$(sudo cat "$GLOBAL_CONF" | python3 -c "import json,sys; print(json.load(sys.stdin).get('gateway_conf',{}).get('gateway_ID','unknown'))")
  echo "  网关 EUI: $GATEWAY_EUI"
  echo "  （也可用 sudo gateway-version 命令获取）"
fi

# ---------- 6. Docker Compose 启动 ----------
echo ""
echo "[6/8] 启动 ChirpStack 全栈"
cd "$PROJECT_DIR"
sudo mkdir -p data/postgres data/redis data/mosquitto
# 替换 secret
sudo sed -i "s|REPLACE_WITH_OPENSSL_RAND_BASE64_32|$API_SECRET|g" chirpstack/chirpstack.toml

# 拉镜像（国内加速已配置）
echo "  拉取 Docker 镜像（国内加速）..."
sudo docker compose pull

# 启动
sudo docker compose up -d
echo "  ✓ 容器已启动"

# 等一下 postgres
sleep 5
echo ""
echo "[7/8] 健康检查"
sudo docker compose ps
echo ""
echo "  ChirpStack:   http://$(hostname -I | awk '{print $1}'):8080"
echo "  默认账号:     admin / admin"
echo "  REST API:     http://$(hostname -I | awk '{print $1}'):8090"
echo "  MQTT:         $(hostname -I | awk '{print $1}'):1883"

# ---------- 8. 网关重启动 ----------
echo ""
echo "[8/8] 重启 packet forwarder"
if sudo systemctl list-units --type=service 2>/dev/null | grep -q packet-forwarder; then
  sudo systemctl restart packet-forwarder
  echo "  ✓ packet-forwarder 服务已重启"
elif pgrep -f "packet_forwarder" &>/dev/null; then
  echo "  ℹ packet_forwarder 正在运行，请手动 kill 后重启，或重启 Pi"
else
  echo "  ℹ 没找到 packet_forwarder 进程，请检查 RAK2287 驱动安装"
fi

echo ""
echo "=============================================="
echo " 部署完成！"
echo "=============================================="
echo "  下一步："
echo "  1. 浏览器打开上面的 ChirpStack URL，用 admin/admin 登录后改密码"
echo "  2. 在 ChirpStack 里创建 Tenant → Application → Device Profile (1.0.2/Class A/OTAA)"
echo "  3. Device Profile 的 Payload Codec 粘贴 chirpstack/rak5205_decoder.js"
echo "  4. 用网关 EUI 在 ChirpStack 注册网关"
echo "  5. 注册节点，拿到 AppEUI/AppKey 后填到 node/at_config_CN470.txt"
echo "  6. 节点 AT 配置后 at+join"
echo ""
echo "  API SECRET (请保存): $API_SECRET"
echo "  网关 EUI: $GATEWAY_EUI"
echo "=============================================="
