// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api

import dev.epiphy.api.cache.BoundedCache
import dev.epiphy.api.cache.EvictionPolicy
import dev.epiphy.api.i18n.BusTextCatalog
import dev.epiphy.api.io.BinaryWire
import dev.epiphy.api.math.DeterministicHash
import dev.epiphy.api.math.FloatPair
import dev.epiphy.api.math.SphereClusterMerger
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.api.v7.V7Values
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class V7ProtocolAndPrimitivesTest {

    @Test
    fun `EpiphyProtocolSpec enforces at most 2 official aliases per canonical field and strips aliases at boundary`() {
        val envByCanonical = EpiphyProtocolSpec.OFFICIAL_ENVELOPE_ALIASES.entries.groupBy({ it.value }, { it.key })
        for ((canonical, aliases) in envByCanonical) {
            assertTrue(
                aliases.size <= 2,
                "Canonical envelope field '$canonical' exceeds max 2 official aliases: $aliases"
            )
        }

        val nodeByCanonical = EpiphyProtocolSpec.OFFICIAL_NODE_ALIASES.entries.groupBy({ it.value }, { it.key })
        for ((canonical, aliases) in nodeByCanonical) {
            assertTrue(
                aliases.size <= 2,
                "Canonical node field '$canonical' exceeds max 2 official aliases: $aliases"
            )
        }

        assertFalse(EpiphyProtocolSpec.OFFICIAL_ENVELOPE_ALIASES.containsKey("msg"))
        assertFalse(EpiphyProtocolSpec.OFFICIAL_ENVELOPE_ALIASES.containsKey("slot"))

        val normalized = EpiphyProtocolSpec.normalizeEnvelopeMap(
            mapOf(
                "act" to "patch",
                "carrier" to "world_plane",
                "id" to "reactor_1",
                "ns" to "facility",
                "zIndex" to 75,
                "layers" to listOf(mapOf("kind" to "rect", "tint" to 0xFF00FF))
            )
        )
        assertEquals("patch", normalized["action"])
        assertEquals("world_plane", normalized["surface"])
        assertEquals("reactor_1", normalized["slotId"])
        assertEquals("facility", normalized["namespace"])
        assertEquals(75, normalized["renderPriority"])
        assertFalse(normalized.containsKey("act"))
        assertFalse(normalized.containsKey("carrier"))

        val conflict = EpiphyProtocolSpec.normalizeEnvelopeMap(mapOf("action" to "push", "act" to "clear"))
        assertEquals("push", conflict["action"])
        assertFalse(conflict.containsKey("act"))

        val normNode = EpiphyProtocolSpec.normalizeNodeMap(
            mapOf(
                "kind" to "group",
                "items" to listOf(mapOf("kind" to "sprite", "tex" to "epiphy:textures/effect/star_flare.png"))
            )
        )
        assertEquals("group", normNode["type"])
        val child0 = (normNode["children"] as List<*>)[0] as Map<*, *>
        assertEquals("sprite", child0["type"])
        assertEquals("epiphy:textures/effect/star_flare.png", child0["texture"])
    }

    @Test
    fun `BusTextCatalog merges per-component bundles, falls back to baseline locale, detects conflicts, and revokes owners`() {
        val catalog = BusTextCatalog()
        catalog.registerDirectEntries(
            "epiphy",
            "en_us",
            mapOf("epiphy.command.ok" to "Core ready (%s)")
        )
        catalog.registerDirectEntries(
            "epiphy",
            "zh_cn",
            mapOf("epiphy.command.ok" to "核心已就绪 (%s)")
        )
        catalog.registerDirectEntries(
            "epiphy_fx3d",
            "en_us",
            mapOf("epiphy_fx3d.status" to "FX3D active: %d")
        )

        assertEquals("Core ready (v7)", catalog.translate("en_us", "epiphy.command.ok", "v7"))
        assertEquals("核心已就绪 (v7)", catalog.translate("zh_cn", "epiphy.command.ok", "v7"))
        // zh_cn 缺失时回退到 en_us 基准词条
        assertEquals("FX3D active: 3", catalog.translate("zh_cn", "epiphy_fx3d.status", 3))
        assertEquals(listOf("missing_in_zh_cn:epiphy_fx3d.status"), catalog.auditLocaleSymmetry("epiphy_fx3d", "zh_cn"))

        // 跨模块重复键不覆盖先注册方并记录冲突
        catalog.registerDirectEntries("epiphy_surface2d", "en_us", mapOf("epiphy.command.ok" to "Hijacked"))
        assertEquals("Core ready (v7)", catalog.translate("en_us", "epiphy.command.ok", "v7"))
        assertEquals(1, catalog.conflictsSnapshot().size)

        // 卸载模块后词条即时移除
        assertTrue(catalog.revokeOwner("epiphy_fx3d") > 0)
        assertFalse(catalog.hasKey("epiphy_fx3d.status"))
    }

    @Test
    fun `BinaryWire preserves surrogate pairs on truncation and sanitizes non-finite floats`() {
        val emoji = "\uD83D\uDE80" // 2 chars surrogate pair
        val text = "AB${emoji}CD"
        // 截断在 3 个 char 处不应留下孤立高代理项，应回退到码点边界长度 2 ("AB")
        assertEquals("AB", BinaryWire.truncateAtCodePointBoundary(text, 3))
        assertEquals("AB$emoji", BinaryWire.truncateAtCodePointBoundary(text, 4))

        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { out ->
            BinaryWire.writeBoundedUtf8(out, text, 4)
            BinaryWire.writeFiniteFloat(out, Float.NaN, 1.5f)
            BinaryWire.writeFiniteDouble(out, Double.POSITIVE_INFINITY, -4.25)
        }
        DataInputStream(ByteArrayInputStream(bos.toByteArray())).use { inp ->
            assertEquals("AB$emoji", BinaryWire.readBoundedUtf8(inp, 64))
            assertEquals(1.5f, BinaryWire.readFiniteFloat(inp, 0f), 1e-6f)
            assertEquals(-4.25, BinaryWire.readFiniteDouble(inp, 0.0), 1e-9)
        }
    }

    @Test
    fun `SphereClusterMerger groups overlapping spheres and elects earliest-seq leader deterministically`() {
        val nodes = listOf(
            SphereClusterMerger.SphereNode("b_second", 10.0, 64.0, 10.0, 8.0, 20L),
            SphereClusterMerger.SphereNode("a_first", 14.0, 64.0, 10.0, 8.0, 5L),
            SphereClusterMerger.SphereNode("c_isolated", 100.0, 64.0, 100.0, 6.0, 9L)
        )
        val clusters = SphereClusterMerger.mergeClusters(nodes)
        assertEquals(2, clusters.size)
        val merged = clusters.first { it.members().size == 2 }
        assertEquals("a_first", merged.leader()) // seq=5L < 20L
        assertEquals(2.0, merged.minX(), 1e-6)
        assertEquals(22.0, merged.maxX(), 1e-6)
    }

    @Test
    fun `FloatPair bit-packing, DeterministicHash range, and PureDataGuard unit context operate without boxing bugs`() {
        val pairs = listOf(
            0.0f to -0.0f,
            -128.5f to 4096.25f,
            Float.MIN_VALUE to -Float.MIN_VALUE
        )
        for ((a, b) in pairs) {
            val packed = FloatPair.of(a, b)
            assertEquals(a, packed.first, 0.0f)
            assertEquals(b, packed.second, 0.0f)
        }

        for (s in -50L..50L) {
            val u = DeterministicHash.hashUnitFloat(s)
            val sg = DeterministicHash.hashSignedFloat(s)
            assertTrue(u in 0.0f..1.0f)
            assertTrue(sg in -1.0f..1.0f)
        }

        // 显式单位上下文测试：即便像素值为 1.0（小于 1.5），在 PX_64 上下文中也精确换算为 1/64 而非被误判为归一化值
        val px64Ctx = V7UnitContext(itemLengthUnit = V7UnitContext.ItemLengthUnit.PX_64)
        assertEquals(1.0f / 64.0f, PureDataGuard.readItemLengthNormalized(1.0, px64Ctx, 0f), 1e-6f)
        assertEquals(0xFF4DD0E1.toInt(), V7Values.color("cyan").argb)
        assertEquals(0xFFAA5500.toInt(), V7Values.color("#A50").argb)

        assertThrows(IllegalArgumentException::class.java) {
            PureDataGuard.assertPureDataTree(mapOf("bad" to Runnable {}))
        }
    }

    @Test
    fun `SemVer closed range, BoundedCache FIFO vs LRU, and PresetRegistry behave deterministically`() {
        assertTrue(SemVer.isInClosedRange("2.8.1", "2.6.0", "2.9.9"))
        assertFalse(SemVer.isInClosedRange("3.0.0", "2.6.0", "2.9.9"))
        assertTrue(SemVer.parse("0.1.0-alpha.10") > SemVer.parse("0.1.0-alpha.2"))

        val lru = BoundedCache<String, Int>(2, EvictionPolicy.LRU)
        lru.set("a", 1)
        lru.set("b", 2)
        assertEquals(1, lru.get("a"))
        lru.set("c", 3)
        assertNull(lru.get("b"))
        assertEquals(1L, lru.evictions)

        val reg = PresetRegistry.domain<Map<String, Any?>>("test_v7_surface")
        reg.clear()
        reg.register("banner_static", mapOf("surface" to "screen", "priority" to 4))
        assertEquals(4, reg.resolve("banner_static")?.get("priority"))
    }
}
