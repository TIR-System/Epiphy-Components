// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.util;

import dev.epiphy.core.EpiphyRuntime;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 渲染与钩子分发路径通用的异常隔离与计数熔断器（纯 Java 17 实现）。
 *
 * 工作机制：
 * 1. 遇到 {@link VirtualMachineError}（如 `OutOfMemoryError`、`StackOverflowError`）、{@link LinkageError} 或 {@link ThreadDeath} 时直接向外重抛，不吞咽致命错误；
 * 2. 遇到普通运行期异常时累加连续失败计数与累计失败计数，并通过 `EpiphyLogEngine` 限频输出告警；
 * 3. 当连续失败次数达到 {@link #tripThreshold} 时将 {@link #isTripped()} 置为 `true` 并输出一条错误日志，后续调用直接跳过直至显式调用 {@link #reset()}（如资源包重载或重新绑定时）。
 *
 * 已知边界：
 * - 熔断粒度以单个 `RenderFaultCircuitBreaker` 实例为准；若多个独立监听器共用同一熔断器，任一监听器持续抛错均会触发该通道熔断。
 */
public final class RenderFaultCircuitBreaker {
    public final String module;
    public final String channelTag;
    public final int tripThreshold;
    private final long warnRateLimitMs;
    private final Runnable onTripCallback;

    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong totalFailures = new AtomicLong(0L);
    private final AtomicBoolean tripped = new AtomicBoolean(false);
    private volatile String lastErrorSummary;

    public RenderFaultCircuitBreaker(String module, String channelTag) {
        this(module, channelTag, 8, 5_000L, null);
    }

    public RenderFaultCircuitBreaker(String module, String channelTag, int tripThreshold) {
        this(module, channelTag, tripThreshold, 5_000L, null);
    }

    public RenderFaultCircuitBreaker(String module, String channelTag, int tripThreshold, long warnRateLimitMs) {
        this(module, channelTag, tripThreshold, warnRateLimitMs, null);
    }

    public RenderFaultCircuitBreaker(
        String module,
        String channelTag,
        int tripThreshold,
        long warnRateLimitMs,
        Runnable onTripCallback
    ) {
        if (tripThreshold < 1) {
            throw new IllegalArgumentException("tripThreshold must be >= 1, got " + tripThreshold);
        }
        this.module = module;
        this.channelTag = channelTag;
        this.tripThreshold = tripThreshold;
        this.warnRateLimitMs = warnRateLimitMs;
        this.onTripCallback = onTripCallback;
    }

    public String getModule() {
        return module;
    }

    public String getChannelTag() {
        return channelTag;
    }

    public int getTripThreshold() {
        return tripThreshold;
    }

    public String getLastErrorSummary() {
        return lastErrorSummary;
    }

    public boolean isTripped() {
        return tripped.get();
    }

    public long getTotalFailureCount() {
        return totalFailures.get();
    }

    public int getConsecutiveFailureCount() {
        return consecutiveFailures.get();
    }

    public void recordSuccess() {
        if (consecutiveFailures.get() != 0) {
            consecutiveFailures.set(0);
        }
    }

    public void recordFailure(Throwable throwable) {
        recordFailure(throwable, null);
    }

    public void recordFailure(Throwable throwable, String detailContext) {
        rethrowIfFatalJvmError(throwable);
        long total = totalFailures.incrementAndGet();
        int streak = consecutiveFailures.incrementAndGet();
        String ctxPrefix = (detailContext != null && !detailContext.isBlank()) ? "[" + detailContext + "] " : "";
        String msg = throwable.getMessage() != null ? throwable.getMessage() : "no message";
        String summary = ctxPrefix + throwable.getClass().getSimpleName() + ": " + msg;
        lastErrorSummary = summary;

        logWarnSafe(summary + " (streak=" + streak + "/" + tripThreshold + ", total=" + total + ")");

        if (streak >= tripThreshold && tripped.compareAndSet(false, true)) {
            logErrorSafe(
                "Circuit breaker tripped after " + streak
                    + " consecutive failures; channel suspended until reload/reset. Last error: " + summary
            );
            if (onTripCallback != null) {
                onTripCallback.run();
            }
        }
    }

    public void recordStructuralAnomaly(String anomalyMessage) {
        long total = totalFailures.incrementAndGet();
        int streak = consecutiveFailures.incrementAndGet();
        lastErrorSummary = anomalyMessage;
        logWarnSafe(anomalyMessage + " (streak=" + streak + "/" + tripThreshold + ", total=" + total + ")");
        if (streak >= tripThreshold && tripped.compareAndSet(false, true)) {
            logErrorSafe(
                "Circuit breaker tripped after " + streak
                    + " consecutive anomalies; channel suspended until reload/reset. Last anomaly: " + anomalyMessage
            );
            if (onTripCallback != null) {
                onTripCallback.run();
            }
        }
    }

    public void reset() {
        consecutiveFailures.set(0);
        tripped.set(false);
    }

    public boolean runGuarded(Runnable block) {
        return runGuarded(null, block);
    }

    public boolean runGuarded(String detailContext, Runnable block) {
        if (isTripped()) return false;
        try {
            block.run();
            recordSuccess();
            return true;
        } catch (Throwable t) {
            recordFailure(t, detailContext);
            return false;
        }
    }

    private void logWarnSafe(String msg) {
        try {
            EpiphyRuntime.INSTANCE.ensureInitialized(null);
            EpiphyRuntime.INSTANCE.getLogEngine().warn(module, channelTag, msg, warnRateLimitMs);
        } catch (Throwable ignored) {
            // 避免日志路径自身异常放大渲染故障
        }
    }

    private void logErrorSafe(String msg) {
        try {
            EpiphyRuntime.INSTANCE.ensureInitialized(null);
            EpiphyRuntime.INSTANCE.getLogEngine().error(module, channelTag + "/CircuitTripped", msg, null, 0L);
        } catch (Throwable ignored) {
            // 避免日志路径自身异常放大渲染故障
        }
    }

    public static void rethrowIfFatalJvmError(Throwable t) {
        if (t instanceof VirtualMachineError || t instanceof LinkageError || t instanceof ThreadDeath) {
            throw (Error) t;
        }
    }
}
