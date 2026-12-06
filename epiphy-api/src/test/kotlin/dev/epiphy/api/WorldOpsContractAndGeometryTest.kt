// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api

import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.api.v7.V7ProgramRuntime
import dev.epiphy.api.world.WorldOpsGeometry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorldOpsContractAndGeometryTest {

    @Test
    fun `chunk column enumeration covers circle sorted by center distance without missed edges`() {
        val cols = WorldOpsGeometry.enumerateChunkColumns(0.0, 0.0, 48.0, 24.0, false)
        assertTrue(cols.size >= 25, "Expected at least 25 chunk columns for r=48, got ${cols.size}")
        for (i in 1 until cols.size) {
            assertTrue(cols[i - 1].centerDistSq <= cols[i].centerDistSq, "Columns must be sorted nearest-first")
        }
        val rimOnly = WorldOpsGeometry.enumerateChunkColumns(0.0, 0.0, 48.0, 24.0, true)
        assertTrue(rimOnly.isNotEmpty() && rimOnly.size < cols.size)
        assertTrue(rimOnly.all { it.isRim })
    }

    @Test
    fun `ring sampling deduplicates packed coordinates and keeps points within expected radius band`() {
        val ring = WorldOpsGeometry.sampleRingColumns(100, -50, 24.0, 2)
        assertTrue(ring.isNotEmpty() && ring.size % 2 == 0)
        val unique = HashSet<Long>()
        var i = 0
        while (i < ring.size) {
            val x = ring[i]
            val z = ring[i + 1]
            assertTrue(unique.add(WorldOpsGeometry.packXZ(x, z)), "Duplicate coordinate ($x,$z)")
            val dist = kotlin.math.hypot((x - 100).toDouble(), (z + 50).toDouble())
            assertTrue(dist in 22.0..27.5, "Point ($x,$z) dist=$dist outside expected ring band")
            i += 2
        }
    }

    @Test
    fun `volume shapes evaluate sphere shell upper-cylinder-lower-hemisphere and crater boundaries accurately`() {
        assertTrue(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.SPHERE, 3.0, 4.0, 0.0, 5.0, 0.0, 5.0, 0.0))
        assertFalse(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.SPHERE, 4.0, 4.0, 0.0, 5.0, 0.0, 5.0, 0.0))

        assertFalse(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.SHELL, 0.0, 0.0, 0.0, 10.0, 8.0, 10.0, 0.0))
        assertTrue(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.SHELL, 9.0, 0.0, 0.0, 10.0, 8.0, 10.0, 0.0))

        // 上柱下球：柱底以上按水平半径截断，柱底以下按半球收敛
        assertTrue(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE, 9.5, 40.0, 0.0, 10.0, 0.0, 10.0, -5.0))
        assertFalse(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE, 9.5, -12.0, 0.0, 10.0, 0.0, 10.0, -5.0))

        // 抛物线弹坑：中心最深，边缘变浅
        assertTrue(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.CRATER, 0.0, -7.5, 0.0, 10.0, 0.0, 8.0, 0.0))
        assertFalse(WorldOpsGeometry.isPointInsideVolume(WorldOpsGeometry.VolumeShape.CRATER, 9.0, -5.0, 0.0, 10.0, 0.0, 8.0, 0.0))
    }

    @Test
    fun `V7 world ops capability validates dimensions and required structure field`() {
        val manifest = V7ProgramParser.parseUntrusted(
            mapOf(
                "format" to 7,
                "owner" to "test_pack",
                "programId" to "worldops_demo",
                "run" to listOf(
                    mapOf(
                        "on" to V7Capability.WORLD_OPS.id,
                        "op" to "purge_fluid",
                        "params" to mapOf("radius" to "32 block", "padding" to "8 block", "sweepInterval" to "15 tick")
                    ),
                    mapOf(
                        "on" to V7Capability.WORLD_OPS.id,
                        "op" to "place_structure",
                        "params" to mapOf("structure" to "minecraft:igloo/top")
                    )
                )
            )
        )
        val rt = V7ProgramRuntime(
            catalog = object : dev.epiphy.api.v7.V7CapabilityCatalog {
                override fun supportedMajors(capabilityId: String): Set<Int> =
                    if (capabilityId == V7Capability.WORLD_OPS.id) setOf(1) else emptySet()

                override fun providerModuleId(capabilityId: String): String? =
                    if (capabilityId == V7Capability.WORLD_OPS.id) V7Capability.WORLD_OPS.ownerModId else null
            }
        )
        val report = rt.validateBatch(listOf(manifest))
        assertTrue(report.valid, "Expected valid world.ops manifest, got errors=${report.errors}")
        assertEquals(2, report.runtimeTemplateCount)

        val badStruct = V7ProgramParser.parseUntrusted(
            mapOf(
                "format" to 7,
                "owner" to "test_pack",
                "programId" to "worldops_bad_struct",
                "run" to listOf(
                    mapOf(
                        "on" to V7Capability.WORLD_OPS.id,
                        "op" to "place_structure",
                        "params" to mapOf("rotation" to "90")
                    )
                )
            )
        )
        val badReport = rt.validateBatch(listOf(badStruct))
        assertFalse(badReport.valid, "place_structure without structure/template must fail validation")
    }
}
