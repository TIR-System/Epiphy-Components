// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client

import com.mojang.blaze3d.vertex.PoseStack
import dev.epiphy.client.audio.NativeAudioClientAccess
import dev.epiphy.client.util.PoseStackWatermark
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.mixin.client.PoseStackAccessor
import org.joml.Matrix4f
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.ArrayDeque
import java.util.Deque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * `epiphy-core` 客户端基础设施（矩阵栈水位线守卫、渲染异常熔断器与空间音频通道协调器）无头回归测试。
 */
class ClientSubsystemsRegressionTest {

    private class TrackedPoseStack : PoseStack(), PoseStackAccessor {
        private val realDeque: Deque<Pose> = ArrayDeque<Pose>().apply {
            addLast(super.last())
        }

        override fun pushPose() {
            val currentTop = realDeque.last
            val sub = PoseStack()
            sub.last().pose().set(currentTop.pose())
            sub.last().normal().set(currentTop.normal())
            realDeque.addLast(sub.last())
        }

        override fun popPose() {
            realDeque.removeLast()
        }

        override fun last(): Pose = realDeque.last

        override fun clear(): Boolean = realDeque.size == 1

        override fun translate(x: Float, y: Float, z: Float) {
            realDeque.last.pose().translate(x, y, z)
        }

        override fun `epiphy$getPoseDeque`(): Deque<Pose> = realDeque
    }

    @Test
    fun `PoseStackWatermark recovers from total stack depletion size 0 without throwing NoSuchElementException`() {
        val stack = TrackedPoseStack()
        stack.translate(12.5f, -4.0f, 3.0f)
        val expectedEntryMatrix = Matrix4f(stack.last().pose())

        val breaker = RenderFaultCircuitBreaker("TestMod", "PoseGuard", tripThreshold = 4, warnRateLimitMs = 0L)

        PoseStackWatermark.runGuarded(stack, breaker, "overflowCase") {
            repeat(4) { stack.pushPose() }
            stack.translate(999f, 999f, 999f)
            stack.popPose()
        }
        assertEquals(1, stack.`epiphy$getPoseDeque`().size)
        assertEquals(expectedEntryMatrix, stack.last().pose())
        assertEquals(1, breaker.consecutiveFailureCount)

        PoseStackWatermark.runGuarded(stack, breaker, "depletedToZeroCase") {
            stack.popPose()
            stack.popPose()
            assertEquals(0, stack.`epiphy$getPoseDeque`().size)
        }
        assertEquals(1, stack.`epiphy$getPoseDeque`().size)
        assertEquals(expectedEntryMatrix, stack.last().pose())
        assertEquals(2, breaker.consecutiveFailureCount)

        val okOverPop = PoseStackWatermark.runGuarded(stack, breaker, "overPopExceptionCase") {
            stack.popPose()
            stack.popPose()
            stack.popPose()
        }
        assertFalse(okOverPop)
        assertEquals(1, stack.`epiphy$getPoseDeque`().size)
        assertEquals(expectedEntryMatrix, stack.last().pose())

        stack.`epiphy$getPoseDeque`().clear()
        assertEquals(0, stack.`epiphy$getPoseDeque`().size)
        breaker.reset()
        assertTrue(PoseStackWatermark.runGuarded(stack, breaker, "preDepletedEntry") {
            stack.translate(1f, 2f, 3f)
        })
        assertEquals(1, stack.`epiphy$getPoseDeque`().size)

        assertThrows(StackOverflowError::class.java) {
            PoseStackWatermark.runGuarded(stack, breaker, "fatalErrorCase") {
                throw StackOverflowError("simulated stack overflow")
            }
        }

        repeat(4) {
            PoseStackWatermark.runGuarded(stack, breaker, "runtimeFailureCase") {
                throw IllegalStateException("boom")
            }
        }
        assertTrue(breaker.isTripped)
    }

    @Test
    fun `NativeAudioClientAccess keeps -1 stopped as a monotonic terminal state across repeated polls`() {
        val audioExecutor = Executors.newSingleThreadExecutor()
        try {
            val handleToken = Any()
            val latch = CountDownLatch(1)

            val firstPoll = NativeAudioClientAccess.coordinateChannelState(
                handleIdentity = handleToken,
                syncStoppedFlag = false,
                clampedAlGain = 0.8f,
                shouldPauseMute = false,
                forceUnpause = false
            ) { onAudioThread ->
                audioExecutor.execute {
                    onAudioThread(true, {}, {}, {})
                    latch.countDown()
                }
            }
            assertEquals(1, firstPoll)
            assertTrue(latch.await(2, TimeUnit.SECONDS))

            for (pollRound in 2..4) {
                val pollRes = NativeAudioClientAccess.coordinateChannelState(
                    handleIdentity = handleToken,
                    syncStoppedFlag = false,
                    clampedAlGain = 0.8f,
                    shouldPauseMute = false,
                    forceUnpause = false
                ) { _ -> }
                assertEquals(-1, pollRes, "Poll round #$pollRound must stay in monotonic stopped state -1")
            }
        } finally {
            audioExecutor.shutdownNow()
        }
    }
}
