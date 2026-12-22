package com.ble.mcbledevice.data;

import com.ble.mcbledevice.tools.PacketBuilderTool;
import com.ble.mcbledevice.handler.BleHandler;
import com.ble.mcbledevice.handler.SerialHandler;
import com.ble.mcbledevice.tools.NetworkHandler;
import com.ble.mcbledevice.tools.LatestTelemetry;
import com.ble.mcbledevice.McBleDevice;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import java.util.ArrayList;
import java.util.List;
import com.ble.mcbledevice.config.ModConfig;


public class PlayerData {

    public String playerName;
    public float health;
    public float maxHealth;
    public int foodLevel;
    public int saturation;          // 新增：饱和度（可选）
    public int experienceLevel;
    public int x, y, z;
    public String dimension;         // 维度名称，如 "minecraft:overworld"
    public float speed;              // 玩家速度（可选）
    public long time;                // 游戏内时间（可选）
    public int difficulty;           // 游戏难度（可选）

    //构造的时候传入一个player，然后自动获取游戏中player中的数据放入到类中
    public PlayerData(PlayerEntity player) {
        this.playerName = player.getName().getString();
        this.health = player.getHealth();
        this.maxHealth = player.getMaxHealth();
        this.foodLevel = player.getHungerManager().getFoodLevel();
        this.saturation = (int) player.getHungerManager().getSaturationLevel(); // 取整或保留浮点数
        this.experienceLevel = player.experienceLevel;
        BlockPos pos = player.getBlockPos();
        this.x = pos.getX();
        this.y = pos.getY();
        this.z = pos.getZ();
        this.dimension = player.getWorld().getRegistryKey().getValue().toString();
        // 原生水平速度单位为格/tick，按标准 20 TPS 换算为格/秒。
        this.speed = (float) (player.getVelocity().horizontalLength() * 20.0);
        this.time = player.getWorld().getTimeOfDay();
        this.difficulty = player.getWorld().getDifficulty().getId(); // 0:和平,1:简单,2:普通,3:困难
    }

    /**
     * 生成所有需要发送的数据包（每个字段一个包）
     * @return List<byte[]> 每个元素是一个完整的协议包
     * if是为了支持每一项的开启和关闭
     */
    public List<byte[]> buildAllPackets(ModConfig config) {

        List<byte[]> packets = new ArrayList<>();
        if (config.send.health) {
            packets.add(PacketBuilderTool.buildHealthPacket(health));
        }
        if (config.send.food) {
            packets.add(PacketBuilderTool.buildFoodPacket(foodLevel));
        }
        if (config.send.saturation) {
            packets.add(PacketBuilderTool.buildSaturationPacket(saturation));
        }
        if (config.send.position) {
            packets.add(PacketBuilderTool.buildPositionPacket(x, y, z));
        }
        if (config.send.level) {
            packets.add(PacketBuilderTool.buildLevelPacket(experienceLevel));
        }
        // if (config.send.biome) {
        //     packets.add(PacketBuilderTool.buildBiomePacket(getBiomeId()));
        // }
        if (config.send.difficulty) {
            packets.add(PacketBuilderTool.buildDifficultyPacket(difficulty));
        }
        if (config.send.time) {
            packets.add(PacketBuilderTool.buildTimePacket(time));
        }
        if (config.send.speed) {
            packets.add(PacketBuilderTool.buildSpeedPacket(speed));
        }
        // if (config.send.days) {
        //     packets.add(PacketBuilderTool.buildDaysPacket(getDays()));
        // }
        return packets;
    }

    private static final List<LatestTelemetry> OUTPUTS = List.of(
            SerialHandler.TELEMETRY, NetworkHandler.TELEMETRY, BleHandler.TELEMETRY);
    private static Object activeWorld;
    private static long lastSample;
    private static int interval;

    // 客户端和独立服务器各自只有一个采样入口。世界切换时清空待发槽，保留物理连接。
    public static void resetSampling() {
        activeWorld = null;
        lastSample = 0;
        OUTPUTS.forEach(output -> output.reset(false));
    }

    public static void captureAndSend(Object world, List<? extends PlayerEntity> players, ModConfig config) {
        int currentInterval = Math.max(ModConfig.MIN_SEND_INTERVAL_MS, config.sendIntervalMs);
        long now = System.nanoTime();
        if (activeWorld != world || interval != currentInterval) {
            resetSampling();
            activeWorld = world;
            interval = currentInterval;
        }
        boolean due = lastSample == 0 || now - lastSample >= interval * 1_000_000L;
        if (!due && OUTPUTS.stream().noneMatch(LatestTelemetry::needsRefresh)) {
            return;
        }

        // 一个周期共享一份只读帧列表，各通信线程按自己的写入上限合包。
        List<byte[]> frames = new ArrayList<>();
        for (PlayerEntity player : players) {
            frames.addAll(new PlayerData(player).buildAllPackets(config));
        }
        List<byte[]> snapshot = List.copyOf(frames);
        for (LatestTelemetry output : OUTPUTS) {
            if (snapshot.isEmpty()) {
                output.reset(false);
            } else if (due || output.needsRefresh()) {
                output.offer(snapshot, now);
            }
        }
        if (due) {
            McBleDevice.LOGGER.debug("采样间隔={}ms 帧={}", lastSample == 0 ? 0 : (now - lastSample) / 1e6, frames.size());
            // 以本次实际采样为起点，卡顿后不追赶旧周期。
            lastSample = now;
        }
    }
}
