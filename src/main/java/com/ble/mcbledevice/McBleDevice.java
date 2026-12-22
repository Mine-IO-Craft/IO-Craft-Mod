package com.ble.mcbledevice;

import com.ble.mcbledevice.blocks.ModBlockEntities;
import com.ble.mcbledevice.blocks.ModBlocks;
import com.ble.mcbledevice.blockentity.McSenderBlockEntity;
import com.ble.mcbledevice.config.ConfigManager;
import com.ble.mcbledevice.config.ModConfig;
import com.ble.mcbledevice.data.PlayerData;
import com.ble.mcbledevice.handler.BleHandler;
import com.ble.mcbledevice.handler.SerialHandler;
import com.ble.mcbledevice.item.Esp32S3Data;
import com.ble.mcbledevice.item.Esp32S3Item;
import com.ble.mcbledevice.item.ModItemGroups;
import com.ble.mcbledevice.item.ModItems;
import com.ble.mcbledevice.menu.Esp32S3ScreenHandler;
import com.ble.mcbledevice.menu.ModScreenHandlers;
import com.ble.mcbledevice.network.Esp32S3UpdatePayload;
import com.ble.mcbledevice.network.McSenderUpdatePayload;
import com.ble.mcbledevice.tools.NetworkHandler;
import com.ble.mcbledevice.tools.PacketBatchCollector;
import com.ble.mcbledevice.tools.SenderPacketDispatcher;
import net.fabricmc.api.ModInitializer;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;

import net.minecraft.util.math.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 我的世界模组类
 * 在这里进行代码编辑，初始化的时候加载到游戏
 */
public class McBleDevice implements ModInitializer {

	public static final String MOD_ID = "mcbledevice";

	// This logger is used to write text to the console and the log file.
	// It is considered best practice to use your mod id as the logger's name.
	// That way, it's clear which mod wrote info, warnings, and errors.
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		// 1. 初始化配置 创建配置对象
		//从 json5/toml 读取配置
		//注册 AutoConfig
		ConfigManager.init();

		// 2. 启动串口连接（异步）
		SerialHandler.initialize();

		// 3. 注册物品 + 类别 + 方块
		ModItems.registerModItems();
		ModItemGroups.registerModItemGroups();
		ModBlocks.registerModBlocks();

		ModBlockEntities.register();
		ModScreenHandlers.register();
		// 注册Payload类型
		PayloadTypeRegistry.playC2S()
				.register(
						McSenderUpdatePayload.ID,
						McSenderUpdatePayload.CODEC
				);
		PayloadTypeRegistry.playC2S()
				.register(
						Esp32S3UpdatePayload.ID,
						Esp32S3UpdatePayload.CODEC
				);
		// 注册接收器
		ServerPlayNetworking.registerGlobalReceiver(
				McSenderUpdatePayload.ID,
				(payload, context) -> {

					McBleDevice.LOGGER.info(
							"Received sender payload pos={}",
							payload.pos()
					);

					context.server().execute(() -> {

						var world =
								context.player()
										.getWorld();
						var be =
								world.getBlockEntity(
										payload.pos()
								);
						McBleDevice.LOGGER.info(
								"BlockEntity={}",
								be
						);

						// 防止改包客户端隔空修改任意位置的发送器：距离超过 64 格直接忽略
						boolean inRange = context.player().getBlockPos()
								.getSquaredDistance(payload.pos()) <= 4096.0;
						if(inRange && be instanceof McSenderBlockEntity sender)
						{

							sender.module = payload.module();
							sender.command = payload.command();
							sender.length = payload.length();
							sender.data = payload.data();

							sender.markUpdated();
							McBleDevice.LOGGER.info(
									"MC Sender Saved: module={} command={} length={}",
									sender.module,
									sender.command,
									sender.length
							);
						}
					});

				}
		);
		// 初始化网络通信（不开启连接）
		// ESP32-S3 手持物品：保存数据到物品栈；sendNow=true 时立即走现有发送链路
		ServerPlayNetworking.registerGlobalReceiver(
				Esp32S3UpdatePayload.ID,
				(payload, context) -> context.server().execute(() -> {
					ServerPlayerEntity player = context.player();
					if (!(player.currentScreenHandler instanceof Esp32S3ScreenHandler handler)) {
						return;
					}
					ItemStack stack = handler.getStack();
					if (stack == null || !(stack.getItem() instanceof Esp32S3Item)) {
						return;
					}
					byte[] data = payload.data();
					if (data == null || data.length > 255) {
						return;
					}
					byte length = (byte) (data.length & 0xFF);
					handler.setModule(payload.module());
					handler.setCommand(payload.command());
					handler.setLength(length);
					handler.setData(data);

					Esp32S3Data.write(stack, payload.module(), payload.command(), length, data);
					player.getInventory().markDirty();
					// 同步物品栏，让客户端手持物品上的数据与服务器一致
					player.playerScreenHandler.syncState();

					if (payload.sendNow()) {
						SenderPacketDispatcher.dispatch(payload.module(), payload.command(), length, data);
						LOGGER.debug("ESP32-S3 发送: module={} cmd={} len={}",
								payload.module(), payload.command(), data.length);
					}
				})
		);
		NetworkHandler.initialize();
		// 初始化 BLE（不自动连接，需在配置页手动扫描/连接）
		BleHandler.initialize();
		// 连接测试
		//NetworkHandler.connect();

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			ModConfig config = ConfigManager.getConfig();
			if (config.requestConnect) {
				NetworkHandler.connect();
				config.requestConnect = false;
				ConfigManager.save();
			}
			// 集成服务器由主机客户端采样，避免重复发送和访客覆盖主机数据。
			if (server.isDedicated()) {
				PlayerData.captureAndSend(server, server.getPlayerManager().getPlayerList(), config);
			}
			PacketBatchCollector.flush();
		});

		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			PacketBatchCollector.discardPending();
			if (server.isDedicated()) {
				PlayerData.resetSampling();
			}
		});

		// 单人存档可以反复启停，硬件连接和线程池跟随整个 Java 进程。
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			SerialHandler.shutdown();
			NetworkHandler.shutdown();
			BleHandler.shutdown();
		}, "iocraft-transport-shutdown"));

		LOGGER.info("IO-Craft 模组加载完成！");
	}

	public static Identifier id(String path) {
		return Identifier.of(MOD_ID, path);
	}
}
