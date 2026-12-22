# IO-Craft

![IO-Craft](src/image.png)

Minecraft Fabric 模组（1.21.1）：把玩家数据（生命值、饥饿值、坐标、等级等）通过 **BLE / 串口 / TCP** 发送给外部硬件设备。

## 功能

- 红石驱动发送：对「MC 发送器」方块施加红石信号时，按自定义协议发送数据包
- 周期发送：按配置间隔自动发送玩家数据，可在设置页勾选要发送的内容
- 三种传输通道：BLE（SimpleJavaBLE）、串口（jSerialComm）、TCP + UDP 广播发现
- 按 `P` 键打开配置页：查看 TCP / 串口 / BLE 状态、扫描并连接 BLE 设备

## 构建

需要 JDK 21+：

```bash
./gradlew build
```

构建产物位于 `build/libs/`。

## 使用

1. 安装 Fabric Loader、Fabric API 与 Cloth Config（运行时依赖）
2. 将 `io-craft-0.2.4.jar` 放入 `mods/` 目录
3. 进入游戏后按 `P` 打开配置页，选择传输通道并连接设备。发送间隔以毫秒为单位，最小为 100，保存或关闭页面时写入配置。

## 设备协议

BLE 使用同一个连接，按用途区分 GATT 服务。

| 用途 | 服务 | 主机写入 | 设备回传 |
| --- | --- | --- | --- |
| 玩家和世界数据 | `FFF0` | `FFF1` | `FFF2` |
| 硬件控制 | `FFE0` | `FFE1` | `FFE2` |
| 实时地图（预留） | `FFD0` | `FFD1` 为只读 | 待定 |

`FFF2` 和 `FFE2` 各自回传三个字节 `[首帧模块 ID, 首帧命令 ID, 接收帧数]`，表示数据已交给设备协议层处理。方块发送器和 ESP32-S3 手持物品按帧的模块 ID 选通道，Minecraft 数据模块 `02` 走 `FFF0`。硬件控制需要提供 `FFE0` 的固件。
- UDP 广播发现：发送 `MC_DISCOVER`，设备回复 `MC_DEVICE|IP|PORT` 后建立 TCP 数据通道
- 数据包格式：`module(1B) + command(1B) + length(1B) + data`

## 作者
- Methyl-Orange
- wuwen

## License

本项目代码基于 CC0-1.0 发布。

> 注意：模组打包了 SimpleJavaBLE（BUSL-1.1 许可）。
