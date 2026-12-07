// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import dev.epiphy.surface2d.server.Surface2DBlockTracker
import dev.epiphy.surface2d.server.Surface2DBlockTracker.BlockConflictMode
import dev.epiphy.surface2d.server.Surface2DBlockTracker.BlockPosKey
import dev.epiphy.surface2d.server.Surface2DBlockTracker.EmitterCandidate
import dev.epiphy.surface2d.server.Surface2DBlockTracker.PlayerSpatialPoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class Surface2DBlockTrackerConflictTest {

    private fun cand(x: Double, z: Double, seq: Long, posLong: Long = seq): EmitterCandidate =
        EmitterCandidate(x = x, y = 64.5, z = z, orderSeq = seq, key = BlockPosKey("minecraft:overworld", posLong))

    private fun player(id: String, x: Double, z: Double): PlayerSpatialPoint =
        PlayerSpatialPoint(id = id, x = x, y = 64.0, z = z)

    @Test
    fun `merge mode combines overlapping emitters into one centroid dispatch`() {
        val e1 = cand(0.5, 0.5, seq = 1L)
        val e2 = cand(4.5, 0.5, seq = 2L)
        val p1 = player("p1", 2.0, 0.5)

        val out = Surface2DBlockTracker.resolveEmissionsForDimension(
            mode = BlockConflictMode.MERGE,
            emitters = listOf(e1, e2),
            players = listOf(p1),
            radius = 12.0,
            cycleIndex = 0L
        )
        assertEquals(1, out.size)
        assertEquals(2.5, out[0].emitX, 1e-6)
        assertEquals(listOf("p1"), out[0].recipientIds)
    }

    @Test
    fun `overlap mode dispatches every emitter independently`() {
        val e1 = cand(0.5, 0.5, seq = 1L)
        val e2 = cand(4.5, 0.5, seq = 2L)
        val p1 = player("p1", 2.0, 0.5)

        val out = Surface2DBlockTracker.resolveEmissionsForDimension(
            mode = BlockConflictMode.OVERLAP,
            emitters = listOf(e1, e2),
            players = listOf(p1),
            radius = 12.0,
            cycleIndex = 0L
        )
        assertEquals(2, out.size)
        assertEquals(listOf(0.5, 4.5), out.map { it.emitX })
    }

    @Test
    fun `nearest mode routes each player exclusively to closest emitter`() {
        val near = cand(1.5, 0.5, seq = 1L)
        val far = cand(10.5, 0.5, seq = 2L)
        val p1 = player("p1", 2.0, 0.5)
        val p2 = player("p2", 9.0, 0.5)

        val out = Surface2DBlockTracker.resolveEmissionsForDimension(
            mode = BlockConflictMode.NEAREST,
            emitters = listOf(near, far),
            players = listOf(p1, p2),
            radius = 24.0,
            cycleIndex = 0L
        )
        assertEquals(2, out.size)
        assertEquals(listOf("p1"), out.first { it.emitX == 1.5 }.recipientIds)
        assertEquals(listOf("p2"), out.first { it.emitX == 10.5 }.recipientIds)
    }

    @Test
    fun `latest mode picks highest order sequence emitter within range`() {
        val older = cand(1.5, 0.5, seq = 10L)
        val newer = cand(8.5, 0.5, seq = 42L)
        val p1 = player("p1", 2.0, 0.5)

        val out = Surface2DBlockTracker.resolveEmissionsForDimension(
            mode = BlockConflictMode.LATEST,
            emitters = listOf(older, newer),
            players = listOf(p1),
            radius = 24.0,
            cycleIndex = 0L
        )
        assertEquals(1, out.size)
        assertEquals(8.5, out[0].emitX, 1e-6)
        assertEquals(listOf("p1"), out[0].recipientIds)
    }

    @Test
    fun `stagger mode rotates across overlapping emitters by cycle index`() {
        val e1 = cand(1.5, 0.5, seq = 1L)
        val e2 = cand(5.5, 0.5, seq = 2L)
        val e3 = cand(9.5, 0.5, seq = 3L)
        val players = listOf(player("p1", 5.0, 0.5))

        val c0 = Surface2DBlockTracker.resolveEmissionsForDimension(BlockConflictMode.STAGGER, listOf(e1, e2, e3), players, 24.0, 0L)
        val c1 = Surface2DBlockTracker.resolveEmissionsForDimension(BlockConflictMode.STAGGER, listOf(e1, e2, e3), players, 24.0, 1L)
        val c2 = Surface2DBlockTracker.resolveEmissionsForDimension(BlockConflictMode.STAGGER, listOf(e1, e2, e3), players, 24.0, 2L)
        val c3 = Surface2DBlockTracker.resolveEmissionsForDimension(BlockConflictMode.STAGGER, listOf(e1, e2, e3), players, 24.0, 3L)

        assertEquals(listOf(1.5), c0.map { it.emitX })
        assertEquals(listOf(5.5), c1.map { it.emitX })
        assertEquals(listOf(9.5), c2.map { it.emitX })
        assertEquals(listOf(1.5), c3.map { it.emitX })
    }
}
