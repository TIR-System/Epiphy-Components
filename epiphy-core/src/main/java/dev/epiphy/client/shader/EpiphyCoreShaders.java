// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.shader;

import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.event.RegisterShadersEvent;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 客户端通用 `ShaderInstance` 注册与 `Uniform` 引用预缓存中心（纯 Java 17 实现，通过 Forge `RegisterShadersEvent` 统一加载并缓存）。
 *
 * 模块边界说明：
 * - `epiphy-core` 仅提供跨模块共享的着色器注册、资源重载实例化与诊断查询基础设施，不包含任何特定 2D 或 3D 业务着色器；
 * - 各同级渲染模块（如 `epiphy-surface2d` 的 `epiphy:ui_masked_fill`、`epiphy-fx3d` 的自定义材质着色器）在各自初始化阶段调用 {@link #registerShaderSpec} 注册。
 *
 * 已知边界：
 * - `RegisterShadersEvent` 在客户端启动及资源包重载时触发；每次着色器完成重新实例化或卸载失效句柄时会递增 {@link #reloadEpoch()}，供下游渲染通道按世代号刷新句柄缓存；
 * - 若模块晚于首次着色器编译阶段调用动态注册，需等待下一次资源重载后方会实例化生效。
 */
public final class EpiphyCoreShaders {
    public static final EpiphyCoreShaders INSTANCE = new EpiphyCoreShaders();
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final class CompiledShaderHandle {
        public final ResourceLocation id;
        public final ShaderInstance instance;
        public final Map<String, Uniform> uniforms;

        public CompiledShaderHandle(ResourceLocation id, ShaderInstance instance, Map<String, Uniform> uniforms) {
            this.id = id;
            this.instance = instance;
            this.uniforms = Collections.unmodifiableMap(uniforms);
        }

        public ResourceLocation getId() {
            return id;
        }

        public ShaderInstance getInstance() {
            return instance;
        }

        public Map<String, Uniform> getUniforms() {
            return uniforms;
        }

        public Uniform uniform(String name) {
            return uniforms.get(name);
        }
    }

    private record ShaderSpec(ResourceLocation id, VertexFormat format, List<String> uniformNames) {}

    private static final ConcurrentHashMap<ResourceLocation, ShaderSpec> specs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ResourceLocation, CompiledShaderHandle> loadedShaders = new ConcurrentHashMap<>();
    private static final AtomicInteger shaderEpoch = new AtomicInteger(1);

    private EpiphyCoreShaders() {}

    public static int reloadEpoch() {
        return shaderEpoch.get();
    }

    public static void registerShaderSpec(ResourceLocation id, VertexFormat format) {
        registerShaderSpec(id, format, List.of());
    }

    public static void registerShaderSpec(ResourceLocation id, VertexFormat format, List<String> uniformNames) {
        specs.put(id, new ShaderSpec(id, format, List.copyOf(uniformNames)));
    }

    public static boolean registerDynamicShader(String idStr, String formatName, List<String> uniformNames) {
        String clean = idStr.trim();
        ResourceLocation rl = ResourceLocation.tryParse(clean.indexOf(':') >= 0 ? clean : "epiphy:" + clean);
        if (rl == null) return false;
        String fmtKey = formatName == null ? "" : formatName.trim().toUpperCase(Locale.ROOT);
        VertexFormat fmt = switch (fmtKey) {
            case "NEW_ENTITY" -> DefaultVertexFormat.NEW_ENTITY;
            case "POSITION_COLOR" -> DefaultVertexFormat.POSITION_COLOR;
            case "POSITION_COLOR_TEX_LIGHTMAP" -> DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP;
            default -> DefaultVertexFormat.POSITION_COLOR_TEX;
        };
        specs.put(rl, new ShaderSpec(rl, fmt, List.copyOf(uniformNames)));
        return true;
    }

    public static CompiledShaderHandle getShader(ResourceLocation id) {
        return loadedShaders.get(id);
    }

    public static CompiledShaderHandle getShaderByString(String idStr) {
        String clean = idStr.trim();
        ResourceLocation rl = ResourceLocation.tryParse(clean.indexOf(':') >= 0 ? clean : "epiphy:" + clean);
        return rl != null ? loadedShaders.get(rl) : null;
    }

    public static List<String> listRegisteredShaderIds() {
        List<String> out = new ArrayList<>(specs.size());
        for (ResourceLocation id : specs.keySet()) {
            out.add(id.toString());
        }
        Collections.sort(out);
        return out;
    }

    public static Map<String, Map<String, Object>> getShaderDiagnostics() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<ResourceLocation, ShaderSpec> entry : specs.entrySet()) {
            ResourceLocation id = entry.getKey();
            ShaderSpec spec = entry.getValue();
            CompiledShaderHandle loaded = loadedShaders.get(id);
            boolean hasAllUniforms = loaded != null && spec.uniformNames().stream().allMatch(loaded.uniforms::containsKey);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id.toString());
            item.put("registered", true);
            item.put("loaded", loaded != null);
            item.put("hasUniforms", hasAllUniforms);
            item.put("uniformsFound", loaded != null ? new ArrayList<>(loaded.uniforms.keySet()) : List.of());
            out.put(id.toString(), item);
        }
        return out;
    }

    public static void onRegisterShaders(RegisterShadersEvent event) {
        for (Map.Entry<ResourceLocation, ShaderSpec> entry : specs.entrySet()) {
            ResourceLocation id = entry.getKey();
            ShaderSpec spec = entry.getValue();
            try {
                ShaderInstance inst = new ShaderInstance(event.getResourceProvider(), id, spec.format());
                event.registerShader(inst, loaded -> {
                    Map<String, Uniform> uMap = new LinkedHashMap<>();
                    for (String uName : spec.uniformNames()) {
                        Uniform u = loaded.getUniform(uName);
                        if (u != null) {
                            uMap.put(uName, u);
                        }
                    }
                    CompiledShaderHandle handle = new CompiledShaderHandle(id, loaded, uMap);
                    loadedShaders.put(id, handle);
                    shaderEpoch.incrementAndGet();
                    LOGGER.debug("[EpiphyShaders] Loaded core shader '{}' (cachedUniforms={})", id, uMap.keySet());
                });
            } catch (Throwable err) {
                loadedShaders.remove(id);
                shaderEpoch.incrementAndGet();
                LOGGER.warn(
                    "[EpiphyShaders] Failed to register core shader '{}', stale handle cleared and fallback will apply: {}",
                    id,
                    err.toString()
                );
            }
        }
    }
}
