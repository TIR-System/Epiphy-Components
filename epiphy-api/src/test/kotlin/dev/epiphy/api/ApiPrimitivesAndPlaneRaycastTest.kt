// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api

import dev.epiphy.api.math.PlaneRayProjector
import dev.epiphy.api.math.PlaneRayProjector.BillboardMode
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.track.SceneTrackSpec
import dev.epiphy.api.track.SceneVarTrackState
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.track.TrackInterpolator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ApiPrimitivesAndPlaneRaycastTest {

    @Test
    fun `TrackInterpolator clamps long frame stalls to 100ms and drives lerp, trail, and impulse accurately`() {
        val interp = TrackInterpolator()
        interp.defineChannel(
            TrackInterpolator.ChannelState.lerp("hp_lerp", 200.0, TrackInterpolator.Easing.LINEAR, 1.0)
        )
        interp.defineChannel(
            TrackInterpolator.ChannelState.trail("hp_trail", 150.0, 1.0, 1.0)
        )
        interp.defineChannel(
            TrackInterpolator.ChannelState.impulse("hit_impulse", 300.0, 0.0)
        )

        interp.step(1000.0)
        interp.updateTarget("hp_lerp", 0.2)
        interp.updateTarget("hp_trail", 0.2)
        interp.updateTarget("hit_impulse", 0.2)
        assertTrue(interp.getValue("hit_impulse") > 0.4, "Impulse should trigger immediately on step change")

        // 模拟窗口失焦长达 5000ms：单步增量被钳制为 100ms，lerp(200ms) 仅推进一半，trail(150ms delay) 仍处于停顿期
        interp.step(6000.0)
        assertEquals(0.6, interp.getValue("hp_lerp"), 1e-4, "Stall must clamp dt to 100ms (50% of 200ms linear lerp)")
        assertEquals(1.0, interp.getValue("hp_trail"), 1e-4, "Trail must still hold during remaining 50ms of 150ms delay")

        // 再推进 100ms：lerp 抵达终点 0.2，trail 耗尽剩余 50ms 延迟并开始下降 0.05
        interp.step(6100.0)
        assertEquals(0.2, interp.getValue("hp_lerp"), 1e-4)
        assertEquals(0.95, interp.getValue("hp_trail"), 1e-4)
    }

    @Test
    fun `PlaneRayProjector resolves exact pixel coordinates on vertical, ground-flat, and rolled planes`() {
        // 1. 垂直告示牌：位于 (0, 2, 0)，观察者位于 (0, 2, 4) 朝 -Z 平视中心 -> 命中局部 (0, 0)
        val basisVert = PlaneRayProjector.computeBasis(
            BillboardMode.VERTICAL,
            0.0, 2.0, 0.0,
            0.0, 2.0, 4.0
        )
        val centerHit = PlaneRayProjector.intersectRay(
            0.0, 2.0, 4.0,
            0.0, 0.0, -1.0,
            0.0, 2.0, 0.0,
            basisVert,
            -64.0, 64.0,
            -32.0, 32.0,
            1.0 / 64.0
        )
        assertNotNull(centerHit)
        assertEquals(4.0, centerHit!!.distance, 1e-6)
        assertEquals(0.0, centerHit.localX, 1e-5)
        assertEquals(0.0, centerHit.localY, 1e-5)
        assertEquals(0.5, centerHit.normalizedU, 1e-5)
        assertEquals(0.5, centerHit.normalizedV, 1e-5)
        assertTrue(centerHit.frontFace)

        // 向观察者屏幕右下方偏移 (+0.5m 即 -X 方向 32px，-0.25m 即 -Y 方向 +16px)
        val offsetHit = PlaneRayProjector.intersectRay(
            -0.5, 1.75, 4.0,
            0.0, 0.0, -1.0,
            0.0, 2.0, 0.0,
            basisVert,
            -64.0, 64.0,
            -32.0, 32.0,
            1.0 / 64.0
        )
        assertNotNull(offsetHit)
        assertEquals(32.0, offsetHit!!.localX, 1e-4)
        assertEquals(16.0, offsetHit.localY, 1e-4)

        // 2. 地面平铺法阵（FIXED, pitch = -90° 法线朝 +Y）：从上方 (0, 5, 0) 垂直向下照射 (0, 1, 0)
        val groundBasis = PlaneRayProjector.computeBasis(
            BillboardMode.FIXED,
            0.0, 1.0, 0.0,
            0.0, 5.0, 0.0,
            0.0, -90.0, 0.0
        )
        val groundHit = PlaneRayProjector.intersectRay(
            0.0, 5.0, 0.0,
            0.0, -1.0, 0.0,
            0.0, 1.0, 0.0,
            groundBasis,
            -32.0, 32.0,
            -32.0, 32.0
        )
        assertNotNull(groundHit)
        assertEquals(4.0, groundHit!!.distance, 1e-6)
        assertTrue(groundHit.frontFace)

        // 单面模式下从地底向上照射背面应被拒绝
        val backHit = PlaneRayProjector.intersectRay(
            0.0, -2.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 1.0, 0.0,
            groundBasis,
            -32.0, 32.0,
            -32.0, 32.0,
            PlaneRayProjector.DEFAULT_BLOCKS_PER_PIXEL,
            64.0,
            false
        )
        assertNull(backHit)
    }

    @Test
    fun `EpiphyModuleRegistry tracks module presence and capabilities`() {
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = "epiphy_surface2d",
                displayName = "Epiphy Surface2D",
                version = "0.1.0-alpha.1",
                capabilities = setOf("surface2d.fbo", "surface2d.raycast")
            )
        )
        assertTrue(EpiphyModuleRegistry.isLoaded("EPIPHY_SURFACE2D"))
        assertTrue(EpiphyModuleRegistry.hasCapability("surface2d.raycast"))
        assertFalse(EpiphyModuleRegistry.hasCapability("nonexistent.cap"))
    }

    @Test
    fun `SceneVarTrackState fires IMPULSE track when text variable mutates`() {
        val state = SceneVarTrackState(
            initialVars = mapOf("bannerText" to SceneVarValue.Text("Phase 1")),
            initialSpecs = listOf(
                SceneTrackSpec(
                    channelName = "bannerFlash",
                    sourceVar = "bannerText",
                    mode = TrackInterpolator.Mode.IMPULSE,
                    durationMs = 240.0
                )
            )
        )
        assertEquals(0.0, state.tracks.getValue("bannerFlash"), 1e-6)
        assertFalse(state.applyVarPatch(mapOf("bannerText" to SceneVarValue.Text("Phase 1"))))
        assertTrue(state.applyVarPatch(mapOf("bannerText" to SceneVarValue.Text("Phase 2"))))
        assertTrue(state.tracks.getValue("bannerFlash") > 0.4)
    }
}
