// ============================================================================
//  Epiphy 的小玩意 —— 功能测试组件 ([rnfmabj-测试] 指令广播方块 & [英佩瑞斯-测试中] 局部 3D 星轨长剑)
//  许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
//  放置位置：kubejs/startup_scripts/小玩意与案例/Epiphy的小玩意_功能测试.js
//  依赖组件：
//    - 原生模组 epiphy-fx3d      (通过 V7 声明式语法 on='fx3d.item@2' 绑定物品 3D 几何与核心着色器)
//    - 原生模组 epiphy-surface2d (通过 V7 声明式语法 on='surface2d.block@1' 绑定方块周围平面富文本广播)
//    - kubejs/client_scripts/通用组件/Epiphy的-音频播放器.js     (EpiphyAudioClient)
//    - kubejs/server_scripts/通用组件/Epiphy的-音频组件.js       (global.EpiphyAudio)
//    - kubejs/startup_scripts/通用组件/创造模式栏-epiphy.js
// ============================================================================

;(function () {
    var BLOCK_ID       = 'epiphy:rnfmabj_test'
    var SWORD_ID       = 'epiphy:imperius_test'
    var SWORD_NAME     = '英佩瑞斯-测试中'
    var SWORD_DAMAGE   = 50.0
    // 公开仓库因版权与体积原因不随库分发 children_of_the_city.ogg（详见 docs/audio-assets.md）；
    // 仍保留该 SoundEvent 槽位供本地自备或替换为自定义音频，缺省时测试方块的其余功能可正常运行。
    var SOUND_ID       = 'epiphy:children_of_the_city'
    var DANMAKU_GROUP  = 'rnfmabj_test'
    var EFFECT_RADIUS  = 30
    var EMIT_STEP_TICK = 140 // 约 7.0 秒推送一条新弹幕（配合 64ms/字慢速打字与停留时长，避免屏幕拥挤）

    var PRESCRIPT_TEXTS = [
        '致{random_player} :制作便当，在下午1点时于11区内的垃圾桶上享用它。',
        '致{random_player} :在时针位于7与8之间时制作蛋白酥皮奶油卷筒并一边看电影一边享用它。',
        '致{random_player} :和你今天遇到的前五个人中的第5位进行折手指游戏。手指折下去时需要被折断。',
        '致{random_player} :将你所遇到的第62个人的指甲修剪整齐。',
        '致{random_player} :抚摸5次用四足行走的动物。',
        '致{random_player} :通过旋转转盘选出某个被指定的人并朝他扔蛋糕。',
        '致{random_player} :吃放置在常温环境下的螃蟹与熟透了的柿子，每样各吃8个。',
        '致{random_player} :在屋顶的围栏上大声喊出你所厌恶的人的名字后跳下屋顶。屋顶距离地面的高度无关紧要。',
        '致{random_player} :将用餐后余下的碗全部丢弃。',
        '致{random_player} :于接受指令后的第二天早上睁开眼睛时便立刻喝下3杯水。',
        '致{random_player} :与居住在同一栋楼中的居民们一同进行一场目的地为7区的赛跑比赛。每隔23分钟便测量一次距离，测量距离时与7区相距最远的人将会被淘汰。',
        '致{random_player} :在3天内织好一条带有蝴蝶图案的围巾。',
        '致{random_player} :随意地拨一通电话。为接电话的人送上新年贺词。',
        '致{random_player} :在白色的墙壁上看到绿色。',
        '致{random_player} :在你肚子饿时吃添加了洋葱的鸡肉奶酪汉堡。',
        '致{random_player} :折39个纸鹤并令它们在屋顶上飞扬。',
        '致{random_player} :把首个在职场中大声训斥你的人的耳朵剪掉。',
        '致{random_player} :与和自己视线相交了的人打招呼。',
        '致{random_player} :立刻回家。有狗在家门前叫过一次后才可以出来。',
        '致{random_player} :身着淡绿色的衣物并在三角形的街道上走十步。'
    ]

    function registerToEpiphyTab(itemId) {
        if (global.EpiphyCreativeTab && typeof global.EpiphyCreativeTab.add === 'function') {
            global.EpiphyCreativeTab.add(itemId)
            return
        }
        if (!Array.isArray(global.EpiphyCreativeTabQueue)) {
            global.EpiphyCreativeTabQueue = []
        }
        if (global.EpiphyCreativeTabQueue.indexOf(itemId) < 0) {
            global.EpiphyCreativeTabQueue.push(itemId)
        }
    }

    // ======================================================================== 1. 注册方块、音效与创造模式物品栏
    StartupEvents.registry('sound_event', function (event) {
        event.create(SOUND_ID)
    })

    StartupEvents.registry('block', function (event) {
        event.create(BLOCK_ID)
            .displayName('[rnfmabj-测试]')
            .soundType('WOOD')
            .hardness(1.0)
            .resistance(1.0)
            .textureAll('minecraft:block/oak_planks')
            .texture('all', 'minecraft:block/oak_planks')

        registerToEpiphyTab(BLOCK_ID)
    })

    StartupEvents.registry('item', function (event) {
        var sb = event.create(SWORD_ID, 'sword')
        if (sb != null) {
            if (typeof sb.displayName === 'function') sb.displayName(SWORD_NAME)
            if (typeof sb.tier === 'function') sb.tier('netherite')
            if (typeof sb.attackDamageBaseline === 'function') sb.attackDamageBaseline(SWORD_DAMAGE)
            if (typeof sb.attackDamageBonus === 'function') sb.attackDamageBonus(0.0)
            if (typeof sb.maxDamage === 'function') sb.maxDamage(0)
            if (typeof sb.unstackable === 'function') sb.unstackable()
            if (typeof sb.modifyTier === 'function') {
                sb.modifyTier(function (tier) {
                    if (tier != null) {
                        tier.uses              = 0
                        tier.attackDamageBonus = 0.0
                        tier.enchantmentValue  = 22
                    }
                })
            }
            if (typeof sb.texture === 'function') sb.texture('epiphy:item/imperius_test')
            if (typeof sb.parentModel === 'function') sb.parentModel('minecraft:item/handheld')
            if (typeof sb.tag === 'function') {
                sb.tag('minecraft:swords')
                sb.tag('forge:tools/swords')
            }
        }

        registerToEpiphyTab(SWORD_ID)
    })

    registerToEpiphyTab(BLOCK_ID)
    registerToEpiphyTab(SWORD_ID)

    try {
        var RegistryInfo     = Java.loadClass('dev.latvian.mods.kubejs.registry.RegistryInfo')
        var ResourceLocation = Java.loadClass('net.minecraft.resources.ResourceLocation')
        var rl               = new ResourceLocation(BLOCK_ID)
        var blockBuilder     = RegistryInfo.BLOCK.objects.get(rl)
        if (blockBuilder != null) {
            blockBuilder.textureAll('minecraft:block/oak_planks')
            blockBuilder.texture('all', 'minecraft:block/oak_planks')
        }
        var swordRl          = new ResourceLocation(SWORD_ID)
        var swordBuilder     = RegistryInfo.ITEM.objects.get(swordRl)
        if (swordBuilder != null) {
            swordBuilder.texture('epiphy:item/imperius_test')
            swordBuilder.parentModel('minecraft:item/handheld')
        }
    } catch (ePatch) { }

    // ======================================================================== 2. 音频预设（统一注册至 EpiphyNative 原生跨阶段预设域）
    var AUDIO_PRESET_ID = 'rnfmabj_test_bgm'
    var NATIVE_BRIDGE   = (typeof EpiphyNative !== 'undefined' && EpiphyNative != null)
        ? EpiphyNative
        : ((typeof global !== 'undefined' && global != null && global.EpiphyNative != null) ? global.EpiphyNative : null)

    if (NATIVE_BRIDGE && typeof NATIVE_BRIDGE.openPresetDomain === 'function') {
        NATIVE_BRIDGE.openPresetDomain('audio').register(AUDIO_PRESET_ID, {
            sound:            SOUND_ID,
            category:         'records',
            range:            EFFECT_RADIUS,
            volume:           1.0,
            loop:             true,
            duckMusic:        true,
            falloff:          'smooth',
            fadeIn:           '1s',
            fadeOut:          '1s',
            outOfRangeMode:   'mute',
            conflictMode:     'merge',
            conflictScope:    'sound',
            stopOnBlockBreak: true
        })
    }

    var audioBindingSpec = {
        sound:         SOUND_ID,
        category:      'records',
        range:         EFFECT_RADIUS,
        volume:        1.0,
        loop:          true,
        duckMusic:     true,
        falloff:       'smooth',
        fadeIn:        '1s',
        fadeOut:       '1s',
        mergeClusters: true
    }
    if (global.EpiphyAudio && typeof global.EpiphyAudio.bindBlock === 'function') {
        global.EpiphyAudio.bindBlock(BLOCK_ID, audioBindingSpec)
    }

    // ======================================================================== 3. 案例装配：统一通过 V7 声明式语法向原生控制总线绑定 2D 方块弹幕与 3D 物品特效
    var IMPERIUS_SHADER_ID = 'epiphy:epiphy_cosmos'

    var showcaseV7Manifest = {
        format: 7,
        programId: 'epiphy_showcase_gadgets',
        owner: 'epiphy',
        defaults: {
            common: { namespace: 'epiphy', group: DANMAKU_GROUP }
        },
        run: [
            {
                on: 'surface2d.block@1',
                op: 'bind',
                target: BLOCK_ID,
                params: {
                    radius:            '30 block',
                    interval:          '140 tick',
                    conflictMode:      'merge',
                    clearOnBreak:      true,
                    textPool:          PRESCRIPT_TEXTS,
                    scale:             [1.15, 1.60],
                    color:             0x8CE6FF,
                    outline:           'glow',
                    outlineColor:      0xD82038,
                    outlineWidth:      1.05,
                    shadow:            false,
                    letterSpacing:     1.0,
                    letterSpacingMode: 'relative',
                    pos:               'spread',
                    tilt:              [-40, 40],
                    typewriter:        true,
                    charMs:            64,
                    duration:          130,
                    fade:              'blur',
                    fadeOut:           28,
                    shake:             'per_char',
                    charShakeStyle:    'horizontal_step',
                    charShakeShiftX:   0.31,
                    charShakeShiftY:   0.36,
                    charShakeSwayX:    0.32,
                    charShakeSwayY:    0.22,
                    charShakeRotDeg:   2.5,
                    charShakeWin:      0.38,
                    charShakeSnap:     true,
                    shakeFreq:         800,
                    shakeAmp:          0.75,
                    avoidOverlap:      true,
                    minSepX:           0.28,
                    minSepY:           0.22,
                    maxGroup:          3
                }
            },
            {
                on: 'fx3d.item@2',
                op: 'bind',
                target: SWORD_ID,
                params: {
                    shaders: [
                        {
                            id: IMPERIUS_SHADER_ID,
                            vertexFormat: 'POSITION_COLOR_TEX',
                            uniforms: ['EpiphyTime', 'EpiphyYawPitch', 'EpiphyGuiMode']
                        }
                    ],
                    materials: {
                        ribbon_glow: { texture: 'epiphy:textures/effect/glow_ribbon.png', blend: 'additive', blur: true },
                        star_flare: { texture: 'epiphy:textures/effect/star_flare.png', blend: 'additive', blur: true }
                    },
                    model: { renderBase: true, flushBase: true },
                    frame: {
                        pixelCanvas: 64,
                        pixelOrigin: [23.4, 42.3, 0.5],
                        axisDir: [0.698, 0.716]
                    },
                    motion: { speed: 1.0, attackExpand: 0.45 },
                    lod: { guiScale: 0.86 },
                    layers: [
                        {
                            id: 'cosmos_window',
                            type: 'surface_overlay',
                            visibleIn: 'all',
                            shader: IMPERIUS_SHADER_ID,
                            texture: 'epiphy:textures/item/imperius_test_cosmos_mask.png',
                            blend: 'translucent',
                            blur: false,
                            depthWrite: true,
                            flushAfter: true,
                            geometry: { zFront: 0.5318, zBack: 0.4682 },
                            uniforms: {
                                EpiphyTime: 'time',
                                EpiphyYawPitch: 'viewYawPitch',
                                EpiphyGuiMode: 'isGui'
                            }
                        },
                        {
                            id: 'primary_gold_ring',
                            type: 'ribbon_ring',
                            visibleIn: 'all',
                            material: 'epiphy:ribbon_glow',
                            markerMaterial: 'epiphy:star_flare',
                            transform: { axisOffset: 12.2, tiltU: 0.34, tiltV: 0.14, spinSpeed: 0.58, scaleWithAttack: 'uniform' },
                            geometry: {
                                radius: 10.6, width: 0.58, segments: 40,
                                color: 0xE89B24, colorEnd: 0xF5749E,
                                coreColor: 0xFFCE6A, coreColorEnd: 0xFFA2C4,
                                alpha: 158, crossAlpha: 88, gradientCycles: 2, pulseAmp: 0.18, pulseFreq: 2,
                                ticks: 16, markers: 3, markerRadius: 2.10, markerColor: 0xFFE39E
                            }
                        },
                        {
                            id: 'inner_astral_arc_a',
                            type: 'ribbon_ring',
                            visibleIn: 'all',
                            material: 'epiphy:ribbon_glow',
                            markerMaterial: 'epiphy:star_flare',
                            transform: { axisOffset: 12.2, tiltU: 0.34, tiltV: 0.14, spinSpeed: -0.95, scaleWithAttack: 'uniform' },
                            geometry: {
                                radius: 8.1, width: 0.46, segments: 24,
                                arcStart: 0.0, arcSpan: 2.25,
                                color: 0x7A3CFF, colorEnd: 0x1CC8FF,
                                coreColor: 0xA878FF, coreColorEnd: 0x7CE6FF,
                                alpha: 156, crossAlpha: 84,
                                ticks: 0, markers: 1, markerRadius: 1.75, markerColor: 0x9EE8FF
                            }
                        },
                        {
                            id: 'inner_astral_arc_b',
                            type: 'ribbon_ring',
                            visibleIn: 'all',
                            material: 'epiphy:ribbon_glow',
                            markerMaterial: 'epiphy:star_flare',
                            transform: { axisOffset: 12.2, tiltU: 0.34, tiltV: 0.14, spinSpeed: -0.95, scaleWithAttack: 'uniform' },
                            geometry: {
                                radius: 8.1, width: 0.46, segments: 24,
                                arcStart: 3.141592653589793, arcSpan: 2.25,
                                color: 0xF24496, colorEnd: 0xFFBC4A,
                                coreColor: 0xFF8CC4, coreColorEnd: 0xFFE08C,
                                alpha: 156, crossAlpha: 84,
                                ticks: 0, markers: 1, markerRadius: 1.75, markerColor: 0xFFD8E8
                            }
                        },
                        {
                            id: 'outer_celestial_ring',
                            type: 'ribbon_ring',
                            visibleIn: 'hand',
                            material: 'epiphy:ribbon_glow',
                            markerMaterial: 'epiphy:star_flare',
                            transform: { axisOffset: 15.2, tiltU: -0.54, tiltV: -0.20, spinSpeed: -0.44, scaleWithAttack: 'uniform' },
                            geometry: {
                                radius: 13.0, width: 0.52, segments: 44,
                                waveAmp: 0.55, waveFreq: 3,
                                color: 0x7B42FF, colorEnd: 0x1FD2FF,
                                coreColor: 0xB88BFF, coreColorEnd: 0x7CEBFF,
                                alpha: 152, crossAlpha: 82, gradientCycles: 2, pulseAmp: 0.22, pulseFreq: 3,
                                ticks: 0, markers: 2, markerRadius: 2.25, markerColor: 0xB8D8FF
                            }
                        },
                        {
                            id: 'dual_spiral_threads',
                            type: 'ribbon_helix',
                            visibleIn: 'hand',
                            material: 'epiphy:ribbon_glow',
                            nodeMaterial: 'epiphy:star_flare',
                            transform: { axisOffset: 0.0, spinSpeed: 1.05, scaleWithAttack: 'radial' },
                            geometry: {
                                steps: 40, start: 8.5, span: 45.5,
                                minRadius: 6.4, radius: 8.8, ellipticZ: 1.0,
                                freq: 0.185, width: 0.48, pulseAmp: 0.18, pulseFreq: 2,
                                nodes: 3, nodeRadius: 1.55, nodeAlpha: 162,
                                strands: [
                                    {
                                        phase: 0.0,
                                        color: 0xF24496, colorEnd: 0xF5AD3C,
                                        coreColor: 0xFF8CC4, coreColorEnd: 0xFFD978,
                                        alpha: 154, crossAlpha: 86
                                    },
                                    {
                                        phase: 3.141592653589793,
                                        color: 0x1CC8FF, colorEnd: 0x8A4FFF,
                                        coreColor: 0x7CE6FF, coreColorEnd: 0xC49BFF,
                                        alpha: 154, crossAlpha: 86
                                    }
                                ]
                            }
                        },
                        {
                            id: 'floating_star_flares',
                            type: 'sprite_cluster',
                            visibleIn: 'hand',
                            material: 'epiphy:star_flare',
                            transform: { orbitSpeeds: [0.40, -0.32], bobAmp: 0.85, bobFreq: 1.05, scaleWithAttack: 'radial' },
                            geometry: {
                                count: 6, groups: 2, spanStart: 12.0, spanLength: 38.0,
                                orbitMin: 8.0, orbitMax: 12.2, ellipticZ: 1.0,
                                spriteMin: 1.70, spriteMax: 2.45,
                                palette: [0xFF72B8, 0x38D4FF, 0xFFCE63, 0xA86EFF],
                                alpha: 150
                            }
                        }
                    ]
                }
            }
        ]
    }

    function submitShowcaseV7Bindings() {
        var bus = (typeof EpiphyControlBus !== 'undefined' && EpiphyControlBus != null)
            ? EpiphyControlBus
            : ((typeof global !== 'undefined' && global != null) ? global.EpiphyControlBus : null)
        if (bus != null && typeof bus.submitV7 === 'function') {
            var res = bus.submitV7(showcaseV7Manifest)
            if (!res.valid && res.errors) {
                console.warn('[EpiphyShowcase] V7 绑定未通过: ' + res.errors)
            }
            return
        }
        var nat = (typeof EpiphyNative !== 'undefined' && EpiphyNative != null)
            ? EpiphyNative
            : ((typeof global !== 'undefined' && global != null) ? global.EpiphyNative : null)
        if (nat != null && typeof nat.submitV7Program === 'function') {
            nat.submitV7Program(showcaseV7Manifest)
        }
    }

    StartupEvents.init(function () {
        submitShowcaseV7Bindings()
    })
})()
