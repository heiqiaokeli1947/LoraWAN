# RAK5205-L 与 HDC1080

现网节点、源码入口、实机构建和首刷验收经验见[系统设计与运维](../系统设计与运维.md#4-固件源码开发及报文)。

首刷目标为 COM47，STM32L151CB-A、RAK811 低频版。源码来自 RAK 的 `RAK5205-WisTrio-LoRa`，提交 `798d6785281f1feda509923ee51734b983d6c6b0`。这是旧版 2.x 的独立固件工程，AT 命令和载荷格式沿用该工程。低频构建保留 CN470 和 EU433，默认 CN470。

## 构建

定制版源码位于 [rak5205-custom](rak5205-custom/)。项目根仓库直接跟踪其源码与构建配置。新增传感器和报文改动在此目录中开发，编译输出仍写入 `firmware/build/`。厂商原始版本可在[上游提交](https://github.com/RAKWireless/RAK5205-WisTrio-LoRa/tree/798d6785281f1feda509923ee51734b983d6c6b0)查阅。

使用 Python 3 和 Arm GNU Toolchain。Windows 上如用 MSYS2 安装工具链，将工具链的 `bin` 加入 PATH，便于 GCC 子进程加载运行库。

```powershell
python firmware/build_rak5205.py --toolchain <ARM工具链bin目录> --baseline --output firmware/build/baseline
python firmware/build_rak5205.py --toolchain <ARM工具链bin目录> --output firmware/build/hdc1080
```

每个目录生成 `rak5205-lf.hex`、`rak5205-lf.bin`、ELF 和链接映射。HEX 带绝对地址，BIN 的基地址为 `0x08000000`。链接限制应用低于 `0x0801E000`，因为旧工程在该地址起始处使用配置分区。

## HDC1080 上报

驱动复用板载 I²C 总线，每次环境采集先核对制造商 ID `0x5449` 和器件 ID `0x1050`，再初始化并触发一次温湿度转换。单次 HAL 访问超时为 10 ms。外接模块无响应、识别错误或转换失败时，仍发送端口 5，其中两个外接字段都写入无效码。下一轮重新检查，外接模块恢复应答后自动恢复有效读数。

| 标记 | 后续两个字节 | 单位 |
| --- | --- | --- |
| `F0 01` | 大端有符号整数，`8000` 表示无效 | 0.01 °C |
| `F0 02` | 大端无符号整数，`FFFF` 表示无效 | 0.01 %RH |

软件容错覆盖模块拔除、暂时无应答和重新接入。板载与外接器件共用 I²C，外接模块如果持续把 SDA 或 SCL 拉低，板载 I²C 数据也可能受影响。需要覆盖此类电气故障时，应在外接支路进行隔离。

合并版把板载环境、HDC1080、电池、三轴加速度、气体电阻和可用的 GPS 坐标放进单个端口 5 帧。有定位时最多 46 字节，无定位时仍会发送其余数据。该版在 `firmware/build/hdc1080-combined/` 生成，旧版的端口 3、4、5、6 分帧仍可由生产监控读取。

监控解码器为未来的端口 5 固件预留了可选 GPS 字段。所有字段采用大端编码，随有效坐标一起发送。现有合并版固件尚未发送这些扩展字段，新增前需核对当前数据速率的载荷限制。

| 标签 | 数据 | 编码 |
| --- | --- | --- |
| `F0 03` | 航迹角，相对真北 | 无符号 16 位，0.01°，范围 0–359.99° |
| `F0 04` | 地速 | 无符号 16 位，0.01 km/h |
| `F0 05` | 定位时间 | 无符号 32 位，UTC Unix 秒 |

无效字段可省略。解码器也将航迹角超出范围、地速为 `FFFF`、定位时间为 `00000000` 或 `FFFFFFFF` 视为缺失。

## 首刷与恢复

这是从 `0x08000000` 开始的完整试验镜像。刷写会覆盖原有应用和 RAK 引导程序所在的区域。板上验收需要 STM32 ROM 串口引导方式或 SWD，请先备份完整 Flash 和节点配置，特别是 DevEUI、AppEUI、AppKey 和信道设置。原厂低频恢复包带 `V3.0.0.14.L.R Boot+App.hex`，官方 ZIP 也已保存到 `firmware/build/recovery/`。

进入 STM32 ROM 引导后，可用 `python firmware/backup_rak5205.py COM47` 识别芯片。直接备份时，在刚进入引导模式后运行 `python firmware/backup_rak5205.py COM47 --output <项目外的私有备份目录>`。脚本每个区间读取两次，核对后才保存主 Flash 和数据 EEPROM，不执行擦除或写入。备份可能包含设备密钥，应当按密钥文件保存。

已验证 GNU 构建、ELF 目标、向量表和 Flash 位置约束。COM47 已通过原厂 Flash 与 EEPROM 双读备份、镜像写入及回读，以及重启后的 I²C、CN470 OTAA 和端口 5 上行测试。首刷时使用的是**旧版启动配置窗口**，通过 `at+dev_eui=…`、`at+app_eui=…`、`at+app_key=…`、`at+join_mode=otaa` 和 `at+run=1` 配置入网。
