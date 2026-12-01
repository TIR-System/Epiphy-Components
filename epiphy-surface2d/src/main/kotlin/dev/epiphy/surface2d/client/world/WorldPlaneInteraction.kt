// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.world

import dev.epiphy.api.math.PlaneRayProjector
import dev.epiphy.api.math.PlaneRayProjector.BillboardMode
import dev.epiphy.api.math.PlaneRayProjector.RayHitResult
import net.minecraft.client.Minecraft
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3

/**
 * 客户端世界悬浮 2D 平面（`surface = world_plane`）准星视线求交与方块遮挡复核辅助器。
 *
 * 工作机制：
 * 1. 读取客户端玩家当前帧插值眼部坐标与视线单位方向向量；
 * 2. 调用纯数学 [PlaneRayProjector] 计算与世界 2D 平面的交点及局部像素 `(localX, localY)`；
 * 3. 当 `seeThrough == false` 时，额外在客户端世界执行一次从眼部到平面交点的方块碰撞射线检测（`ClipContext.Block.COLLIDER`），
 *    防止玩家隔着不透明实体墙壁触发世界平面的悬停（`$hover`）或点击交互。
 *
 * 已知边界：
 * - 本类提供客户端实时悬停反馈与交互坐标反解；若触发点击发包至服务端，服务端仍须独立复核玩家与平面之间的距离上界与权限。
 */
object WorldPlaneInteraction {

    @JvmOverloads
    fun raycastFromClientCamera(
        planeX: Double,
        planeY: Double,
        planeZ: Double,
        mode: BillboardMode,
        yawDeg: Double,
        pitchDeg: Double,
        rollDeg: Double,
        minLocalX: Double,
        maxLocalX: Double,
        minLocalY: Double,
        maxLocalY: Double,
        blocksPerPixel: Double = PlaneRayProjector.DEFAULT_BLOCKS_PER_PIXEL,
        maxDistance: Double = 64.0,
        seeThrough: Boolean = false,
        doubleSided: Boolean = true,
        partialTick: Float = 1.0f
    ): RayHitResult? {
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return null
        val level = mc.level ?: return null

        val eyePos = player.getEyePosition(partialTick)
        val viewVec = player.getViewVector(partialTick)

        val basis = PlaneRayProjector.computeBasis(
            mode = mode,
            planeX = planeX, planeY = planeY, planeZ = planeZ,
            cameraX = eyePos.x, cameraY = eyePos.y, cameraZ = eyePos.z,
            yawDeg = yawDeg, pitchDeg = pitchDeg, rollDeg = rollDeg
        )

        val hit = PlaneRayProjector.intersectRay(
            rayOriginX = eyePos.x, rayOriginY = eyePos.y, rayOriginZ = eyePos.z,
            rayDirX = viewVec.x, rayDirY = viewVec.y, rayDirZ = viewVec.z,
            planeX = planeX, planeY = planeY, planeZ = planeZ,
            basis = basis,
            minLocalX = minLocalX, maxLocalX = maxLocalX,
            minLocalY = minLocalY, maxLocalY = maxLocalY,
            blocksPerPixel = blocksPerPixel,
            maxDistance = maxDistance,
            doubleSided = doubleSided
        ) ?: return null

        if (!seeThrough) {
            val hitVec = Vec3(hit.worldX, hit.worldY, hit.worldZ)
            val blockHit = level.clip(
                ClipContext(
                    eyePos,
                    hitVec,
                    ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE,
                    player
                )
            )
            if (blockHit.type != HitResult.Type.MISS) {
                val blockDistSq = eyePos.distanceToSqr(blockHit.location)
                val planeDistSq = hit.distance * hit.distance
                if (blockDistSq + 1e-4 < planeDistSq) {
                    return null
                }
            }
        }

        return hit
    }

    @JvmOverloads
    fun raycastFromClientCamera(
        planeX: Double,
        planeY: Double,
        planeZ: Double,
        billboardWire: String?,
        yawDeg: Double,
        pitchDeg: Double,
        rollDeg: Double,
        minLocalX: Double,
        maxLocalX: Double,
        minLocalY: Double,
        maxLocalY: Double,
        blocksPerPixel: Double = PlaneRayProjector.DEFAULT_BLOCKS_PER_PIXEL,
        maxDistance: Double = 64.0,
        seeThrough: Boolean = false,
        doubleSided: Boolean = true,
        partialTick: Float = 1.0f
    ): RayHitResult? = raycastFromClientCamera(
        planeX = planeX,
        planeY = planeY,
        planeZ = planeZ,
        mode = BillboardMode.fromWire(billboardWire),
        yawDeg = yawDeg,
        pitchDeg = pitchDeg,
        rollDeg = rollDeg,
        minLocalX = minLocalX,
        maxLocalX = maxLocalX,
        minLocalY = minLocalY,
        maxLocalY = maxLocalY,
        blocksPerPixel = blocksPerPixel,
        maxDistance = maxDistance,
        seeThrough = seeThrough,
        doubleSided = doubleSided,
        partialTick = partialTick
    )
}
