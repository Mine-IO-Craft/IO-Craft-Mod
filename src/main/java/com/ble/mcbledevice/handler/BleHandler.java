package com.ble.mcbledevice.handler;

import com.ble.mcbledevice.entity.Protocol;
import com.ble.mcbledevice.tools.PacketPacker;
import com.ble.mcbledevice.tools.LatestTelemetry;
import org.simplejavable.Adapter;
import org.simplejavable.BluetoothUUID;
import org.simplejavable.Characteristic;
import org.simplejavable.Peripheral;
import org.simplejavable.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * BLE 连接处理器（基于 SimpleJavaBLE / SimpleBLE）。
 * 与串口一致：默认不自动连接，需要用户在配置页手动扫描并连接。
 *
 * 线程模型：SimpleBLE 的 Peripheral 对象不是线程安全的，因此所有 native 调用
 * （连接、断开、写入、状态查询）都只在单线程 executor 内执行；
 * 游戏/渲染线程调用 sendFrames / isConnected 只读写 volatile 状态，绝不触碰 native。
 *
 * 发送：硬件控制走批次投递，周期玩家/世界数据按快照合包，
 * 两者都在 executor 内按 min(244, MTU-3) 分块并保证不拆分数据段。
 *
 * GATT：周期玩家/世界数据走 FFF0，方块和手持物品的硬件控制走 FFE0。
 */
public class BleHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(BleHandler.class);

    private enum Channel {
        TELEMETRY("fff0", "fff1", "fff2"),
        CONTROL("ffe0", "ffe1", "ffe2");

        final String serviceId;
        final String writeId;
        final String replyId;
        final BluetoothUUID service;
        final BluetoothUUID write;
        final BluetoothUUID reply;
        volatile Boolean writeCommand;
        boolean subscribed;
        volatile String lastReply = "";

        Channel(String serviceId, String writeId, String replyId) {
            this.serviceId = serviceId;
            this.writeId = writeId;
            this.replyId = replyId;
            service = bluetoothUuid(serviceId);
            write = bluetoothUuid(writeId);
            reply = bluetoothUuid(replyId);
        }
    }

    private static BluetoothUUID bluetoothUuid(String shortId) {
        return new BluetoothUUID("0000" + shortId + "-0000-1000-8000-00805f9b34fb");
    }

    private static final int SCAN_TIMEOUT_MS = 5000;
    private static final int CONNECT_TIMEOUT_MS = 15000;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mcbledevice-ble");
        t.setDaemon(true);
        return t;
    });

    // 初始化 / 可用性状态
    private static final AtomicBoolean initialized = new AtomicBoolean(false);
    private static final AtomicBoolean bleAvailable = new AtomicBoolean(false);
    private static volatile String adapterInfo = "";
    private static volatile String initError = "";

    // 连接状态（volatile，只在 executor 线程或 native 回调中更新；游戏线程只读）
    private static volatile Adapter adapter;
    private static final AtomicReference<Peripheral> currentPeripheral = new AtomicReference<>();
    private static final AtomicBoolean bleEnabled = new AtomicBoolean(false);
    private static volatile boolean bleConnected = false;
    private static volatile String currentDeviceLabel = "";

    // 扫描状态
    private static final AtomicBoolean scanning = new AtomicBoolean(false);
    private static final List<Peripheral> scanResults = new CopyOnWriteArrayList<>();
    private static volatile String scanStatus = "";

    // 发送统计（按“协议帧”计数，便于与抓包对照；块数单独统计）
    private static final AtomicLong statFramesSent = new AtomicLong();
    private static final AtomicLong statFramesDropped = new AtomicLong();
    private static final AtomicLong statFramesFailed = new AtomicLong();
    private static final AtomicLong statChunksSent = new AtomicLong();
    private static long lastWarnTime = 0;

    /**
     * 初始化 BLE 模块（模组启动时调用）。
     * 只探测适配器，不自动连接、不自动扫描。
     */
    public static void initialize() {
        if (initialized.getAndSet(true)) {
            return;
        }
        executor.submit(BleHandler::initInternal);
    }

    private static void initInternal() {
        try {
            List<Adapter> adapters = Adapter.getAdapters();
            if (adapters.isEmpty()) {
                adapterInfo = "未找到蓝牙适配器";
                LOGGER.warn("[BLE] 未找到蓝牙适配器");
                return;
            }
            adapter = adapters.get(0);
            adapterInfo = adapter.getIdentifier() + " [" + adapter.getAddress() + "]";
            bleAvailable.set(true);
            LOGGER.info("[BLE] 模块初始化完成，适配器: {}", adapterInfo);
        } catch (Throwable t) {
            bleAvailable.set(false);
            initError = t.getMessage() == null ? t.toString() : t.getMessage();
            LOGGER.error("[BLE] 模块初始化失败（可能当前系统不支持 BLE 或 native 库加载失败）", t);
        }
    }

    public static boolean isAvailable() {
        return bleAvailable.get();
    }

    public static String getAdapterInfo() {
        return adapterInfo;
    }

    public static String getInitError() {
        return initError;
    }

    /** 系统蓝牙开关状态（供界面显示） */
    public static String getBluetoothStateText() {
        if (!bleAvailable.get()) {
            return "不可用";
        }
        try {
            return Adapter.isBluetoothEnabled() ? "已开启" : "未开启";
        } catch (Exception e) {
            return "未知";
        }
    }

    /** 用户是否手动开启了 BLE（用于是否自动重连的开关判断） */
    public static boolean isEnabled() {
        return bleEnabled.get();
    }

    /** 当前连接状态（volatile 缓存，不触发 native，可在任意线程调用） */
    public static boolean isConnected() {
        return bleConnected;
    }

    public static boolean isScanning() {
        return scanning.get();
    }

    public static String getScanStatus() {
        return scanStatus;
    }

    public static String getTelemetryReply() {
        if (!bleConnected) {
            return "";
        }
        if (Channel.TELEMETRY.writeCommand == null) {
            return "FFF1 不可写";
        }
        String reply = Channel.TELEMETRY.lastReply;
        return reply.isEmpty() ? "FFF1 就绪，等待 FFF2 回执" : reply;
    }

    public static String getControlReply() {
        return Channel.CONTROL.lastReply;
    }

    /** 当前设备显示名（缓存，不触发 native） */
    public static String getCurrentDeviceLabel() {
        return currentDeviceLabel;
    }

    /** 发送统计：成功写出的协议帧数 */
    public static long getStatSent() {
        return statFramesSent.get();
    }

    /** 发送统计：因未启用/连接不可用被丢弃的协议帧数 */
    public static long getStatDropped() {
        return statFramesDropped.get();
    }

    /** 发送统计：写入失败或超限的协议帧数 */
    public static long getStatFailed() {
        return statFramesFailed.get();
    }

    /** 发送统计：实际执行的 BLE 写入次数（块数） */
    public static long getStatChunksSent() {
        return statChunksSent.get();
    }

    /** 界面用：最近一次扫描结果（不可修改） */
    public static List<Peripheral> getScanResults() {
        return Collections.unmodifiableList(new ArrayList<>(scanResults));
    }

    private static boolean ensureReady() {
        if (!initialized.get()) {
            initialize();
        }
        if (!bleAvailable.get()) {
            scanStatus = "BLE 不可用" + (initError.isEmpty() ? "" : ": " + initError);
            return false;
        }
        return true;
    }

    /**
     * 开始扫描（后台线程，不阻塞渲染/游戏线程）。
     */
    public static void startScan() {
        if (!ensureReady()) {
            return;
        }
        if (scanning.get()) {
            scanStatus = "正在扫描中，请稍候...";
            return;
        }
        scanning.set(true);
        scanResults.clear();
        scanStatus = "正在扫描 " + (SCAN_TIMEOUT_MS / 1000) + " 秒...";
        executor.submit(() -> {
            try {
                adapter.scanFor(SCAN_TIMEOUT_MS);
                List<Peripheral> results = adapter.scanGetResults();
                scanResults.clear();
                scanResults.addAll(results);
                scanStatus = "扫描完成，发现 " + results.size() + " 个设备";
                LOGGER.info("[BLE] 扫描完成，发现 {} 个设备", results.size());
            } catch (Exception e) {
                scanStatus = "扫描失败: " + e.getMessage();
                LOGGER.error("[BLE] 扫描失败", e);
            } finally {
                scanning.set(false);
            }
        });
    }

    /**
     * 停止扫描。
     * 注意：scanFor 是阻塞在后台线程的，scanStop 必须直接调用（不能提交到同一线程池）。
     */
    public static void stopScan() {
        Adapter a = adapter;
        if (a != null && scanning.get()) {
            try {
                a.scanStop();
                scanStatus = "已停止扫描";
            } catch (Exception e) {
                LOGGER.warn("[BLE] 停止扫描异常: {}", e.getMessage());
            }
        } else if (!scanning.get()) {
            scanStatus = "当前没有正在进行的扫描";
        }
    }

    /**
     * 连接扫描结果中第 index 个设备（后台线程）。
     */
    public static void connect(int index) {
        if (!ensureReady()) {
            return;
        }
        if (index < 0 || index >= scanResults.size()) {
            scanStatus = "请先扫描并选择设备";
            return;
        }
        Peripheral target = scanResults.get(index);
        bleEnabled.set(true);
        executor.submit(() -> doConnect(target));
    }

    private static void doConnect(Peripheral target) {
        TELEMETRY.reset(false);
        Peripheral old = currentPeripheral.getAndSet(null);
        if (old != null) {
            try {
                if (old.isConnected()) {
                    unsubscribeReplies(old);
                    old.disconnect();
                }
            } catch (Exception ignored) {}
        }
        bleConnected = false;
        currentDeviceLabel = "";

        for (Channel channel : Channel.values()) {
            channel.writeCommand = null;
            channel.subscribed = false;
            channel.lastReply = "";
        }

        try {
            scanStatus = "正在连接 " + target.getIdentifier() + " ...";
            target.connect();

            long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
            while (!target.isConnected() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }

            if (!target.isConnected()) {
                scanStatus = "连接失败: " + target.getIdentifier();
                LOGGER.error("[BLE] 连接失败: {}", target.getIdentifier());
                bleEnabled.set(false);
                return;
            }

            currentPeripheral.set(target);
            currentDeviceLabel = target.getIdentifier() + " [" + target.getAddress() + "]";
            target.setEventListener(new Peripheral.EventListener() {
                @Override
                public void onDisconnected() {
                    if (currentPeripheral.get() != target) {
                        return;
                    }
                    bleEnabled.set(false);
                    bleConnected = false;
                    TELEMETRY.reset(false);
                    currentDeviceLabel = "";
                    scanStatus = "设备已断开: " + target.getIdentifier();
                    LOGGER.info("[BLE] 设备已断开: {}", target.getIdentifier());
                }
            });

            configureServices(target);
            bleConnected = target.isConnected();
            if (!bleConnected) {
                return;
            }
            bleEnabled.set(true);
            TELEMETRY.reset(true);
            scanStatus = "已连接: " + target.getIdentifier() + " [" + target.getAddress() + "]";
            LOGGER.info("[BLE] 已连接: {} [{}] MTU={}（单次写入上限 {} 字节）",
                    target.getIdentifier(), target.getAddress(), target.getMtu(), blePayloadLimit(target));
        } catch (Exception e) {
            bleEnabled.set(false);
            bleConnected = false;
            currentDeviceLabel = "";
            scanStatus = "连接异常: " + e.getMessage();
            LOGGER.error("[BLE] 连接异常", e);
        }
    }

    private static void configureServices(Peripheral peripheral) {
        List<Service> services = peripheral.services();
        for (Channel channel : Channel.values()) {
            try {
                for (Service service : services) {
                    if (uuidEquals(service.uuid(), channel.serviceId)) {
                        configureChannel(peripheral, channel, service);
                        break;
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("[BLE] 服务 {} 配置失败", channel.serviceId, e);
            }
            if (channel.writeCommand == null) {
                LOGGER.warn("[BLE] 写入特征 {} 未就绪", channel.writeId);
            }
            if (!channel.subscribed) {
                LOGGER.warn("[BLE] 回传特征 {} 未就绪", channel.replyId);
            }
        }
    }

    private static void configureChannel(Peripheral peripheral, Channel channel, Service service) {
        List<Characteristic> characteristics = service.characteristics();
        for (Characteristic characteristic : characteristics) {
            if (uuidEquals(characteristic.uuid(), channel.writeId)) {
                if (characteristic.canWriteCommand()) {
                    channel.writeCommand = true;
                } else if (characteristic.canWriteRequest()) {
                    channel.writeCommand = false;
                }
                break;
            }
        }
        for (Characteristic characteristic : characteristics) {
            if (!uuidEquals(characteristic.uuid(), channel.replyId)) {
                continue;
            }
            if (characteristic.canNotify()) {
                peripheral.notify(channel.service, channel.reply, data -> onReply(peripheral, channel, data));
                channel.subscribed = true;
            } else if (characteristic.canIndicate()) {
                peripheral.indicate(channel.service, channel.reply, data -> onReply(peripheral, channel, data));
                channel.subscribed = true;
            }
            break;
        }
    }

    private static void unsubscribeReplies(Peripheral peripheral) {
        for (Channel channel : Channel.values()) {
            if (channel.subscribed) {
                try {
                    peripheral.unsubscribe(channel.service, channel.reply);
                } catch (Exception e) {
                    LOGGER.debug("[BLE] 取消订阅 {} 失败", channel.replyId, e);
                }
                channel.subscribed = false;
            }
        }
    }

    /**
     * 手动断开 BLE。
     */
    public static void disconnect() {
        TELEMETRY.reset(false);
        bleEnabled.set(false);
        executor.submit(() -> {
            Peripheral p = currentPeripheral.getAndSet(null);
            bleEnabled.set(false);
            bleConnected = false;
            currentDeviceLabel = "";
            if (p == null) {
                scanStatus = "当前未连接设备";
                return;
            }
            try {
                if (p.isConnected()) {
                    unsubscribeReplies(p);
                    p.disconnect();
                }
            } catch (Exception e) {
                LOGGER.error("[BLE] 断开异常", e);
            }
            scanStatus = "已断开";
            LOGGER.info("[BLE] 已手动断开");
        });
    }

    public static final LatestTelemetry TELEMETRY = new LatestTelemetry(
            "BLE", executor, () -> bleConnected && bleEnabled.get(),
            frames -> deliverInternal(Channel.TELEMETRY, frames));

    /**
     * 方块与手持物品都能编辑模块 ID。按固件接受的模块拆分批次，
     * 避免一帧写错服务导致固件拒收同次写入的其他帧。
     */
    public static void sendFrames(List<byte[]> frames) {
        if (!bleEnabled.get()) {
            statFramesDropped.addAndGet(frames.size());
            return;
        }
        List<byte[]> telemetry = new ArrayList<>();
        List<byte[]> control = new ArrayList<>();
        for (byte[] frame : frames) {
            switch (frame[0] & 0xFF) {
                case Protocol.MODULE_MCDATA -> telemetry.add(frame);
                case 0x00, 0x01, 0x03, 0x04, 0x05, 0x06, 0x10 -> control.add(frame);
                default -> {
                    statFramesDropped.incrementAndGet();
                    LOGGER.debug("[BLE] 固件未为模块 {} 分配 GATT 通道", frame[0] & 0xFF);
                }
            }
        }
        if (!telemetry.isEmpty()) {
            deliver(Channel.TELEMETRY, telemetry);
        }
        if (!control.isEmpty()) {
            deliver(Channel.CONTROL, control);
        }
    }

    private record QueuedWrite(Peripheral target, Channel channel, PacketPacker.Chunk chunk) {}

    // 仅 BLE 工作线程访问。控制块按入队顺序逐块发送，每块完成后让周期快照有机会执行。
    private static final ArrayDeque<QueuedWrite> writes = new ArrayDeque<>();

    private static void deliver(Channel channel, List<byte[]> frames) {
        Peripheral target = currentPeripheral.get();
        executor.execute(() -> {
            if (target == null || target != currentPeripheral.get() || !bleConnected) {
                statFramesDropped.addAndGet(frames.size());
                return;
            }
            boolean idle = writes.isEmpty();
            for (PacketPacker.Chunk chunk : PacketPacker.pack(frames, blePayloadLimit(target))) {
                writes.addLast(new QueuedWrite(target, channel, chunk));
            }
            if (idle && !writes.isEmpty()) {
                executor.execute(BleHandler::writeNext);
            }
        });
    }

    private static void writeNext() {
        QueuedWrite next = writes.removeFirst();
        try {
            if (next.target() == currentPeripheral.get() && bleConnected && bleEnabled.get()) {
                writeChunk(next.target(), next.channel(), next.chunk());
            } else {
                statFramesDropped.addAndGet(next.chunk().frameCount);
            }
        } finally {
            if (!writes.isEmpty()) {
                executor.execute(BleHandler::writeNext);
            }
        }
    }

    private static void deliverInternal(Channel channel, List<byte[]> frames) {
        int frameCount = frames.size();
        if (frameCount == 0) {
            return;
        }
        if (!bleEnabled.get()) {
            statFramesDropped.addAndGet(frameCount);
            return; // 未启用 BLE：静默忽略（与旧行为一致）
        }
        Peripheral p = currentPeripheral.get();
        if (p == null || !bleConnected) {
            statFramesDropped.addAndGet(frameCount);
            warnThrottled("[BLE] 连接不可用，{} 帧已丢弃（帧 ok={} drop={} fail={}）",
                    frameCount, statFramesSent.get(), statFramesDropped.get(), statFramesFailed.get());
            return;
        }

        for (PacketPacker.Chunk chunk : PacketPacker.pack(frames, blePayloadLimit(p))) {
            if (!writeChunk(p, channel, chunk)) {
                break;
            }
        }
    }

    private static boolean writeChunk(Peripheral p, Channel channel, PacketPacker.Chunk chunk) {
        Boolean writeCommand = channel.writeCommand;
        if (writeCommand == null || chunk.oversized) {
            statFramesDropped.addAndGet(chunk.frameCount);
            warnThrottled("[BLE] {} 不可写或单帧超限，丢弃 {} 帧", channel.writeId, chunk.frameCount);
            return false;
        }
        try {
            long start = System.nanoTime();
            if (writeCommand) {
                p.writeCommand(channel.service, channel.write, chunk.data);
            } else {
                p.writeRequest(channel.service, channel.write, chunk.data);
            }
            statChunksSent.incrementAndGet();
            statFramesSent.addAndGet(chunk.frameCount);
            LOGGER.debug("[BLE] {} 写入 {} 帧 {} 字节，耗时={}ms，控制队列={}",
                    channel.writeId, chunk.frameCount, chunk.data.length,
                    (System.nanoTime() - start) / 1e6, writes.size());
            return true;
        } catch (Exception e) {
            statFramesFailed.addAndGet(chunk.frameCount);
            warnThrottled("[BLE] {} 写入失败: {}", channel.writeId, e.getMessage());
            return false;
        }
    }

    /** BLE 单次写入上限：固件 244 字节 与 (MTU-3) 取小 */
    private static int blePayloadLimit(Peripheral p) {
        int limit = PacketPacker.DEFAULT_MAX_CHUNK;
        try {
            int mtu = p.getMtu();
            if (mtu > 3) {
                limit = Math.min(PacketPacker.DEFAULT_MAX_CHUNK, mtu - 3);
            }
        } catch (Exception ignored) {
        }
        return limit;
    }

    /** 丢弃/异常提示的限流日志：至少间隔 5 秒打一条，避免刷屏 */
    private static void warnThrottled(String format, Object... args) {
        long now = System.currentTimeMillis();
        if (now - lastWarnTime > 5000) {
            lastWarnTime = now;
            LOGGER.warn(format, args);
        }
    }

    private static void onReply(Peripheral peripheral, Channel channel, byte[] data) {
        if (currentPeripheral.get() != peripheral || data == null) {
            return;
        }
        if (data.length != 3) {
            LOGGER.debug("[BLE] {} 收到 {} 字节回传，预期 3 字节", channel.replyId, data.length);
            return;
        }
        channel.lastReply = String.format("%s %02X/%02X 已接收 %d 帧",
                channel.replyId.toUpperCase(Locale.ROOT), data[0] & 0xFF, data[1] & 0xFF, data[2] & 0xFF);
        LOGGER.debug("[BLE] {}", channel.lastReply);
    }

    /**
     * UUID 比较：兼容 16 位短格式与标准 128 位格式。
     */
    private static boolean uuidEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        String na = normalizeUuid(a);
        String nb = normalizeUuid(b);
        return na.equals(nb);
    }

    private static String normalizeUuid(String uuid) {
        String s = uuid.trim().toLowerCase(Locale.ROOT).replace("-", "");
        if (s.length() == 32 && s.startsWith("0000")
                && s.substring(8).equals("00001000800000805f9b34fb")) {
            return s.substring(4, 8);
        }
        return s;
    }

    /**
     * 释放资源（模组卸载/游戏关闭时调用）。
     * 同步断开连接（不依赖队列执行），随后关闭线程池。
     */
    public static void shutdown() {
        bleEnabled.set(false);
        bleConnected = false;
        currentDeviceLabel = "";
        Peripheral p = currentPeripheral.get();
        if (p != null) {
            try {
                if (p.isConnected()) {
                    unsubscribeReplies(p);
                    p.disconnect();
                    LOGGER.info("[BLE] 已断开连接");
                }
            } catch (Exception e) {
                LOGGER.error("[BLE] 关闭时断开异常", e);
            }
            currentPeripheral.set(null);
        }
        executor.shutdownNow();
    }
}