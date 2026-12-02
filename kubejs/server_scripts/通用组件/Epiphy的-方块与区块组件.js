// priority: 1050
// ============================================================================
//  区块地形批处理脚本组件 (EpiphyWorldOps v3.0.0 — Option B 瘦身版)
//  所属系列：Epiphy的-通用组件系列
//  许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
//  放置位置：kubejs/server_scripts/通用组件/Epiphy的-方块与区块组件.js
//
//  职责说明：
//    - 物理方块追踪与渐进式区块段扫描已统一收口至原生 epiphy-core (`NativeBlockTrackerService` / `EpiphyNative.createBlockTracker`)；
//    - 本脚本仅承担高开销地形批处理作业（`EpiphyWorldOps`）：球体流体/含水剥离、增量复扫、非阻塞表面寻高与分帧圆环方块浇筑，
//      受统一帧时间预算（`worldOpsTickBudgetMs`）与每 tick 列数限流（`worldOpsMaxColsPerTick`）约束。
// ============================================================================

;(function () {
    var VERSION = '3.0.0'

    var NATIVE = (typeof EpiphyNative !== 'undefined' && EpiphyNative != null)
        ? EpiphyNative
        : ((typeof global !== 'undefined' && global != null && global.EpiphyNative != null) ? global.EpiphyNative : null)
    if (!NATIVE) {
        throw new Error('[EpiphyWorldOps] 缺少原生底座 EpiphyNative，请确认 epiphy 模组已加载')
    }
    var E_MATH = (typeof EpiphyMath !== 'undefined' && EpiphyMath != null)
        ? EpiphyMath
        : ((typeof global !== 'undefined' && global != null && global.EpiphyMath != null) ? global.EpiphyMath : null)
    var TWO_PI = (E_MATH && typeof E_MATH.TWO_PI === 'number') ? E_MATH.TWO_PI : 6.283185307179586
    var LOGGER = NATIVE.createLogger('EpiphyWorldOps', 5000)

    function isObjectLike(v) {
        if (v == null) return false
        try {
            return typeof v === 'object'
        } catch (e) {
            return true
        }
    }

    function nowNano() {
        return typeof NATIVE.nowNano === 'function' ? Number(NATIVE.nowNano()) : (Date.now() * 1000000)
    }

    function loadJavaClass(className, quiet) {
        try {
            return Java.loadClass(className)
        } catch (err) {
            if (!quiet) LOGGER.catchWarn('loadJavaClass:' + className, err)
            return null
        }
    }

    var CONFIG = {
        worldOpsTickBudgetMs:    8,
        worldOpsMaxColsPerTick:  160,
        smallSphereDirectRadius: 16,
        ringBlocksPerTick:       240
    }

    var SERVER_REF  = null
    var tickCounter = 0

    var logCatch       = (tag, err) => LOGGER.catchWarn(tag, err)
    var normalizeDim   = (raw) => NATIVE.normalizeDim(raw)
    var dimOfLevel     = (lv) => NATIVE.dimOfLevel(lv)
    var resolveLevel   = (levelOrDim, server) => NATIVE.resolveLevel(levelOrDim, server || SERVER_REF)
    var makePosKey     = (dim, x, y, z) => String(dim) + '|' + Math.floor(x) + ',' + Math.floor(y) + ',' + Math.floor(z)
    var extractBlockId = (blk) => NATIVE.extractBlockId(blk)
    var isChunkLoaded  = (lv, bx, bz) => Boolean(NATIVE.isChunkLoaded(lv, Math.floor(bx), Math.floor(bz)))

    function getLoadedChunkSections(lv, chunkX, chunkZ) {
        if (lv == null) return { loaded: false, sections: null, minBuildY: -64 }
        var cs    = (typeof lv.getChunkSource === 'function') ? lv.getChunkSource() : null
        var chunk = (cs != null && typeof cs.getChunkNow === 'function')
            ? cs.getChunkNow(chunkX, chunkZ)
            : ((typeof lv.hasChunk === 'function' && lv.hasChunk(chunkX, chunkZ) && typeof lv.getChunk === 'function') ? lv.getChunk(chunkX, chunkZ) : null)
        if (chunk == null) return { loaded: false, sections: null, minBuildY: -64 }
        var sections  = chunk.getSections()
        var minBuildY = typeof chunk.getMinBuildHeight === 'function' ? Number(chunk.getMinBuildHeight()) : -64
        return { loaded: true, sections: sections, minBuildY: minBuildY }
    }

    var stateIdCache = new Map()

    function extractStateIdCached(st) {
        if (st == null) return null
        if (typeof st.isAir === 'function' && st.isAir()) return null
        var cached = stateIdCache.get(st)
        if (cached !== undefined) return cached
        if (stateIdCache.size >= 4096) stateIdCache.clear()
        var bid = extractBlockId(st)
        stateIdCache.set(st, bid)
        return bid
    }

    // ========================================================================
    // 区块与地形批处理引擎（三级开销门控：Lazy Init + 自适应开关 + 统一帧时间预算）
    // ========================================================================
    var worldOpsInitialized  = false
    var BLOCK_POS_CLASS      = null
    var MUTABLE_POS_CLASS    = null
    var SHARED_MUTABLE_POS   = null
    var AIR_STATE            = null
    var WATERLOGGED_PROP     = null
    var JAVA_BOOL_FALSE      = false
    var PALETTE_FLUID_STATE  = 0 // 0=未探测, 1=支持 maybeHas, -1=不支持
    var fluidPurgeJobs       = []
    var ringBlockJobs        = []
    var protectedRingCols    = {} // key: dim|chunkX|chunkZ -> expireTick（保护已浇筑的岩浆环不被流体复扫清除）
    var lastWorldOpsTickMs   = 0
    var maxWorldOpsTickMs    = 0

    var RING_PROTECTED_BLOCK_IDS = {
        'minecraft:bedrock':               true,
        'minecraft:barrier':               true,
        'minecraft:end_portal_frame':      true,
        'minecraft:end_portal':            true,
        'minecraft:end_gateway':           true,
        'minecraft:command_block':         true,
        'minecraft:chain_command_block':   true,
        'minecraft:repeating_command_block': true,
        'minecraft:structure_block':       true,
        'minecraft:jigsaw':                true
    }

    function isLavaBlockOrState(level, wx, wy, wz, state) {
        try {
            var sid = extractStateIdCached(state)
            if (sid === 'minecraft:lava') return true
            if (sid != null && sid !== '') return false
        } catch (eSid) { }
        try {
            var b = level.getBlock(wx, wy, wz)
            if (b != null && String(b.id) === 'minecraft:lava') return true
        } catch (eBlk) { }
        return false
    }

    var FLUID_PREDICATE = function (state) {
        try {
            return !state.getFluidState().isEmpty()
        } catch (e) {
            return true
        }
    }

    function ensureWorldOpsInit() {
        if (worldOpsInitialized) return
        worldOpsInitialized = true
        BLOCK_POS_CLASS   = loadJavaClass('net.minecraft.core.BlockPos', true)
        MUTABLE_POS_CLASS = loadJavaClass('net.minecraft.core.BlockPos$MutableBlockPos', true)
        if (MUTABLE_POS_CLASS != null) {
            try { SHARED_MUTABLE_POS = new MUTABLE_POS_CLASS() } catch (eM) { SHARED_MUTABLE_POS = null }
        }
        var blocksCls = loadJavaClass('net.minecraft.world.level.block.Blocks', true)
        if (blocksCls != null && blocksCls.AIR != null && typeof blocksCls.AIR.defaultBlockState === 'function') {
            try { AIR_STATE = blocksCls.AIR.defaultBlockState() } catch (eAir) { AIR_STATE = null }
        }
        if (AIR_STATE == null) {
            var regCls = loadJavaClass('net.minecraftforge.registries.ForgeRegistries', true)
            var rlCls  = loadJavaClass('net.minecraft.resources.ResourceLocation', true)
            if (regCls != null && rlCls != null && regCls.BLOCKS != null) {
                try {
                    var airBlk = regCls.BLOCKS.getValue(new rlCls('minecraft:air'))
                    if (airBlk != null && typeof airBlk.defaultBlockState === 'function') AIR_STATE = airBlk.defaultBlockState()
                } catch (eAir2) { }
            }
        }
        var propsCls = loadJavaClass('net.minecraft.world.level.block.state.properties.BlockStateProperties', true)
        if (propsCls != null && propsCls.WATERLOGGED != null) {
            WATERLOGGED_PROP = propsCls.WATERLOGGED
        }
        var jBoolCls = loadJavaClass('java.lang.Boolean', true)
        if (jBoolCls != null && jBoolCls.FALSE != null) {
            JAVA_BOOL_FALSE = jBoolCls.FALSE
        }
    }

    function purgeChunkColumnFluids(level, chunkX, chunkZ, cx, cy, cz, rSq, minWorldY, maxWorldY, useCylinder2D, purgeOpts) {
        ensureWorldOpsInit()
        var col = null
        try {
            col = getLoadedChunkSections(level, chunkX, chunkZ)
        } catch (eCol) {
            return 0
        }
        if (!col || !col.loaded) return 2
        var sections = col.sections
        if (sections == null) return 0

        var pOpts       = (purgeOpts != null && typeof purgeOpts === 'object') ? purgeOpts : {}
        var normDim     = pOpts.dim || 'minecraft:overworld'
        var ringProtExp = protectedRingCols[normDim + '|' + chunkX + '|' + chunkZ] || 0
        var skipLava    = Boolean(pOpts.excludeLava) || (ringProtExp > tickCounter)
        var cylFloorY   = (pOpts.cylFloorY != null && isFinite(pOpts.cylFloorY)) ? pOpts.cylFloorY : Math.min(cy, 16)
        var rimShellRSq = (pOpts.rimShellRSq != null && pOpts.rimShellRSq > 0) ? pOpts.rimShellRSq : rSq

        var minBuildY = col.minBuildY
        var baseX     = chunkX << 4
        var baseZ     = chunkZ << 4
        var mpos      = SHARED_MUTABLE_POS
        var hadFluid  = false
        var isCyl     = (useCylinder2D !== false)

        // 水平 2D AABB 最近点与最远点预计算（上层海平面/水柱使用 2D 圆柱距离，消除球面内缩遗留水墙；深层地下使用半球距离保护深部地下水/岩浆湖）
        var nearX = (cx < baseX) ? (baseX - cx) : (cx > baseX + 15 ? (cx - (baseX + 15)) : 0)
        var nearZ = (cz < baseZ) ? (baseZ - cz) : (cz > baseZ + 15 ? (cz - (baseZ + 15)) : 0)
        var near2DSq = nearX * nearX + nearZ * nearZ
        if (near2DSq > rSq) return 0

        var farX = Math.max(Math.abs(baseX - cx), Math.abs(baseX + 15 - cx))
        var farZ = Math.max(Math.abs(baseZ - cz), Math.abs(baseZ + 15 - cz))
        var far2DSq = farX * farX + farZ * farZ

        for (var sIdx = 0, sLen = sections.length; sIdx < sLen; sIdx++) {
            var section = sections[sIdx]
            if (section == null) continue
            try {
                if (typeof section.hasOnlyAir === 'function' && section.hasOnlyAir()) continue
            } catch (eAirChk) { }

            var secBottomY = minBuildY + (sIdx << 4)
            var secTopY    = secBottomY + 15
            if (secTopY < minWorldY || secBottomY > maxWorldY) continue

            if (!isCyl) {
                var nearY = (cy < secBottomY) ? (secBottomY - cy) : (cy > secTopY ? (cy - secTopY) : 0)
                if (near2DSq + nearY * nearY > rSq) continue
            } else if (secTopY < cylFloorY) {
                var nearFloorY = cylFloorY - secTopY
                if (near2DSq + nearFloorY * nearFloorY > rSq) continue
            }

            if (PALETTE_FLUID_STATE >= 0 && typeof section.maybeHas === 'function') {
                var hasFluidInPalette = true
                try {
                    hasFluidInPalette = Boolean(section.maybeHas(FLUID_PREDICATE))
                    PALETTE_FLUID_STATE = 1
                } catch (ePal) {
                    PALETTE_FLUID_STATE = -1
                    hasFluidInPalette = true
                }
                if (!hasFluidInPalette) continue
            }

            var fullyInside
            if (isCyl && secBottomY >= cylFloorY) {
                fullyInside = (far2DSq <= rSq)
            } else {
                var refCenterY = isCyl ? cylFloorY : cy
                var farY = Math.max(Math.abs(secBottomY - refCenterY), Math.abs(secTopY - refCenterY))
                fullyInside = (far2DSq + farY * farY <= rSq)
            }

            for (var ly = 0; ly < 16; ly++) {
                var wy   = secBottomY + ly
                if (wy < minWorldY || wy > maxWorldY) continue
                var dySq = 0
                if (!isCyl) {
                    dySq = (wy - cy) * (wy - cy)
                } else if (wy < cylFloorY) {
                    dySq = (wy - cylFloorY) * (wy - cylFloorY)
                }
                for (var lx = 0; lx < 16; lx++) {
                    var wx    = baseX + lx
                    var dx    = wx - cx
                    var dxSq  = dx * dx
                    var dxySq = dxSq + dySq
                    for (var lz = 0; lz < 16; lz++) {
                        var wz = baseZ + lz
                        var dz = wz - cz
                        var horizSq = dxSq + dz * dz
                        if (!fullyInside) {
                            if (dxySq + dz * dz > rSq) continue
                        }
                        try {
                            var state = section.getBlockState(lx, ly, lz)
                            if (state == null || state.getFluidState().isEmpty()) continue
                            if (skipLava && isLavaBlockOrState(level, wx, wy, wz, state)) continue
                            hadFluid = true
                            // 最外侧 1~1.5 格边界壳层使用 flag=3 通知邻居流体更新，使边界海水自然回流坍塌而非冻结为悬空垂直水墙；
                            // 内部核心区域继续使用 flag=2 批量静默剥离以避免巨量连锁流体 tick
                            var setFlags = (horizSq > rimShellRSq) ? 3 : 2
                            var tpos = (mpos != null)
                                ? mpos.set(wx, wy, wz)
                                : (BLOCK_POS_CLASS != null ? new BLOCK_POS_CLASS(wx, wy, wz) : null)
                            if (WATERLOGGED_PROP != null && typeof state.hasProperty === 'function' && state.hasProperty(WATERLOGGED_PROP) && tpos != null) {
                                level.setBlock(tpos, state.setValue(WATERLOGGED_PROP, JAVA_BOOL_FALSE), setFlags)
                            } else if (AIR_STATE != null && tpos != null && typeof level.setBlock === 'function') {
                                level.setBlock(tpos, AIR_STATE, setFlags)
                            } else {
                                level.getBlock(wx, wy, wz).set('minecraft:air')
                            }
                        } catch (eInner) { }
                    }
                }
            }
        }
        return hadFluid ? 1 : 0
    }

    function findFluidPurgeJob(dim, cx, cy, cz) {
        var normDim = normalizeDim(dim) || 'minecraft:overworld'
        for (var i = 0; i < fluidPurgeJobs.length; i++) {
            var j = fluidPurgeJobs[i]
            if (j != null && j.dim === normDim && j.x === cx && j.y === cy && j.z === cz) {
                return j
            }
        }
        return null
    }

    // 自适应开销门控球体流体剥离：
    //   - 当总半径 r <= CONFIG.smallSphereDirectRadius 时，直接单帧完成，不分配跨帧热点/未加载队列；
    //   - 当总半径较大时，T+0 同步抽干核心区（受 syncMaxMs 保护），随后进入分帧热点队列与未加载区块挂起队列。
    var WORLD_OPS_PRESETS = (NATIVE && typeof NATIVE.openPresetDomain === 'function')
        ? NATIVE.openPresetDomain('world_ops')
        : { register: function () { return false }, has: function () { return false }, get: function () { return null }, remove: function () { return false }, list: function () { return [] }, resolve: function () { return null } }

    function resolveWorldOpsOpts(rawOpts) {
        if (!isObjectLike(rawOpts)) return {}
        if (typeof rawOpts.preset === 'string' && rawOpts.preset.trim() !== '') {
            var resolved = WORLD_OPS_PRESETS.resolve(rawOpts.preset, rawOpts)
            if (isObjectLike(resolved)) return resolved
        }
        return rawOpts
    }

    function startSphereFluidPurge(level, dim, cx, cy, cz, radius, opts) {
        if (level == null || !(radius > 0)) return false
        ensureWorldOpsInit()
        var options       = resolveWorldOpsOpts(opts)
        var normDim       = normalizeDim(dim || dimOfLevel(level)) || 'minecraft:overworld'
        var isRimOnly     = Boolean(options.isRimOnlySweep)
        // 同时支持 options.cylinder2D 与 options.useCylinder2D 两种命名（默认开启上柱下球模式）
        var useCylinder2D = (options.cylinder2D !== false && options.useCylinder2D !== false)
        var excludeLava   = Boolean(options.excludeLava || options.waterOnly)
        var sweepCooldown = (options.sweepIntervalTicks != null && isFinite(Number(options.sweepIntervalTicks)))
            ? Math.max(0, Math.floor(Number(options.sweepIntervalTicks)))
            : 15
        var padding       = (options.padding != null && isFinite(Number(options.padding))) ? Number(options.padding) : 16
        var loops         = (options.loops != null && isFinite(Number(options.loops))) ? Math.max(1, Math.floor(Number(options.loops))) : 6
        var unloadedTtl   = (options.unloadedTtl != null && isFinite(Number(options.unloadedTtl))) ? Math.max(20, Math.floor(Number(options.unloadedTtl))) : 600
        var syncInitR     = isRimOnly ? 0 : ((options.syncInitRadius != null && isFinite(Number(options.syncInitRadius))) ? Number(options.syncInitRadius) : 96)
        var syncMaxMs     = (options.syncMaxMs != null && isFinite(Number(options.syncMaxMs))) ? Number(options.syncMaxMs) : 25
        var onDone        = (typeof options.onDone === 'function') ? options.onDone : null

        var existingJob = findFluidPurgeJob(normDim, cx, cy, cz)
        if (existingJob != null) {
            existingJob.loopsLeft     = Math.max(existingJob.loopsLeft, isRimOnly ? 2 : loops)
            existingJob.expireTick    = Math.max(existingJob.expireTick, tickCounter + unloadedTtl)
            existingJob.nextSweepTick = tickCounter
            if (excludeLava) existingJob.excludeLava = true
            if (existingJob.index >= existingJob.columns.length && existingJob.rimColumns && existingJob.rimColumns.length > 0) {
                existingJob.columns    = existingJob.rimColumns.slice()
                existingJob.hotColumns = []
                existingJob.index      = 0
            }
            return true
        }

        var r           = radius + padding
        var rSq         = r * r
        var rimShellRSq = (r > 2) ? ((r - 1.5) * (r - 1.5)) : rSq
        var minWorldY   = -64, maxWorldY = 319
        if (normDim === 'minecraft:the_nether' || normDim === 'minecraft:the_end') {
            minWorldY = 0
            maxWorldY = 255
        }
        if (typeof level.getMinBuildHeight === 'function') {
            try { minWorldY = Number(level.getMinBuildHeight()) } catch (eMinY) { }
        }
        if (typeof level.getMaxBuildHeight === 'function') {
            try { maxWorldY = Number(level.getMaxBuildHeight()) - 1 } catch (eMaxY) { }
        }
        // 上部柱体 + 下部半球：cylFloorY（默认 min(cy, 16)，涵盖全部海平面与深海海床）以上采用完整圆柱截断水墙，
        // cylFloorY 以下按球体半径收敛 y0，避免无故抽干爆心外围直到 -64 层的深部地下水与岩浆湖
        var cylFloorY = (options.cylinderFloorY != null && isFinite(Number(options.cylinderFloorY)))
            ? Math.floor(Number(options.cylinderFloorY))
            : Math.min(cy, 16)
        var y0 = (options.fullHeightCylinder === true)
            ? minWorldY
            : Math.max(minWorldY, cy - r)
        var y1 = useCylinder2D ? maxWorldY : Math.min(maxWorldY, cy + r)
        var purgeOpts = {
            dim:         normDim,
            excludeLava: excludeLava,
            cylFloorY:   cylFloorY,
            rimShellRSq: rimShellRSq
        }

        var minChunkX = (cx - r) >> 4
        var maxChunkX = (cx + r) >> 4
        var minChunkZ = (cz - r) >> 4
        var maxChunkZ = (cz + r) >> 4

        // 开销门控 1：小半径球体直接单帧执行完毕，不创建后台分帧任务
        if (r <= CONFIG.smallSphereDirectRadius) {
            for (var scX = minChunkX; scX <= maxChunkX; scX++) {
                for (var scZ = minChunkZ; scZ <= maxChunkZ; scZ++) {
                    purgeChunkColumnFluids(level, scX, scZ, cx, cy, cz, rSq, y0, y1, useCylinder2D, purgeOpts)
                }
            }
            if (onDone != null) {
                try { onDone() } catch (eDone0) { logCatch('fluidPurge:onDone', eDone0) }
            }
            return true
        }

        var syncRSq    = syncInitR * syncInitR
        var rimR       = Math.max(0, radius - 40)
        var rimRSq     = rimR * rimR
        var columns    = []
        var rimColumns = []
        var syncStartMs = Date.now()

        for (var chX = minChunkX; chX <= maxChunkX; chX++) {
            var bx0   = chX << 4
            var bx1   = bx0 + 15
            var nearX = (cx < bx0) ? (bx0 - cx) : (cx > bx1 ? (cx - bx1) : 0)
            for (var chZ = minChunkZ; chZ <= maxChunkZ; chZ++) {
                var bz0   = chZ << 4
                var bz1   = bz0 + 15
                var nearZ = (cz < bz0) ? (bz0 - cz) : (cz > bz1 ? (cz - bz1) : 0)
                var nearDist2D = nearX * nearX + nearZ * nearZ
                if (nearDist2D > rSq) continue

                var midX         = (bx0 + 7.5) - cx
                var midZ         = (bz0 + 7.5) - cz
                var centerDistSq = midX * midX + midZ * midZ
                var isRimCol     = (centerDistSq >= rimRSq || nearDist2D >= rimRSq)
                if (isRimOnly && !isRimCol) continue

                if (syncInitR > 0 && nearDist2D <= syncRSq && (Date.now() - syncStartMs) < syncMaxMs) {
                    var syncStatus = purgeChunkColumnFluids(level, chX, chZ, cx, cy, cz, rSq, y0, y1, useCylinder2D, purgeOpts)
                    if (syncStatus === 0 && !isRimCol) continue
                }

                var colObj = {
                    chX:    chX,
                    chZ:    chZ,
                    distSq: centerDistSq,
                    isRim:  isRimCol
                }
                columns.push(colObj)
                if (isRimCol) rimColumns.push(colObj)
            }
        }

        columns.sort((a, b) => a.distSq - b.distSq)
        rimColumns.sort((a, b) => a.distSq - b.distSq)

        fluidPurgeJobs.push({
            dim:             normDim,
            columns:         columns,
            rimColumns:      rimColumns,
            hotColumns:      [],
            unloadedColumns: [],
            unloadedKeys:    {},
            index:           0,
            x:               cx,
            y:               cy,
            z:               cz,
            rSq:             rSq,
            rimShellRSq:     rimShellRSq,
            cylFloorY:       cylFloorY,
            y0:              y0,
            y1:              y1,
            useCylinder2D:   useCylinder2D,
            excludeLava:     excludeLava,
            sweepCooldown:   sweepCooldown,
            nextSweepTick:   0,
            loopsLeft:       isRimOnly ? 0 : Math.max(0, loops - 1),
            expireTick:      tickCounter + unloadedTtl,
            notifiedDone:    Boolean(isRimOnly),
            onDone:          onDone
        })
        return true
    }

    function triggerIncrementalFluidSweep(level, dim, cx, cy, cz, radius, opts) {
        var resolvedOpts = resolveWorldOpsOpts(opts)
        var normDim = normalizeDim(dim || dimOfLevel(level)) || 'minecraft:overworld'
        var exist   = findFluidPurgeJob(normDim, cx, cy, cz)
        if (exist != null) {
            exist.loopsLeft  = Math.max(exist.loopsLeft, 2)
            exist.expireTick = Math.max(exist.expireTick, tickCounter + 240)
            if (resolvedOpts.excludeLava || resolvedOpts.waterOnly) {
                exist.excludeLava = true
            }
            return true
        }
        var mergedOpts = {}
        for (var k in resolvedOpts) {
            if (Object.prototype.hasOwnProperty.call(resolvedOpts, k)) mergedOpts[k] = resolvedOpts[k]
        }
        mergedOpts.isRimOnlySweep = true
        return startSphereFluidPurge(level, normDim, cx, cy, cz, radius, mergedOpts)
    }

    // 严格在已加载区块中快速寻高（绝不触发未加载区块同步磁盘读取）：
    //   优先通过 LevelChunkSection.hasOnlyAir() 快速跳过空区段，定位最高非空气方块坐标 y（未加载时返回 null）
    function findLoadedSurfaceY(level, x, z, refY, searchUp, searchDown) {
        if (level == null || !isChunkLoaded(level, x, z)) return null
        var upSpan   = (searchUp != null && isFinite(Number(searchUp))) ? Math.max(0, Math.floor(Number(searchUp))) : 96
        var downSpan = (searchDown != null && isFinite(Number(searchDown))) ? Math.max(0, Math.floor(Number(searchDown))) : 32
        var topY     = Math.floor(refY + upSpan)
        var botY     = Math.floor(refY - downSpan)

        try {
            var col = getLoadedChunkSections(level, x >> 4, z >> 4)
            if (col.loaded && col.sections != null) {
                var lx = x & 15
                var lz = z & 15
                var minBY = col.minBuildY
                var maxSecIdx = Math.min(col.sections.length - 1, (topY - minBY) >> 4)
                var minSecIdx = Math.max(0, (botY - minBY) >> 4)
                for (var sIdx = maxSecIdx; sIdx >= minSecIdx; sIdx--) {
                    var sec = col.sections[sIdx]
                    if (sec == null || (typeof sec.hasOnlyAir === 'function' && sec.hasOnlyAir())) continue
                    var secBaseY = minBY + (sIdx << 4)
                    var startLy  = Math.min(15, topY - secBaseY)
                    var endLy    = Math.max(0, botY - secBaseY)
                    for (var ly = startLy; ly >= endLy; ly--) {
                        var st = sec.getBlockState(lx, ly, lz)
                        if (st != null && !(typeof st.isAir === 'function' && st.isAir())) {
                            var bid = extractStateIdCached(st)
                            if (bid != null && bid !== 'minecraft:air' && bid !== 'minecraft:cave_air' && bid !== 'minecraft:void_air') {
                                return secBaseY + ly
                            }
                        }
                    }
                }
                return Math.floor(refY)
            }
        } catch (eSecSurface) { }

        // 轻量回退：仅在已确认区块加载的前提下按步长寻高
        try {
            for (var y = topY; y > botY; y--) {
                var b = level.getBlock(x, y, z)
                if (b != null && b.id !== 'minecraft:air' && b.id !== 'minecraft:cave_air') return y
            }
        } catch (eFbSurface) { }
        return Math.floor(refY)
    }

    // 分帧圆环方块浇筑任务（严格跳过未加载区块 + 遵守全局帧时间预算 + 支持表层上方/内部替换）
    function startRingBlockJob(level, dim, cx, cy, cz, radius, opts) {
        if (level == null || !(radius > 0)) return false
        var options       = resolveWorldOpsOpts(opts)
        var normDim       = normalizeDim(dim || dimOfLevel(level)) || 'minecraft:overworld'
        var blockId       = String(options.blockId || 'minecraft:lava')
        var width         = (options.width != null && isFinite(Number(options.width))) ? Math.max(1, Math.floor(Number(options.width))) : 2
        var thickness     = (options.thickness != null && isFinite(Number(options.thickness))) ? Math.max(1, Math.floor(Number(options.thickness))) : 3
        var onDone        = (typeof options.onDone === 'function') ? options.onDone : null
        var circumference = Math.max(1, Math.floor(TWO_PI * radius))
        var seenCols      = {}
        var columns       = []

        for (var step = 0; step < circumference; step++) {
            var angle = (step / circumference) * TWO_PI
            var cosA  = Math.cos(angle)
            var sinA  = Math.sin(angle)
            for (var w = 0; w < width; w++) {
                var rr     = radius + w
                var px     = Math.floor(cx + cosA * rr)
                var pz     = Math.floor(cz + sinA * rr)
                var colKey = px + '|' + pz
                if (!seenCols[colKey]) {
                    seenCols[colKey] = true
                    columns.push([px, pz])
                    protectedRingCols[normDim + '|' + (px >> 4) + '|' + (pz >> 4)] = tickCounter + 1200
                }
            }
        }

        ringBlockJobs.push({
            dim:                 normDim,
            x:                   cx,
            y:                   cy,
            z:                   cz,
            blockId:             blockId,
            thickness:           thickness,
            columns:             columns,
            done:                0,
            placedCols:          0,
            skippedUnloadedCols: 0,
            totalCols:           columns.length,
            onDone:              onDone
        })
        return true
    }

    function hasActiveWorldOps() {
        return fluidPurgeJobs.length > 0 || ringBlockJobs.length > 0
    }

    function pollUnloadedFluidColumns(lv, job, pOpts, startMs, maxMs, totalRef) {
        if (job.unloadedColumns.length === 0 || tickCounter > job.expireTick || (tickCounter % 10) !== 0) return
        var remainingUnloaded = []
        var nextKeys = {}
        for (var uIdx = 0; uIdx < job.unloadedColumns.length; uIdx++) {
            var uCol = job.unloadedColumns[uIdx]
            var uKey = uCol.chX + '|' + uCol.chZ
            if (totalRef.count > 0 && (Date.now() - startMs) >= maxMs) {
                for (var rIdx = uIdx; rIdx < job.unloadedColumns.length; rIdx++) {
                    var rem = job.unloadedColumns[rIdx]
                    var rKey = rem.chX + '|' + rem.chZ
                    if (!nextKeys[rKey]) {
                        nextKeys[rKey] = true
                        remainingUnloaded.push(rem)
                    }
                }
                break
            }
            if (!isChunkLoaded(lv, uCol.chX << 4, uCol.chZ << 4)) {
                if (!nextKeys[uKey]) {
                    nextKeys[uKey] = true
                    remainingUnloaded.push(uCol)
                }
                continue
            }
            totalRef.count++
            var uStatus = purgeChunkColumnFluids(lv, uCol.chX, uCol.chZ, job.x, job.y, job.z, job.rSq, job.y0, job.y1, job.useCylinder2D, pOpts)
            if (uStatus === 1) {
                job.hotColumns.push(uCol)
                job.loopsLeft = Math.max(job.loopsLeft, 1)
            }
        }
        job.unloadedColumns = remainingUnloaded
        job.unloadedKeys    = nextKeys
    }

    function tickWorldOps(budgetMs) {
        if (!hasActiveWorldOps()) return 0
        var t0Ns           = nowNano()
        var startMs        = Date.now()
        var maxMs          = (budgetMs != null && budgetMs > 0) ? budgetMs : CONFIG.worldOpsTickBudgetMs
        var totalRef       = { count: 0 }

        // 1. 优先推进球体/柱体流体剥离队列
        for (var n = fluidPurgeJobs.length - 1; n >= 0; n--) {
            var job = fluidPurgeJobs[n]
            if (job == null) { fluidPurgeJobs.splice(n, 1); continue }
            var lv = resolveLevel(job.dim, null)
            if (lv == null) { fluidPurgeJobs.splice(n, 1); continue }

            var pOpts = {
                dim:         job.dim,
                excludeLava: job.excludeLava,
                cylFloorY:   job.cylFloorY,
                rimShellRSq: job.rimShellRSq
            }
            if (job.unloadedKeys == null) job.unloadedKeys = {}

            while (job.index < job.columns.length) {
                if (totalRef.count > 0 && ((Date.now() - startMs) >= maxMs || totalRef.count >= CONFIG.worldOpsMaxColsPerTick)) {
                    var dtEarly = (nowNano() - t0Ns) / 1000000.0
                    lastWorldOpsTickMs = dtEarly
                    if (dtEarly > maxWorldOpsTickMs) maxWorldOpsTickMs = dtEarly
                    return dtEarly
                }
                var col = job.columns[job.index]
                job.index++
                totalRef.count++
                var status = purgeChunkColumnFluids(lv, col.chX, col.chZ, job.x, job.y, job.z, job.rSq, job.y0, job.y1, job.useCylinder2D, pOpts)
                if (status === 2) {
                    var uKey = col.chX + '|' + col.chZ
                    if (!job.unloadedKeys[uKey]) {
                        job.unloadedKeys[uKey] = true
                        job.unloadedColumns.push(col)
                    }
                } else if (status === 1 || col.isRim) {
                    job.hotColumns.push(col)
                }
            }

            // 即使在复扫冷却等待期间，也定期轮询刚进入玩家视距的新加载区块，防止玩家飞向坑边时看见未剥离区块水墙
            pollUnloadedFluidColumns(lv, job, pOpts, startMs, maxMs, totalRef)

            if (job.loopsLeft > 0 && (job.hotColumns.length > 0 || (job.rimColumns && job.rimColumns.length > 0))) {
                // 相位锁定复扫冷却：等待 sweepCooldown tick（如 15 tick）后再启动下一轮热点/边界复扫，
                // 避免 5 轮复扫在爆炸最初 2 秒内空转耗尽，确保全程跟随 DE 冲击波炸开海床的节奏持续截断外围回灌水幕
                if (job.sweepCooldown > 0 && tickCounter < job.nextSweepTick) {
                    continue
                }
                job.loopsLeft--
                job.columns       = job.hotColumns.length > 0 ? job.hotColumns : job.rimColumns.slice()
                job.hotColumns    = []
                job.index         = 0
                job.nextSweepTick = tickCounter + (job.sweepCooldown || 15)
                continue
            }

            if (!job.notifiedDone) {
                job.notifiedDone = true
                if (job.onDone != null) {
                    try { job.onDone(job) } catch (eDone) { logCatch('fluidPurge:onDone', eDone) }
                }
            }

            if (job.unloadedColumns.length > 0 && tickCounter <= job.expireTick) {
                if (job.unloadedColumns.length > 0 || job.hotColumns.length > 0) {
                    continue
                }
            }

            fluidPurgeJobs.splice(n, 1)
        }

        // 2. 利用剩余帧时间预算推进圆环方块浇筑队列
        for (var m = ringBlockJobs.length - 1; m >= 0; m--) {
            var rJob = ringBlockJobs[m]
            if (rJob == null) { ringBlockJobs.splice(m, 1); continue }
            var rLv = resolveLevel(rJob.dim, null)
            if (rLv == null) { ringBlockJobs.splice(m, 1); continue }

            var colBudget = CONFIG.ringBlocksPerTick
            while (colBudget > 0 && rJob.done < rJob.columns.length) {
                if (totalRef.count > 0 && (Date.now() - startMs) >= maxMs) {
                    break
                }
                var cPair = rJob.columns[rJob.done]
                rJob.done++
                colBudget--
                totalRef.count++
                var px = cPair[0]
                var pz = cPair[1]
                // 严格跳过未加载区块，绝不触发磁盘同步加载卡死主线程
                if (!isChunkLoaded(rLv, px, pz)) {
                    rJob.skippedUnloadedCols = (rJob.skippedUnloadedCols || 0) + 1
                    continue
                }
                var sy = findLoadedSurfaceY(rLv, px, pz, rJob.y, 96, 16)
                if (sy == null) continue
                rJob.placedCols = (rJob.placedCols || 0) + 1
                protectedRingCols[rJob.dim + '|' + (px >> 4) + '|' + (pz >> 4)] = tickCounter + 1200
                // 从表面上方 1 格 (sy + 1) 及表层向下浇筑：保护基岩、门框、命令方块及带 BlockEntity 的容器不被覆盖
                for (var d = -1; d < rJob.thickness - 1; d++) {
                    try {
                        var ty = sy - d
                        var b  = rLv.getBlock(px, ty, pz)
                        if (b == null) continue
                        var bid = String(b.id || '')
                        if (RING_PROTECTED_BLOCK_IDS[bid] || b.entity != null) continue
                        if (bid === 'minecraft:air' || bid === 'minecraft:cave_air' || d === 0) {
                            b.set(rJob.blockId)
                        }
                    } catch (eSetR) { }
                }
            }

            if (rJob.done >= rJob.columns.length) {
                ringBlockJobs.splice(m, 1)
                if (rJob.onDone != null) {
                    try { rJob.onDone(rJob) } catch (eRingDone) { logCatch('ringJob:onDone', eRingDone) }
                }
            }
        }

        var dtTotal = (nowNano() - t0Ns) / 1000000.0
        lastWorldOpsTickMs = dtTotal
        if (dtTotal > maxWorldOpsTickMs) maxWorldOpsTickMs = dtTotal
        return dtTotal
    }

    if (typeof ServerEvents !== 'undefined' && ServerEvents != null && typeof ServerEvents.loaded === 'function') {
        ServerEvents.loaded(function (event) {
            try {
                if (event != null && event.server != null) SERVER_REF = event.server
            } catch (eLd) {
                logCatch('ServerEvents.loaded', eLd)
            }
        })
    }

    ServerEvents.tick(function (event) {
        try {
            if (event != null && event.server != null) SERVER_REF = event.server
            tickCounter++
            if (SERVER_REF == null) return
            if (hasActiveWorldOps()) {
                tickWorldOps(CONFIG.worldOpsTickBudgetMs)
            }
        } catch (eTick) {
            logCatch('ServerEvents.tick', eTick)
        }
    })

    try {
        ServerEvents.unloaded(function () {
            try {
                SERVER_REF            = null
                fluidPurgeJobs.length = 0
                ringBlockJobs.length  = 0
                protectedRingCols     = {}
            } catch (eUnl) {
                logCatch('ServerEvents.unloaded', eUnl)
            }
        })
    } catch (eRegUnl) {
        logCatch('registerServerUnloaded', eRegUnl)
    }

    function getStats() {
        return {
            stateIdCacheSize:    stateIdCache.size,
            fluidPurgeJobsCount: fluidPurgeJobs.length,
            ringBlockJobsCount:  ringBlockJobs.length,
            lastWorldOpsTickMs:  lastWorldOpsTickMs,
            maxWorldOpsTickMs:   maxWorldOpsTickMs
        }
    }

    var worldOpsApi = {
        VERSION:                      VERSION,
        CONFIG:                       CONFIG,
        getStats:                     getStats,
        extractBlockId:               extractBlockId,
        isChunkLoaded:                isChunkLoaded,
        makePosKey:                   makePosKey,
        normalizeDim:                 normalizeDim,
        dimOfLevel:                   dimOfLevel,
        resolveLevel:                 resolveLevel,
        getLoadedChunkSections:       getLoadedChunkSections,
        purgeChunkColumnFluids:       purgeChunkColumnFluids,
        startSphereFluidPurge:        startSphereFluidPurge,
        triggerIncrementalFluidSweep: triggerIncrementalFluidSweep,
        findLoadedSurfaceY:           findLoadedSurfaceY,
        startRingBlockJob:            startRingBlockJob,
        hasActiveWorldOps:            hasActiveWorldOps,
        registerPreset:               function (name, specOrFn) { return WORLD_OPS_PRESETS.register(name, specOrFn) },
        preset:                       function (name, overrides) { return WORLD_OPS_PRESETS.resolve(name, overrides) },
        listPresets:                  function () { return WORLD_OPS_PRESETS.list() },
        removePreset:                 function (name) { return WORLD_OPS_PRESETS.remove(name) }
    }
    global.EpiphyWorldOps = worldOpsApi

    NATIVE.registerDebugProvider({
        name:    'world_ops',
        label:   '地形批处理引擎 (WorldOps)',
        order:   21,
        summary: () => {
            var s = getStats()
            return `fluidJobs=${s.fluidPurgeJobsCount} | ringJobs=${s.ringBlockJobsCount} | lastTick=${s.lastWorldOpsTickMs.toFixed(2)}ms (max=${s.maxWorldOpsTickMs.toFixed(2)}ms)`
        },
        detail: () => {
            var s = getStats()
            return [
                `fluidPurgeJobsCount: ${s.fluidPurgeJobsCount}`,
                `ringBlockJobsCount: ${s.ringBlockJobsCount}`,
                `lastWorldOpsTickMs: ${s.lastWorldOpsTickMs.toFixed(2)}ms`,
                `maxWorldOpsTickMs: ${s.maxWorldOpsTickMs.toFixed(2)}ms`,
                `stateIdCacheSize: ${s.stateIdCacheSize}`
            ]
        },
        metrics: getStats,
        check: () => [
            {
                name:   'world_ops_jobs_bounded',
                ok:     fluidPurgeJobs.length + ringBlockJobs.length < 32,
                detail: `activeJobs=${fluidPurgeJobs.length + ringBlockJobs.length}`
            }
        ]
    })
})()
