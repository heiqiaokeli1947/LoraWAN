# LoRaWAN 双网关传感器监控

两台树莓派网关共享 ChirpStack 网络，接收 RAK5205 原厂和定制固件的 LoRaWAN 报文。监控应用提供实时读数、历史查询、设备管理、Excel 导入导出和高德轨迹地图。

- [系统设计与运维](系统设计与运维.md) 包括网络拓扑、数据链路、GPS 校准、轨迹平滑和排障。
- [监控应用](monitor/README.md) 包括 Vue、Spring Boot 和 PostgreSQL 的构建与部署。
- [RAK5205 定制固件](firmware/README.md) 包括获取固件源码、应用补丁、构建和首刷。
- [实机调试记录](调试记录.md) 保留网关合并前的测试结果。

仓库中的 Compose 配置用于开发和备用部署，现网树莓派使用 ChirpStack v3 和 systemd。
