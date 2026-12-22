package com.ble.mcbledevice.client;

import com.ble.mcbledevice.blocks.ModBlockEntities;
import com.ble.mcbledevice.config.ConfigManager;
import com.ble.mcbledevice.data.PlayerData;
import com.ble.mcbledevice.client.render.McSenderBlockEntityRenderer;
import com.ble.mcbledevice.client.screen.McBleDeviceConfigScreen;
import com.ble.mcbledevice.menu.ModScreenHandlers;
import com.ble.mcbledevice.client.screen.Esp32S3ProtocolScreen;
import com.ble.mcbledevice.client.screen.McSenderProtocolScreen;
import com.ble.mcbledevice.client.screen.McSenderScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.BlockEntityRendererRegistry;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import java.util.List;
import net.minecraft.client.gui.screen.ingame.HandledScreens;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;


public class McBleDeviceClient implements ClientModInitializer {

    private static KeyBinding openConfigKey;

    @Override
    public void onInitializeClient() {

        BlockEntityRendererRegistry.register(ModBlockEntities.MC_SENDER, McSenderBlockEntityRenderer::new);

        HandledScreens.register(
                ModScreenHandlers.MC_SENDER_SCREEN_HANDLER,
                McSenderProtocolScreen::new
        );

        HandledScreens.register(
                ModScreenHandlers.ESP32_S3_SCREEN_HANDLER,
                Esp32S3ProtocolScreen::new
        );

        // 按 P 打开自定义设置页
        openConfigKey = KeyBindingHelper.registerKeyBinding(
                new KeyBinding(
                        "key.mcbledevice.config",
                        InputUtil.Type.KEYSYM,
                        GLFW.GLFW_KEY_P,
                        "category.mcbledevice"
                )
        );

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openConfigKey.wasPressed()) {
                if (client.currentScreen == null) {
                    client.setScreen(new McBleDeviceConfigScreen());
                }
            }
            if (client.world != null && client.player != null) {
                PlayerData.captureAndSend(client.world, List.of(client.player), ConfigManager.getConfig());
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> PlayerData.resetSampling());
    }
}
