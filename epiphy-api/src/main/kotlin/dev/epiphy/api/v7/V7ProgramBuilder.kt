// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

/**
 * 面向开发者的强类型 V7 API 前端（Builder / DSL），产出不可变纯数据 [V7ProgramManifest]。
 *
 * 定位边界：
 * - 开发者在 Kotlin / Java / KubeJS 中调用强类型 API 构造清单，避免手工拼写笨重 JSON；
 * - 产出物与 [V7ProgramParser.parseUntrusted] 解析 DataPack JSON 得到的 [V7ProgramManifest] 完全同构，
 *   统一经由 [V7ProgramRuntime] 的两阶段验证与加载管线执行。
 *
 * 已知边界：
 * - [V7ProgramBuilder] 实例自身为非线程安全的可变构造器，仅限在单线程内构建完成后导出不可变 [V7ProgramManifest] 再跨线程传递。
 */
object V7Program {
    @JvmStatic
    fun create(owner: String, programId: String = owner, block: V7ProgramBuilder.() -> Unit): V7ProgramManifest {
        val b = V7ProgramBuilder(owner, programId)
        b.block()
        return b.build()
    }

    @JvmStatic
    fun builder(owner: String, programId: String = owner): V7ProgramBuilder = V7ProgramBuilder(owner, programId)
}

class V7ProgramBuilder(
    private val owner: String,
    private val programId: String = owner
) {
    private val locals = LinkedHashMap<String, Any?>()
    private var conflictPolicy = V7ConflictPolicy.REJECT
    private val defineShaders = LinkedHashMap<String, Map<String, Any?>>()
    private val defineMaterials = LinkedHashMap<String, Map<String, Any?>>()
    private val definePresets = LinkedHashMap<String, Map<String, Any?>>()

    private var commonDefaults = V7CommonDefaults(namespace = owner)
    private var runtimeDefaults = V7RuntimeDefaults()
    private val vars = LinkedHashMap<String, V7TypedValue>()
    private val steps = ArrayList<V7RunStep>()

    fun onConflict(policy: V7ConflictPolicy): V7ProgramBuilder = apply {
        this.conflictPolicy = policy
    }

    fun local(key: String, value: Any?): V7ProgramBuilder = apply {
        require(key.isNotBlank()) { "Local key must not be blank" }
        locals[key.trim()] = value
    }

    fun localMaterial(name: String, spec: Map<String, Any?>): V7ProgramBuilder = apply {
        require(name.isNotBlank()) { "Local material name must not be blank" }
        val existing = locals["materials"]
        val mats: MutableMap<String, Any?> = when (existing) {
            null -> LinkedHashMap<String, Any?>().also { locals["materials"] = it }
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                existing as MutableMap<String, Any?>
            }
            is Map<*, *> -> {
                val copy = LinkedHashMap<String, Any?>()
                for ((k, v) in existing) {
                    if (k != null) copy[k.toString()] = v
                }
                locals["materials"] = copy
                copy
            }
            else -> throw IllegalStateException(
                "Cannot register localMaterial '$name': locals['materials'] already holds non-map value of type ${existing::class.java.simpleName}"
            )
        }
        mats[name.trim()] = LinkedHashMap(spec)
    }

    fun defineShader(id: String, format: String = "POSITION_COLOR_TEX", uniforms: List<String> = emptyList()): V7ProgramBuilder = apply {
        defineShaders[qualifyIfNeeded(id)] = linkedMapOf(
            "format" to format,
            "uniforms" to uniforms.toList()
        )
    }

    fun defineMaterial(id: String, spec: Map<String, Any?>): V7ProgramBuilder = apply {
        defineMaterials[qualifyIfNeeded(id)] = LinkedHashMap(spec)
    }

    fun definePreset(id: String, capability: String, spec: Map<String, Any?>): V7ProgramBuilder = apply {
        val merged = LinkedHashMap<String, Any?>()
        merged["capability"] = capability.trim()
        merged.putAll(spec)
        definePresets[qualifyIfNeeded(id)] = merged
    }

    fun commonDefaults(
        namespace: String = owner,
        group: String = "default",
        units: V7UnitContext = V7UnitContext()
    ): V7ProgramBuilder = apply {
        this.commonDefaults = V7CommonDefaults(namespace = namespace, group = group, units = units)
    }

    fun runtimeDefaults(
        tier: String = "normal",
        lifeMode: String = "timed",
        priority: Int = 50,
        renderPriority: Int = 50,
        includeOnce: Boolean = false,
        restart: Boolean = false,
        cost: Int = 1
    ): V7ProgramBuilder = apply {
        this.runtimeDefaults = V7RuntimeDefaults(tier, lifeMode, priority, renderPriority, includeOnce, restart, cost)
    }

    fun variable(name: String, value: V7TypedValue): V7ProgramBuilder = apply {
        require(name.isNotBlank()) { "Variable name must not be blank" }
        vars[name.trim()] = value
    }

    fun step(
        on: String,
        op: String,
        target: String? = null,
        meta: Map<String, Any?> = emptyMap(),
        params: Map<String, Any?> = emptyMap()
    ): V7ProgramBuilder = apply {
        steps.add(
            V7RunStep(
                on = V7CapabilityRef.parse(on),
                op = op.trim(),
                target = target?.trim()?.takeIf { it.isNotEmpty() },
                meta = LinkedHashMap(meta),
                params = LinkedHashMap(params)
            )
        )
    }

    fun build(): V7ProgramManifest = V7ProgramManifest(
        format = V7Format.CURRENT_FORMAT,
        owner = owner.trim(),
        programId = programId.trim().ifEmpty { owner.trim() },
        locals = LinkedHashMap(locals),
        define = V7DefineBlock(
            onConflict = conflictPolicy,
            shaders = LinkedHashMap(defineShaders),
            materials = LinkedHashMap(defineMaterials),
            presets = LinkedHashMap(definePresets)
        ),
        defaults = V7Defaults(
            common = commonDefaults,
            runtime = runtimeDefaults,
            vars = LinkedHashMap(vars)
        ),
        run = steps.toList()
    )

    private fun qualifyIfNeeded(id: String): String {
        val clean = id.trim()
        return if (':' in clean) clean else "${owner.trim()}:$clean"
    }
}

/**
 * 不可信纯数据输入解析器（适用于 KubeJS 传入对象或未来 DataPack JSON 反序列化）。
 *
 * 防护边界：
 * - 限制最大嵌套深度（[V7Format.MAX_TREE_DEPTH]）与单清单步数/定义项上限；
 * - 拒绝非有限浮点（NaN / Infinity）与非法宿主闭包/可执行对象；
 * - 显式禁止在清单中书写 `requires.modules` 或任何模块发行版本号字段。
 */
object V7ProgramParser {

    @JvmStatic
    @JvmOverloads
    fun parseUntrusted(raw: Map<*, *>, fallbackProgramId: String? = null): V7ProgramManifest {
        validateSanitizedTree(raw, depth = 0, path = "root")

        val fmt = (raw["format"] as? Number)?.toInt() ?: V7Format.CURRENT_FORMAT
        require(fmt == V7Format.CURRENT_FORMAT) {
            "Unsupported V7 manifest format '$fmt' (expected ${V7Format.CURRENT_FORMAT})"
        }
        require(!raw.containsKey("requires")) {
            "V7 manifests do not declare a manual 'requires' block; dependencies are inferred from run[].on and define.presets[].capability"
        }

        val owner = raw["owner"]?.toString()?.trim().orEmpty()
        require(V7Format.OWNER_REGEX.matches(owner)) {
            "Invalid or missing manifest 'owner': '$owner' (must match ${V7Format.OWNER_REGEX.pattern})"
        }
        val programId = raw["programId"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackProgramId?.trim()?.takeIf { it.isNotEmpty() }
            ?: owner

        val locals = copyStringMap(raw["locals"] as? Map<*, *>)
        val define = parseDefineBlock(raw["define"] as? Map<*, *>)
        val defaults = parseDefaults(owner, raw["defaults"] as? Map<*, *>)
        val runSteps = parseRunSteps(raw["run"] as? List<*>)

        return V7ProgramManifest(
            format = fmt,
            owner = owner,
            programId = programId,
            locals = locals,
            define = define,
            defaults = defaults,
            run = runSteps
        )
    }

    private fun parseDefineBlock(raw: Map<*, *>?): V7DefineBlock {
        if (raw == null) return V7DefineBlock()
        val policy = V7ConflictPolicy.parse(raw["onConflict"]?.toString())
        val shaders = parseNestedDefMap(raw["shaders"] as? Map<*, *>)
        val materials = parseNestedDefMap(raw["materials"] as? Map<*, *>)
        val presets = parseNestedDefMap(raw["presets"] as? Map<*, *>)
        val block = V7DefineBlock(policy, shaders, materials, presets)
        require(block.totalCount <= V7Format.MAX_DEFINES_PER_PROGRAM) {
            "Define count ${block.totalCount} exceeds cap ${V7Format.MAX_DEFINES_PER_PROGRAM}"
        }
        return block
    }

    private fun parseDefaults(owner: String, raw: Map<*, *>?): V7Defaults {
        if (raw == null) return V7Defaults(common = V7CommonDefaults(namespace = owner))
        val commonMap = raw["common"] as? Map<*, *>
        val unitsMap = commonMap?.get("units") as? Map<*, *>
        val units = if (unitsMap != null) {
            V7UnitContext(
                itemLengthUnit = unitsMap["item"]?.toString()?.let(V7UnitContext.ItemLengthUnit::parse)
                    ?: V7UnitContext.ItemLengthUnit.PX_64,
                worldLengthUnit = unitsMap["world"]?.toString()?.let(V7UnitContext.WorldLengthUnit::parse)
                    ?: V7UnitContext.WorldLengthUnit.BLOCK,
                angleUnit = unitsMap["angle"]?.toString()?.let(V7UnitContext.AngleUnit::parse)
                    ?: V7UnitContext.AngleUnit.DEG,
                durationUnit = unitsMap["time"]?.toString()?.let(V7UnitContext.DurationUnit::parse)
                    ?: V7UnitContext.DurationUnit.MS,
                rateBase = unitsMap["rateBase"]?.toString()?.trim()?.ifEmpty { "s" } ?: "s"
            )
        } else {
            V7UnitContext()
        }
        val common = V7CommonDefaults(
            namespace = commonMap?.get("namespace")?.toString()?.trim()?.ifEmpty { owner } ?: owner,
            group = commonMap?.get("group")?.toString()?.trim()?.ifEmpty { "default" } ?: "default",
            units = units
        )

        val rtMap = raw["runtime"] as? Map<*, *>
        val runtime = if (rtMap != null) {
            V7RuntimeDefaults(
                tier = rtMap["tier"]?.toString()?.trim()?.ifEmpty { "normal" } ?: "normal",
                lifeMode = rtMap["lifeMode"]?.toString()?.trim()?.ifEmpty { "timed" } ?: "timed",
                priority = (rtMap["priority"] as? Number)?.toInt() ?: 50,
                renderPriority = (rtMap["renderPriority"] as? Number)?.toInt() ?: 50,
                includeOnce = (rtMap["includeOnce"] as? Boolean) ?: false,
                restart = (rtMap["restart"] as? Boolean) ?: false,
                cost = ((rtMap["cost"] as? Number)?.toInt() ?: 1).coerceAtLeast(0)
            )
        } else {
            V7RuntimeDefaults()
        }

        val varsMap = raw["vars"] as? Map<*, *>
        val parsedVars = LinkedHashMap<String, V7TypedValue>()
        if (varsMap != null) {
            for ((k, v) in varsMap) {
                val name = k?.toString()?.trim().orEmpty()
                require(name.isNotEmpty()) { "Variable name in defaults.vars must not be blank" }
                parsedVars[name] = V7Values.parseUntrustedVar(v, "defaults.vars.$name")
            }
        }
        return V7Defaults(common = common, runtime = runtime, vars = parsedVars)
    }

    private fun parseRunSteps(rawList: List<*>?): List<V7RunStep> {
        if (rawList == null) return emptyList()
        require(rawList.size <= V7Format.MAX_RUN_STEPS) {
            "Run step count ${rawList.size} exceeds cap ${V7Format.MAX_RUN_STEPS}"
        }
        val out = ArrayList<V7RunStep>(rawList.size)
        for ((idx, item) in rawList.withIndex()) {
            val map = item as? Map<*, *>
                ?: throw IllegalArgumentException("run[$idx] must be a map")
            require(!map.containsKey("spec") && !map.containsKey("payload") && !map.containsKey("envelope")) {
                "run[$idx] must use the unified V7 shape {on, op, target?, meta?, params} (legacy spec/payload/envelope keys are rejected)"
            }
            val onRaw = map["on"]?.toString()?.trim().orEmpty()
            val opRaw = map["op"]?.toString()?.trim().orEmpty()
            require(onRaw.isNotEmpty() && opRaw.isNotEmpty()) {
                "run[$idx] requires both 'on' and 'op'"
            }
            val target = map["target"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val meta = copyStringMap(map["meta"] as? Map<*, *>)
            val params = copyStringMap(map["params"] as? Map<*, *>)
            out.add(V7RunStep(V7CapabilityRef.parse(onRaw), opRaw, target, meta, params))
        }
        return out
    }

    private fun parseNestedDefMap(raw: Map<*, *>?): Map<String, Map<String, Any?>> {
        if (raw == null) return emptyMap()
        val out = LinkedHashMap<String, Map<String, Any?>>()
        for ((k, v) in raw) {
            val key = k?.toString()?.trim().orEmpty()
            require(key.isNotEmpty()) { "Define entry key must not be blank" }
            val body = v as? Map<*, *>
                ?: throw IllegalArgumentException("Define entry '$key' must be a map")
            out[key] = copyStringMap(body)
        }
        return out
    }

    private fun copyStringMap(raw: Map<*, *>?): Map<String, Any?> {
        if (raw == null) return emptyMap()
        val out = LinkedHashMap<String, Any?>(raw.size)
        for ((k, v) in raw) {
            val ks = k?.toString() ?: continue
            out[ks] = deepCopyPureValue(v)
        }
        return out
    }

    private fun deepCopyPureValue(v: Any?): Any? = when (v) {
        null, is String, is Boolean, is V7TypedValue -> v
        is Number -> v
        is Map<*, *> -> copyStringMap(v)
        is List<*> -> v.map { deepCopyPureValue(it) }
        else -> throw IllegalArgumentException("Non-pure value rejected in V7 manifest: ${v::class.java.name}")
    }

    private fun validateSanitizedTree(node: Any?, depth: Int, path: String) {
        require(depth <= V7Format.MAX_TREE_DEPTH) {
            "V7 manifest nesting depth exceeds ${V7Format.MAX_TREE_DEPTH} at '$path'"
        }
        when (node) {
            null, is String, is Boolean, is V7TypedValue -> Unit
            is Number -> {
                val d = node.toDouble()
                require(d.isFinite()) { "Non-finite number '$node' rejected at '$path'" }
            }
            is Map<*, *> -> {
                for ((k, v) in node) {
                    validateSanitizedTree(v, depth + 1, "$path.$k")
                }
            }
            is List<*> -> {
                for ((i, elem) in node.withIndex()) {
                    validateSanitizedTree(elem, depth + 1, "$path[$i]")
                }
            }
            else -> throw IllegalArgumentException(
                "Untrusted executable/opaque object '${node::class.java.name}' rejected at '$path'"
            )
        }
    }
}
