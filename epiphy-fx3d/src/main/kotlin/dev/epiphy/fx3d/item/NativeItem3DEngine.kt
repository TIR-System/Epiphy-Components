// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.PoseStack
import dev.epiphy.client.shader.EpiphyCoreShaders
import dev.epiphy.client.shader.EpiphyCoreShaders.CompiledShaderHandle
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.fx3d.client.material.Fx3DRenderTypePool
import dev.epiphy.fx3d.common.Fx3DBlendMode
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.resources.model.BakedModel
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.HalfTransparentBlock
import net.minecraft.world.level.block.StainedGlassPaneBlock
import net.minecraftforge.registries.ForgeRegistries
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * 基于原版 `ShaderInstance`、[Fx3DRenderTypePool] 与 [Item3DRenderHooks] 的声明式物品三维图层渲染引擎。
 *
 * 原生化特性与性能设计：
 * - 所有运行期状态判断均采用强类型枚举（[VisibleScope]、[ItemTransformMode]、[AttackScaleMode]），零渲染热路径字符串比较；
 * - 每个 [BakedPass] 按重载世代号（`reloadEpoch`）懒缓存已解析的 [CompiledShaderHandle]，避免每帧字符串哈希查表；
 * - 局部旋转直接在 `PoseStack` 栈顶 JOML `Matrix4f` 与 `Matrix3f` 上原地执行（`rotateZ / rotateY / rotateX`），消除每帧创建临时 `Quaternionf` 的堆分配；
 * - 提供最多 4 层嵌套可重入的局部 `MultiBufferSource.BufferSource` 槽池，使单件物品深度刷新不打断外层 GUI 容器多槽位共享批次。
 *
 * 已知边界：
 * - 独立局部缓冲槽池仅在客户端主渲染线程、嵌套深度 `<= 4` 且外层缓冲为标准 `MultiBufferSource.BufferSource` 时借出；开启接管 `MultiBufferSource` 的第三方光影模组时，表现取决于光影管线对自定义 `RenderType` 与核心着色器的支持程度。
 */
object NativeItem3DEngine {

    private val T0_NANOS = System.nanoTime()

    @Volatile var enabled: Boolean = true
    @Volatile var overlaysEnabled: Boolean = true
    @Volatile var geometryEnabled: Boolean = true
    @Volatile var guiGlobalScale: Float = 1.0f

    enum class BindStatus {
        BOUND,
        PENDING_REGISTRY,
        EMPTY_PASSES,
        INVALID_ID
    }

    enum class VisibleScope {
        ALL,
        HAND,
        GUI;

        companion object {
            @JvmStatic
            fun fromWire(raw: String?): VisibleScope = when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "hand", "world" -> HAND
                "gui", "slot" -> GUI
                else -> ALL
            }
        }
    }

    enum class ItemTransformMode {
        IDENTITY,
        LOCAL_AXIS,
        LOCAL_AXIS_BOB;

        companion object {
            @JvmStatic
            fun fromWire(raw: String?, fallback: ItemTransformMode = IDENTITY): ItemTransformMode =
                when (raw?.trim()?.lowercase(Locale.ROOT)) {
                    "identity" -> IDENTITY
                    "local_axis" -> LOCAL_AXIS
                    "local_axis_bob" -> LOCAL_AXIS_BOB
                    else -> fallback
                }
        }
    }

    enum class AttackScaleMode {
        UNIFORM,
        RADIAL,
        NONE;

        companion object {
            @JvmStatic
            fun fromWire(raw: String?): AttackScaleMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "radial" -> RADIAL
                "none", "off" -> NONE
                else -> UNIFORM
            }
        }
    }

    sealed interface UniformBinding {
        data object Time : UniformBinding
        data object ViewYaw : UniformBinding
        data object ViewPitch : UniformBinding
        data object ViewYawPitch : UniformBinding
        data object IsGui : UniformBinding
        data object AttackProgress : UniformBinding
        data class Const1f(val v0: Float) : UniformBinding
        data class Const2f(val v0: Float, val v1: Float) : UniformBinding
        data class Const3f(val v0: Float, val v1: Float, val v2: Float) : UniformBinding
        data class Const4f(val v0: Float, val v1: Float, val v2: Float, val v3: Float) : UniformBinding
    }

    data class TransformSpec(
        val mode: ItemTransformMode = ItemTransformMode.IDENTITY,
        val cx: Float = 0.5f,
        val cy: Float = 0.5f,
        val cz: Float = 0.5f,
        val axisDirX: Float = 1.0f,
        val axisDirY: Float = 0.0f,
        val axisAngleRad: Float = 0.0f,
        val tiltU: Float = 0.0f,
        val tiltV: Float = 0.0f,
        val spinSpeed: Float = 0.0f,
        val bobAmp: Float = 0.0f,
        val bobFreq: Float = 0.0f,
        val bobPhase: Float = 0.0f,
        val scaleWithAttack: AttackScaleMode = AttackScaleMode.UNIFORM
    )

    class BakedPass(
        val id: String,
        val isOverlay: Boolean,
        val visibleScope: VisibleScope,
        val renderType: RenderType,
        val shaderId: String?,
        val depthTest: Boolean,
        val flushAfter: Boolean,
        val uniforms: List<Pair<String, UniformBinding>>,
        val transform: TransformSpec,
        /** 每顶点 5 个 float: [x, y, z, u, v]，每 4 个顶点构成 1 个 Quad */
        val vertexXyzUv: FloatArray,
        /** 每顶点打包 RGBA: 0xRRGGBBAA */
        val vertexRgba: IntArray,
        val vertexFormat: Fx3DRenderTypePool.MaterialVertexFormat = Fx3DRenderTypePool.MaterialVertexFormat.POSITION_COLOR_TEX
    ) {
        val vertexCount: Int get() = vertexRgba.size

        @Volatile
        private var cachedShaderEpoch: Int = -1

        @Volatile
        private var cachedShaderHandle: CompiledShaderHandle? = null

        fun resolveShaderHandle(): CompiledShaderHandle? {
            val sid = shaderId ?: return null
            val curEpoch = EpiphyCoreShaders.reloadEpoch()
            if (cachedShaderEpoch == curEpoch) {
                val h = cachedShaderHandle
                if (h != null) return h
            }
            val lookedUp = EpiphyCoreShaders.getShaderByString(sid)
            if (lookedUp != null) {
                cachedShaderHandle = lookedUp
                cachedShaderEpoch = curEpoch
            }
            return lookedUp
        }
    }

    class CompiledItemModel(
        val itemId: String,
        val renderBase: Boolean = true,
        val flushBase: Boolean = true,
        val speedMul: Float,
        val attackExpand: Float,
        val guiScale: Float,
        val passes: List<BakedPass>,
        val overlayCount: Int,
        val geometryCount: Int,
        val totalVertices: Int
    ) {
        val needsIsolatedBuffer: Boolean =
            (renderBase && flushBase && passes.any { it.depthTest || it.isOverlay }) || passes.any { it.flushAfter }
    }

    private const val MAX_ISOLATION_SLOTS = 4
    const val MAX_RENDER_TYPE_CACHE_SIZE: Int = Fx3DRenderTypePool.MAX_RENDER_TYPE_CACHE_SIZE

    private val pendingSpecs = ConcurrentHashMap<String, CompiledItemModel>()
    private val activeModels = ConcurrentHashMap<String, CompiledItemModel>()

    private val isolatedBufferSlots = arrayOfNulls<MultiBufferSource.BufferSource>(MAX_ISOLATION_SLOTS)
    private val isolatedSlotInUse = BooleanArray(MAX_ISOLATION_SLOTS)

    val passCircuitBreaker = RenderFaultCircuitBreaker(
        "EpiphyItem3D",
        "NativeItem3DPass",
        16
    )

    private val renderCalls = AtomicLong(0L)
    private val handCalls = AtomicLong(0L)
    private val guiCalls = AtomicLong(0L)
    private val overlayDraws = AtomicLong(0L)
    private val geometryDraws = AtomicLong(0L)
    private val isolatedFlushes = AtomicLong(0L)
    private val totalRenderNanos = AtomicLong(0L)
    @Volatile private var lastRenderUs: Long = 0L
    @Volatile private var maxRenderUs: Long = 0L
    @Volatile private var lastError: String? = null

    fun renderCallsCount(): Long = renderCalls.get()
    fun totalRenderNanosCount(): Long = totalRenderNanos.get()
    fun lastRenderMicros(): Long = lastRenderUs

    internal fun <B : Any> leaseSlotFromPool(
        pool: Array<B?>,
        inUseFlags: BooleanArray,
        outerBuffer: B,
        factory: (Int) -> B,
        canIsolate: Boolean
    ): B {
        if (!canIsolate) return outerBuffer
        for (idx in pool.indices) {
            if (!inUseFlags[idx]) {
                var slot = pool[idx]
                if (slot == null) {
                    slot = factory(idx)
                    pool[idx] = slot
                }
                inUseFlags[idx] = true
                return slot
            }
        }
        return outerBuffer
    }

    internal inline fun <B : Any> returnSlotToPool(
        pool: Array<B?>,
        inUseFlags: BooleanArray,
        leasedBuffer: B?,
        flushSlot: (B) -> Unit
    ): Boolean {
        if (leasedBuffer == null) return false
        for (idx in pool.indices) {
            val slot = pool[idx]
            if (slot != null && leasedBuffer === slot && inUseFlags[idx]) {
                try {
                    flushSlot(slot)
                } catch (t: Throwable) {
                    RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
                } finally {
                    inUseFlags[idx] = false
                }
                return true
            }
        }
        return false
    }

    private fun isKnownIsolatedSlot(buffer: MultiBufferSource): Boolean {
        for (slot in isolatedBufferSlots) {
            if (slot != null && buffer === slot) return true
        }
        return false
    }

    @JvmStatic
    fun acquireIsolatedBufferSource(outerBuffer: MultiBufferSource): MultiBufferSource {
        if (outerBuffer !is MultiBufferSource.BufferSource || !RenderSystem.isOnRenderThread()) {
            return outerBuffer
        }
        return leaseSlotFromPool(
            pool = isolatedBufferSlots,
            inUseFlags = isolatedSlotInUse,
            outerBuffer = outerBuffer,
            factory = { MultiBufferSource.immediate(BufferBuilder(2048)) },
            canIsolate = true
        )
    }

    @JvmStatic
    fun releaseIsolatedBufferSource(leasedBuffer: MultiBufferSource?) {
        val candidate = leasedBuffer as? MultiBufferSource.BufferSource ?: return
        val flushed = returnSlotToPool(
            pool = isolatedBufferSlots,
            inUseFlags = isolatedSlotInUse,
            leasedBuffer = candidate
        ) { slot ->
            slot.endBatch()
        }
        if (flushed) {
            isolatedFlushes.incrementAndGet()
        }
    }

    fun onRenderFrameEnd() {
        if (!RenderSystem.isOnRenderThread()) return
        for (idx in isolatedSlotInUse.indices) {
            if (isolatedSlotInUse[idx]) {
                try {
                    isolatedBufferSlots[idx]?.endBatch()
                } catch (t: Throwable) {
                    RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
                } finally {
                    isolatedSlotInUse[idx] = false
                }
                runCatching {
                    EpiphyRuntime.ensureInitialized()
                    EpiphyRuntime.logEngine.warn(
                        "EpiphyItem3D",
                        "IsolatedSlotFrameSweep",
                        "Reclaimed leaked isolated item buffer slot #$idx at end of render frame."
                    )
                }
            }
        }
    }

    fun registerCompiledItemWithStatus(model: CompiledItemModel): BindStatus {
        val cleanId = model.itemId.trim()
        if (cleanId.isEmpty() || LevelLookup.parseResourceLocationCached(cleanId) == null) {
            return BindStatus.INVALID_ID
        }
        if (model.passes.isEmpty() || model.totalVertices <= 0) {
            pendingSpecs.remove(cleanId)
            activeModels.remove(cleanId)
            return BindStatus.EMPTY_PASSES
        }
        pendingSpecs[cleanId] = model
        return if (tryBindToRegistryItem(model)) BindStatus.BOUND else BindStatus.PENDING_REGISTRY
    }

    fun registerCompiledItem(model: CompiledItemModel): Boolean =
        registerCompiledItemWithStatus(model) == BindStatus.BOUND

    internal fun peekCompiledModelForTest(itemId: String): CompiledItemModel? {
        val key = itemId.trim()
        return activeModels[key] ?: pendingSpecs[key]
    }

    private fun resolveRegisteredItem(rl: ResourceLocation): Item? {
        val fromForge = runCatching {
            if (ForgeRegistries.ITEMS.containsKey(rl)) ForgeRegistries.ITEMS.getValue(rl) else null
        }.getOrNull()
        if (fromForge != null && fromForge != Items.AIR) return fromForge

        @Suppress("DEPRECATION")
        val fromVanilla = runCatching {
            BuiltInRegistries.ITEM.getOptional(rl).orElse(null)
        }.getOrNull()
        return fromVanilla?.takeIf { it != Items.AIR }
    }

    fun unregisterItem(itemId: String): Boolean {
        val cleanId = itemId.trim()
        pendingSpecs.remove(cleanId)
        activeModels.remove(cleanId)
        val rl = LevelLookup.parseResourceLocationCached(cleanId) ?: return false
        val item = resolveRegisteredItem(rl)
        if (item != null) {
            Item3DRenderHooks.unbindItem(item)
            return true
        }
        return false
    }

    fun rebindAllPending(): Int {
        var bound = 0
        for (model in pendingSpecs.values) {
            if (tryBindToRegistryItem(model)) {
                bound++
            }
        }
        return bound
    }

    fun auditUnresolvedPendingItems(): List<String> {
        val unresolved = pendingSpecs.keys.filter { !activeModels.containsKey(it) }.sorted()
        if (unresolved.isNotEmpty()) {
            runCatching {
                EpiphyRuntime.ensureInitialized()
                EpiphyRuntime.logEngine.warn(
                    "EpiphyItem3D",
                    "UnresolvedItemIds",
                    "3D item models remained unbound after client setup (missing from ForgeRegistries.ITEMS): $unresolved",
                    rateLimitMs = 0L
                )
            }
        }
        return unresolved
    }

    fun clearRenderTypeCache() {
        Fx3DRenderTypePool.clearCache()
        passCircuitBreaker.reset()
    }

    internal fun renderTypeCacheSize(): Int = Fx3DRenderTypePool.cacheSize()

    @JvmOverloads
    fun registerMaterial(
        id: String,
        shaderId: String? = null,
        texture: String = Fx3DRenderTypePool.DEFAULT_WHITE_TEXTURE,
        blendMode: Fx3DBlendMode = Fx3DBlendMode.ADDITIVE,
        blur: Boolean = true,
        cull: Boolean = false,
        depthTest: Boolean = true,
        depthWrite: Boolean = false,
        vertexFormat: Fx3DRenderTypePool.MaterialVertexFormat = Fx3DRenderTypePool.MaterialVertexFormat.POSITION_COLOR_TEX
    ): Boolean = Fx3DRenderTypePool.registerMaterial(
        id, shaderId, texture, blendMode, blur, cull, depthTest, depthWrite, vertexFormat
    )

    fun unregisterMaterial(id: String): Boolean = Fx3DRenderTypePool.unregisterMaterial(id)

    fun getMaterialSpec(id: String?): Fx3DRenderTypePool.MaterialSpec? = Fx3DRenderTypePool.getMaterialSpec(id)

    fun listRegisteredMaterials(): List<String> = Fx3DRenderTypePool.listRegisteredMaterials()

    @JvmOverloads
    fun getOrCreateRenderType(
        shaderId: String?,
        textureStr: String,
        blendMode: Fx3DBlendMode,
        blur: Boolean,
        cull: Boolean,
        depthWrite: Boolean,
        depthTest: Boolean = true,
        vertexFormat: Fx3DRenderTypePool.MaterialVertexFormat = Fx3DRenderTypePool.MaterialVertexFormat.POSITION_COLOR_TEX
    ): RenderType = Fx3DRenderTypePool.getOrCreateRenderType(
        shaderId, textureStr, blendMode, blur, cull, depthWrite, depthTest, vertexFormat
    )

    private fun tryBindToRegistryItem(model: CompiledItemModel): Boolean {
        val rl = LevelLookup.parseResourceLocationCached(model.itemId.trim()) ?: return false
        val item = resolveRegisteredItem(rl) ?: return false

        activeModels[model.itemId.trim()] = model
        Item3DRenderHooks.bindItem(
            item,
            model.renderBase,
            model.needsIsolatedBuffer
        ) { stack, displayContext, _, poseStack, bufferSource, _, _, bakedModel ->
            renderCompiledItem(model, stack, displayContext, poseStack, bufferSource, bakedModel)
        }
        return true
    }

    private fun flushBaseModelRenderTypes(
        bufferSource: MultiBufferSource.BufferSource,
        stack: ItemStack,
        displayContext: ItemDisplayContext,
        bakedModel: BakedModel
    ) {
        if (isKnownIsolatedSlot(bufferSource)) {
            bufferSource.endBatch()
            isolatedFlushes.incrementAndGet()
            return
        }

        val fabulous = if (displayContext != ItemDisplayContext.GUI && !displayContext.firstPerson() && stack.item is BlockItem) {
            val block = (stack.item as BlockItem).block
            block !is HalfTransparentBlock && block !is StainedGlassPaneBlock
        } else {
            true
        }

        for (passModel in bakedModel.getRenderPasses(stack, fabulous)) {
            for (rt in passModel.getRenderTypes(stack, fabulous)) {
                bufferSource.endBatch(rt)
            }
        }

        if (stack.hasFoil()) {
            if (fabulous) {
                bufferSource.endBatch(RenderType.glintDirect())
                bufferSource.endBatch(RenderType.entityGlintDirect())
            } else {
                bufferSource.endBatch(RenderType.glintTranslucent())
                bufferSource.endBatch(RenderType.glint())
                bufferSource.endBatch(RenderType.entityGlint())
            }
        }
    }

    private fun renderCompiledItem(
        model: CompiledItemModel,
        stack: ItemStack,
        displayContext: ItemDisplayContext,
        poseStack: PoseStack,
        bufferSource: MultiBufferSource,
        bakedModel: BakedModel
    ) {
        if (!enabled || model.passes.isEmpty() || passCircuitBreaker.isTripped) return
        val t0 = System.nanoTime()
        val isGui = (displayContext == ItemDisplayContext.GUI)
        renderCalls.incrementAndGet()
        if (isGui) guiCalls.incrementAndGet() else handCalls.incrementAndGet()

        val timeSec = ((t0 - T0_NANOS) * 1e-9f) * model.speedMul
        var yawRad = 0.0f
        var pitchRad = 0.0f
        var attackProg = 0.0f
        var attackScale = 1.0f

        val mc = Minecraft.getInstance()
        if (!isGui && mc != null) {
            val player = mc.player
            if (player != null) {
                val pt = mc.frameTime
                yawRad = Math.toRadians(player.getViewYRot(pt).toDouble()).toFloat()
                pitchRad = Math.toRadians(player.getViewXRot(pt).toDouble()).toFloat()
                val sw = player.getAttackAnim(pt)
                if (sw.isFinite() && sw > 0.001f && sw < 0.999f) {
                    attackProg = sw
                    if (model.attackExpand != 0.0f) {
                        val s = 1.0f + sin(sw * PI.toFloat()) * model.attackExpand
                        if (s.isFinite()) attackScale = s
                    }
                }
            }
        }

        if (model.renderBase && model.flushBase && bufferSource is MultiBufferSource.BufferSource && !bakedModel.isCustomRenderer) {
            try {
                flushBaseModelRenderTypes(bufferSource, stack, displayContext, bakedModel)
            } catch (err: Throwable) {
                RenderFaultCircuitBreaker.rethrowIfFatalJvmError(err)
                passCircuitBreaker.recordFailure(err, "${model.itemId}/flushBase")
            }
        }

        val radScale = if (isGui) (model.guiScale * guiGlobalScale) else attackScale
        val pendingFlushes = LinkedHashSet<RenderType>(4)

        for (pass in model.passes) {
            if (pass.isOverlay && !overlaysEnabled) continue
            if (!pass.isOverlay && !geometryEnabled) continue
            if (pass.visibleScope == VisibleScope.HAND && isGui) continue
            if (pass.visibleScope == VisibleScope.GUI && !isGui) continue

            val shaderHandle = if (pass.shaderId != null) {
                pass.resolveShaderHandle() ?: continue
            } else {
                null
            }

            try {
                val hasCustomUniforms = shaderHandle != null && pass.uniforms.isNotEmpty()
                if (hasCustomUniforms) {
                    applyUniforms(shaderHandle!!, pass.uniforms, timeSec, yawRad, pitchRad, isGui, attackProg)
                }

                val vc = bufferSource.getBuffer(pass.renderType)
                poseStack.pushPose()
                try {
                    val tr = pass.transform
                    if (tr.mode != ItemTransformMode.IDENTITY) {
                        var tx = tr.cx
                        var ty = tr.cy
                        val tz = tr.cz
                        if (tr.mode == ItemTransformMode.LOCAL_AXIS_BOB && tr.bobAmp != 0.0f) {
                            val bob = sin(timeSec * tr.bobFreq + tr.bobPhase) * tr.bobAmp
                            tx += tr.axisDirX * bob
                            ty += tr.axisDirY * bob
                        }
                        val poseEntry = poseStack.last()
                        val mat = poseEntry.pose()
                        val nMat = poseEntry.normal()
                        mat.translate(tx, ty, tz)
                        if (tr.axisAngleRad != 0.0f) {
                            mat.rotateZ(tr.axisAngleRad)
                            nMat.rotateZ(tr.axisAngleRad)
                        }
                        if (radScale != 1.0f) {
                            when (tr.scaleWithAttack) {
                                AttackScaleMode.RADIAL -> mat.scale(1.0f, radScale, radScale)
                                AttackScaleMode.NONE -> {}
                                AttackScaleMode.UNIFORM -> mat.scale(radScale, radScale, radScale)
                            }
                        }
                        if (tr.tiltV != 0.0f) {
                            mat.rotateZ(tr.tiltV)
                            nMat.rotateZ(tr.tiltV)
                        }
                        if (tr.tiltU != 0.0f) {
                            mat.rotateY(tr.tiltU)
                            nMat.rotateY(tr.tiltU)
                        }
                        if (tr.spinSpeed != 0.0f) {
                            val spinRad = timeSec * tr.spinSpeed
                            mat.rotateX(spinRad)
                            nMat.rotateX(spinRad)
                        }
                    }

                    val poseEntry = poseStack.last()
                    val mat = poseEntry.pose()
                    val nMat = poseEntry.normal()
                    val useEntityFmt = pass.vertexFormat == Fx3DRenderTypePool.MaterialVertexFormat.NEW_ENTITY
                    val verts = pass.vertexXyzUv
                    val cols = pass.vertexRgba
                    var vIdx = 0
                    for (cIdx in cols.indices) {
                        val rgba = cols[cIdx]
                        val r = (rgba ushr 24) and 0xFF
                        val g = (rgba ushr 16) and 0xFF
                        val b = (rgba ushr 8) and 0xFF
                        val a = rgba and 0xFF
                        val vBuilder = vc.vertex(mat, verts[vIdx], verts[vIdx + 1], verts[vIdx + 2])
                            .color(r, g, b, a)
                            .uv(verts[vIdx + 3], verts[vIdx + 4])
                        if (useEntityFmt) {
                            vBuilder
                                .overlayCoords(net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY)
                                .uv2(net.minecraft.client.renderer.LightTexture.FULL_BRIGHT)
                                .normal(nMat, 0.0f, 1.0f, 0.0f)
                        }
                        vBuilder.endVertex()
                        vIdx += 5
                    }
                } finally {
                    poseStack.popPose()
                }

                // 若通道带自定义着色器 Uniform 或显式要求 flushAfter，必须立即提交防止同 RenderType 覆盖 Uniform
                if ((pass.flushAfter || hasCustomUniforms) && bufferSource is MultiBufferSource.BufferSource) {
                    bufferSource.endBatch(pass.renderType)
                    pendingFlushes.remove(pass.renderType)
                } else {
                    pendingFlushes.add(pass.renderType)
                }

                passCircuitBreaker.recordSuccess()
                if (pass.isOverlay) overlayDraws.incrementAndGet() else geometryDraws.incrementAndGet()
            } catch (err: Throwable) {
                RenderFaultCircuitBreaker.rethrowIfFatalJvmError(err)
                lastError = "${model.itemId}/${pass.id}: ${err.message}"
                passCircuitBreaker.recordFailure(err, "${model.itemId}/${pass.id}")
            }
        }

        if (pendingFlushes.isNotEmpty() && bufferSource is MultiBufferSource.BufferSource) {
            for (rt in pendingFlushes) {
                try {
                    bufferSource.endBatch(rt)
                } catch (err: Throwable) {
                    RenderFaultCircuitBreaker.rethrowIfFatalJvmError(err)
                    passCircuitBreaker.recordFailure(err, "${model.itemId}/tailFlush")
                }
            }
        }

        val dtNs = max(0L, System.nanoTime() - t0)
        totalRenderNanos.addAndGet(dtNs)
        val dtUs = (dtNs / 1000.0).roundToLong()
        lastRenderUs = dtUs
        if (dtUs > maxRenderUs) maxRenderUs = dtUs
    }

    private fun applyUniforms(
        handle: CompiledShaderHandle,
        bindings: List<Pair<String, UniformBinding>>,
        time: Float,
        yaw: Float,
        pitch: Float,
        isGui: Boolean,
        attackProg: Float
    ) {
        for ((uName, binding) in bindings) {
            val u = handle.uniform(uName) ?: continue
            when (binding) {
                UniformBinding.Time -> u.set(time)
                UniformBinding.ViewYaw -> u.set(yaw)
                UniformBinding.ViewPitch -> u.set(pitch)
                UniformBinding.ViewYawPitch -> u.set(yaw, pitch)
                UniformBinding.IsGui -> u.set(if (isGui) 1.0f else 0.0f)
                UniformBinding.AttackProgress -> u.set(attackProg)
                is UniformBinding.Const1f -> u.set(binding.v0)
                is UniformBinding.Const2f -> u.set(binding.v0, binding.v1)
                is UniformBinding.Const3f -> u.set(binding.v0, binding.v1, binding.v2)
                is UniformBinding.Const4f -> u.set(binding.v0, binding.v1, binding.v2, binding.v3)
            }
        }
    }

    fun collectStats(): Map<String, Any?> {
        val calls = renderCalls.get()
        val avgUs = if (calls > 0L) ((totalRenderNanos.get() / 1000.0) / calls).roundToLong() else 0L
        val bakedSummary = LinkedHashMap<String, Map<String, Int>>()
        for ((id, m) in activeModels) {
            bakedSummary[id] = mapOf(
                "passes" to m.passes.size,
                "overlays" to m.overlayCount,
                "geometries" to m.geometryCount,
                "totalVerts" to m.totalVertices
            )
        }
        return mapOf(
            "backendMode" to "native_item_hooks",
            "boundCount" to pendingSpecs.size,
            "bakedCount" to activeModels.size,
            "unresolvedItems" to pendingSpecs.keys.filter { !activeModels.containsKey(it) }.sorted(),
            "circuitTripped" to passCircuitBreaker.isTripped,
            "bakedItems" to bakedSummary,
            "runtime" to mapOf(
                "renderCalls" to calls,
                "handCalls" to handCalls.get(),
                "guiCalls" to guiCalls.get(),
                "overlayDraws" to overlayDraws.get(),
                "geometryDraws" to geometryDraws.get(),
                "isolatedFlushes" to isolatedFlushes.get(),
                "lastRenderUs" to lastRenderUs,
                "maxRenderUs" to maxRenderUs,
                "avgRenderUs" to avgUs,
                "failureCount" to passCircuitBreaker.totalFailureCount,
                "lastError" to lastError
            )
        )
    }
}
