# CN470 三网关监控

现网拓扑及节点、固件和排障说明见[系统设计与运维](../系统设计与运维.md)。

Vue 3 前端与 Spring Boot API 分开开发。生产包由 Spring Boot 同时提供前端静态文件和同源 API。实时总览每轮请求结束后等待 5 秒再刷新，切到后台暂停总览轮询。

右上角的显示模式图标反映当前布局。自动适配时，窗口宽度不超过 760 CSS 像素，或触屏设备的屏幕短边不超过 540 CSS 像素，就会启用手机布局和底部导航。手机横屏可用完整宽度。手动选择电脑模式后，手机刷新或重新打开页面会恢复自动适配。

## 工作台

| 入口 | 功能 |
|---|---|
| 实时监控 `#live` | 查看近 1 小时滚动入库量的趋势、网关状态与告警数。通过名称、备注、DevEUI 和状态筛选节点，点名称打开详情。 |
| 地图轨迹 `#map` | 选择节点和时间，拖动滑块收窄范围。手机端点击「节点与时间」展开筛选。 |
| 节点数据 `#nodeData` | 同时对比最多 8 台节点的同一指标。按收包时间查询最多 31 天，均值以各时间段的有效样本数加权，原始报文用游标分页。 |
| 设备管理 `#devices` | 维护名称和备注、导入导出 Excel、查询和下发已开放节点的参数。 |
| 运维监控 `#operations` | 对比多个网关的同一主机指标，检查存储、接入点、最近上行和系统数据流。 |
| 告警中心 `#alerts` | 查看当前及已恢复的事件，按来源、级别、类型筛选，按组展开并进入节点数据。 |

`/api/fleet` 只取每台节点的摘要。最后上报按服务端接收时间判断，读数按采样时间排序，缺少有效采样时间时使用接收时间。上报延迟及中断沿用告警中心的两个阈值。告警由后台定时判定，列表状态可能先于告警更新。详情使用 `/api/dashboard?deviceId=<DevEUI>`，原有不带参数的接口仍可用。

## 网络拓扑

主节点为树莓派 4（192.168.30.203），运行 ChirpStack v3、Mosquitto、Gateway Bridge 和监控服务。两台树莓派 3 从网关（192.168.30.153 和 192.168.30.146）的 packet forwarder 把数据发往本机 Gateway Bridge，Bridge 连接主节点 Mosquitto。终端归应用 `app`（ID 2）。

三台网关统一监听 CN470 信道 80–87，即 486.3–487.7 MHz。同一个节点可被多台网关接收，ChirpStack 在主节点汇集接收信息、去重并选择下行网关。节点按各自的配置上报，网页轮询不会额外触发射频发送。

监控以 DevEUI 识别设备。定位器1 为 `60C5A8FFFE760008`，定位器带 HDC1080 为 `022F5C3063B710AF`。其他节点及现场状态见系统设计文档。串口名称仅用于现场标记。

在「设备管理」可预先登记 DevEUI、名称和备注。设备仍在 ChirpStack 的监控应用中配置入网参数。首次收到可解码的上行时，监控按 DevEUI 关联已有设备，未登记设备会以「未命名」显示。Excel 导入使用导出文件的三列文本表头 `DevEUI`、`设备名称`、`备注`，同一 DevEUI 更新名称和备注，历史数据继续关联原设备。

「地图轨迹」在服务端配置 `AMAP_WEB_KEY` 和 `AMAP_SECURITY_CODE` 后使用高德 JS API 2.0，可切换街道地图和卫星影像。主节点从仅 root 可读的 `/etc/default/lorawan-monitor-amap` 加载这两项配置。安全密钥仅由服务端转发高德地图初始化请求时使用。历史 GPS 坐标在展示时转换为高德坐标；高德初始化失败或缺少配置时，页面使用备用底图。

## 构建与运行

现网使用[独立采集服务和网关持久缓存](deploy/可靠性运维.md)。在 `.203` 上，`collector.jar` 和 `monitor.jar` 使用同一构建产出的完整 JAR，分别通过 `collector` 和 `web` 配置启动。只更新网页时可单独替换完整 `monitor.jar` 并重启 Web 服务。已有独立采集服务时要保留 `web.conf`，避免两个进程同时处理节点确认。未选择配置时保持原来的单进程开发模式。

需要 Node.js 22、Java 17 或更新版本，以及 Maven 3.9。先构建前端，再打包后端。

```shell
cd monitor/frontend
npm ci
npm run build
cd ../backend
mvn package
```

本地联合调试可用 `npm run dev` 配合端口 8095 上的 Spring Boot。生产部署使用 `backend/target/sensor-monitor-1.0.0.jar`。将它安装到主节点的 `/opt/lorawan-monitor/monitor.jar`，把适配系统架构的 Java 17 安装或链接到 `/opt/lorawan-monitor/java`，创建同名系统用户，再安装 `deploy/lorawan-monitor.service` 至 `/etc/systemd/system/` 并执行 `sudo systemctl enable --now lorawan-monitor`。

页面用局域网地址 `http://192.168.30.203:8095/` 访问。每台已登记节点均可上报原厂端口 8、定制固件端口 2–6 或新版合并的端口 5。监控按端口和字段标记识别报文，并保存原始端口号。历史查询仅在电池、加速度、环境、气体电阻四帧的顺序、连续帧号和相邻时间间隔都匹配时，把旧记录展示为一行。缺帧时保留各自的原始行。实时页在原厂和定制报文切换时只汇集当前格式的数据，历史仍保留两种格式的读数。

### 远程开关 GPS

Web 和独立采集服务都需更新为同一完整安装包。Web 在启动时向 `remote_node_config` 添加两个可空布尔列，采集进程负责写回节点确认的值。系统根据每个节点最近入库的端口 5、8、22 环境报文是否含 `lightStatus` 自动识别配置能力，无需维护 DevEUI 白名单。未接 BH1750 也可识别。可见的设备管理列表每 30 秒自动刷新，编辑时暂停。第一次打开「远程配置」自动发起只读查询，升级过的设备若已有旧回执，可点「查询节点配置」刷新能力。收到 11 字节回执后可点击「关闭 GPS」或「开启 GPS」。旧版的 10 字节回执只提供上报周期和定位超时。

向 `/api/devices/{小写DevEUI}/remote-config` 发送 POST，三类 JSON 请求互斥。

| 请求 | 效果 |
| --- | --- |
| `{}` | 下发查询，确认实际参数和开关支持情况 |
| `{"gpsEnabled":false}` 或 `{"gpsEnabled":true}` | 单独设置 GPS，保留原有两个时间参数 |
| `{"intervalSeconds":10,"gpsSeconds":60}` | 修改上报周期和定位超时，保留开关状态 |

GET 仅取后台已有状态。字段 `gpsEnabled` 是最近一次设备回执中的策略，空值表示未知，`requestedGpsEnabled` 是等待确认的开关目标。Class A 指令要等下一次上行的接收窗口。只接受与设备和请求 ID 匹配的回执，不把 MQTT 投递当作设备成功。Web 后台订阅节点入网事件，重新入网时提前调度一次只读查询，10 秒内的重复事件合并。超时后也会自动查询，合计最多 3 次。首次等待 45 秒，此后依次为 90、180、360 秒，每次至少等待新旧上报周期中较长者的两倍再加 10 秒。未知周期按 60 秒估算。页面关闭后仍可处理，重启后从 PostgreSQL 恢复进度，超过 24 小时的请求不再自动下行。

所有自动重试使用原请求 ID，且只发送查询。后台核对实际周期、超时或 GPS 开关，结果不一致显示 `mismatch`。最后一次等待结束后进入 `timeout`，仅允许重新查询，仍可接受同一 ID 的迟到回执。原手动重查入口保留，手动重查建立新请求，旧 ID 的回执不再生效。旧版数据库没有保存历史周期写入的目标值，升级前待确认的周期请求需人工核对实际返回值。

在本地构建完整包后运行 `node monitor/tests/remote-gps.cjs`。测试需要 Node 22、Java 17+、Chrome 和可由 Node 加载的 `aedes@0.51`、`playwright-core`，使用本机临时 MQTT 端口与内存 H2，无需连接现场网关。

### 运维监控

「运维监控」每 10 秒刷新。后端每 30 秒统计 PostgreSQL 数据库及传感器表（含索引）大小、数据库所在文件系统空间，以及总记录数和滚动 1 小时、24 小时的记录数。计数按传感器原始入库记录计算。通过 `MONITOR_STORAGE_PATH` 指定数据库所在文件系统的路径，当前主节点使用 `/var/lib/postgresql`。

在每台网关将 `deploy/gateway-health.py` 安装至 `/opt/lorawan-gateway-health/`，将同目录下的 `lorawan-gateway-health.service` 和 `lorawan-gateway-health.timer` 安装至 `/etc/systemd/system/`。在 `/etc/default/lorawan-gateway-health` 设置 `GATEWAY_HEALTH_EUI` 和 `GATEWAY_HEALTH_BROKER`。当前主节点用 `127.0.0.1`，从网关用 `192.168.30.203`。执行 `sudo systemctl daemon-reload` 后启用并启动 `lorawan-gateway-health.timer`。采集器使用 Python 3、`ip`、`mosquitto_pub` 和 Wi-Fi 接口上的 `wpa_cli`，复用现有局域网 MQTT Broker。

网关卡片显示 CPU、内存、根分区、默认路由接口的实时收发速率和 Wi-Fi 接入点信息。超过 90 秒未收到主机样本会提示采集超时。最近 LoRa 上行 RSSI/SNR 来自每台网关接收到的传感器报文，独立于 Wi-Fi 信号。

告警中心显示当前和最近恢复的事件，分警告和严重两级。网关主机采集默认 90 秒警告、180 秒严重。已经上报过的传感器默认 5 分钟警告、15 分钟严重，可用 `MONITOR_NODE_WARN_SECONDS` 和 `MONITOR_NODE_CRITICAL_SECONDS` 调整。资源和信号阈值每约 30 秒评估，连续三次满足同一等级后才切换状态。MQTT 中断时暂停新判定传感器和网关断连，避免同一故障产生一批下游告警。告警在网页内展示。

运维历史每约 30 秒写入一份快照，保留 30 天，与传感器原始数据的保留期独立。趋势支持选择库和网关、时间范围及聚合粒度，每桶返回均值、最小值、最大值和样本数。图中缺失样本的时间段断开。从部署启用时开始积累运维样本。

板载与外接温湿度分别显示，收到 HDC1080 无效码时保留空值并显示「外接传感器无效」。实时历史视图读取每台传感器最新 48 帧，地图历史视图按设备和时间范围查询。

可通过 `/etc/default/lorawan-monitor` 覆盖 `MONITOR_PORT`、`MQTT_URL` 和 `CHIRPSTACK_APPLICATION`。页面目前设计为可信局域网内直接访问。

## 地图和历史

选择「地图轨迹」后，勾选一个或多个设备，用时间窗口和两端可拖动的滑块过滤历史。单次最多选择七天，每个节点返回最新 10,000 条。轨迹以方向箭头标记有效定位点并标出起终点。高德可切换街道图和卫星影像。环境读数在没有 GPS 时仍显示，手机模式可横向滑动完整数据表。

节点详情显示最近一次有效定位并单独标注其时间。从实时列表或详情点击「查看轨迹」只选该设备。直接打开地图默认选最近有定位的节点，当前窗口没有定位时可以跳到最近定位前后一小时内的记录。果园固件通过独立 FPort 2 上报 GPS，环境使用缓存 FPort 22 或兼容 FPort 5。原厂 FPort 8 和旧定制报文仍兼容。监控将定制 GPS 报文的 GCJ-02 坐标近似转换为 WGS84，再按底图要求显示。

网关名称和位置从 ChirpStack v3 登记信息每分钟刷新。启用方式是在 `chirpstack_as` 执行 [只读视图配置](deploy/chirpstack-gateway-directory.sql)，再为监控配置 `MONITOR_CHIRPSTACK_DATABASE_URL`。网关的 `/etc/lorawan-gateway-location` 可持久保存 WGS84 坐标，格式为 `纬度,经度`。主节点的 systemd 服务读取该文件作为位置回退配置。同址网关默认显示数量，点击展开各自图钉，再点击图钉查看名称、坐标和 Gateway EUI。

## PostgreSQL 与数据老化

主节点沿用本机 PostgreSQL 服务，监控使用独立数据库和角色 `lorawan_monitor`。时序读数按设备和记录时间建索引，支持区间查询和按时间清理。ChirpStack 继续使用各自的数据库。

生产服务从 `/etc/default/lorawan-monitor` 读取 `MONITOR_DATABASE_URL`、`MONITOR_DATABASE_USER` 和 `MONITOR_DATABASE_PASSWORD`。本地开发未设置连接信息时使用 H2。部署目录的 `migrate-postgresql.sh` 接受新版 JAR 和 `schema.sql` 两个参数，备份旧 H2，迁移已有读数并启动服务。切换失败时恢复旧包和配置。H2 备份保存在 `/var/lib/lorawan-monitor/monitor.pre-postgresql.mv.db`。

生产主节点设置 `MONITOR_RETENTION_MONTHS=15`，按 UTC 收包时间保留最近 **15 个自然月**。应用每分钟清理一批最多 2,000 条过期记录。未配置月份或设为零时使用 `MONITOR_RETENTION_DAYS`，默认 30 天。清理影响生产表，独立备份按其自身生命周期管理。

## 配置验证与回滚

在主节点查看三台网关的 Last seen，再查看同一帧关联的网关和 RSSI。新版环境数据还可核对采样序号、采样时间和实际入库时间。

主节点监控日志使用 `sudo journalctl -u lorawan-monitor -f`。副节点 Bridge 配置为 `/etc/chirpstack-gateway-bridge/chirpstack-gateway-bridge.toml`，切换前的副本在同目录的 `chirpstack-gateway-bridge.toml.pre-shared-network`。需要回到双独立网络时，将副节点 Bridge 的 MQTT 地址恢复到原来的本机地址，重启该 Bridge，并让原副节点所属终端重新入网。终端的 AppKey 可保留。
