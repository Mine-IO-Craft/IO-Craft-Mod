package com.ble.mcbledevice.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 每个传输通道各有一个待发槽，控制指令不经过这里。 */
public final class LatestTelemetry {
    private static final Logger LOGGER = LoggerFactory.getLogger(LatestTelemetry.class);
    private final String name;
    private final Executor executor;
    private final BooleanSupplier ready;
    private final Consumer<List<byte[]>> writer;
    private List<byte[]> pending;
    private long sampledAt;
    private long overwritten;
    private long lastStart;
    private boolean scheduled;
    private boolean refresh;

    public LatestTelemetry(String name, Executor executor, BooleanSupplier ready, Consumer<List<byte[]>> writer) {
        this.name = name;
        this.executor = executor;
        this.ready = ready;
        this.writer = writer;
    }

    public synchronized void reset(boolean requestFresh) {
        pending = null;
        refresh = requestFresh;
    }

    public synchronized boolean needsRefresh() {
        return refresh;
    }

    public synchronized void offer(List<byte[]> frames, long now) {
        refresh = false;
        if (pending != null) {
            overwritten++;
        }
        pending = frames;
        sampledAt = now;
        if (!scheduled) {
            scheduled = true;
            executor.execute(this::sendOne);
        }
    }

    private void sendOne() {
        try {
            synchronized (this) {
                if (pending == null) {
                    return;
                }
            }
            // 重连可能耗时，完成后才取最新值。连接成功会清空旧槽并请求重新采样。
            if (!ready.getAsBoolean()) {
                synchronized (this) {
                    pending = null;
                }
                return;
            }
            List<byte[]> frames;
            long sampled;
            long replaced;
            synchronized (this) {
                frames = pending;
                pending = null;
                sampled = sampledAt;
                replaced = overwritten;
            }
            if (frames == null) {
                return;
            }
            long start = System.nanoTime();
            writer.accept(frames);
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("{} 周期间隔={}ms 帧={} 字节={} 排队={}ms 耗时={}ms 累计覆盖={} 待发={}",
                        name, lastStart == 0 ? 0 : (start - lastStart) / 1e6, frames.size(),
                        frames.stream().mapToInt(frame -> frame.length).sum(), (start - sampled) / 1e6,
                        (System.nanoTime() - start) / 1e6, replaced, pendingCount());
            }
            lastStart = start;
        } catch (RuntimeException e) {
            LOGGER.error("{} 周期发送异常", name, e);
        } finally {
            synchronized (this) {
                // 与 offer 共用锁，检查和交还调度权不可分割，避免漏唤醒。每轮让出执行线程。
                scheduled = pending != null;
                if (scheduled) {
                    executor.execute(this::sendOne);
                }
            }
        }
    }

    private synchronized int pendingCount() {
        return pending == null ? 0 : 1;
    }
}
