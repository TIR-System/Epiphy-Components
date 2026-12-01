// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.client.material;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.epiphy.api.cache.BoundedCache;
import dev.epiphy.api.cache.EvictionPolicy;
import dev.epiphy.client.shader.EpiphyCoreShaders;
import dev.epiphy.client.shader.EpiphyCoreShaders.CompiledShaderHandle;
import dev.epiphy.core.EpiphyRuntime;
import dev.epiphy.core.world.LevelLookup;
import dev.epiphy.fx3d.common.Fx3DBlendMode;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * `epiphy-fx3d` 客户端共享材质预设注册表与有界 {@link RenderType} 池（纯 Java 17 实现，供物品 3D 与世界 3D 批渲染共同使用，解除跨包耦合）。
 *
 * <p>已知边界：
 * <ul>
 *   <li>内置 {@code RenderType} 缓存容量固定为 {@link #MAX_RENDER_TYPE_CACHE_SIZE}（LRU 淘汰），声明式材质预设上限为 {@link #MAX_REGISTERED_MATERIALS}；</li>
 *   <li>本类仅限客户端加载（继承 {@link RenderStateShard} 以访问受保护的状态分片常量）。</li>
 * </ul>
 */
public final class Fx3DRenderTypePool extends RenderStateShard {

    public static final int MAX_RENDER_TYPE_CACHE_SIZE = 256;
    public static final int MAX_REGISTERED_MATERIALS = 128;
    public static final String DEFAULT_WHITE_TEXTURE = "epiphy:textures/effect/white_pixel.png";
    private static final ResourceLocation DEFAULT_WHITE_RL = new ResourceLocation("epiphy", "textures/effect/white_pixel.png");

    public enum MaterialVertexFormat {
        POSITION_COLOR_TEX("position_color_tex", DefaultVertexFormat.POSITION_COLOR_TEX),
        NEW_ENTITY("new_entity", DefaultVertexFormat.NEW_ENTITY);

        private final String wireName;
        private final VertexFormat mcFormat;

        MaterialVertexFormat(String wireName, VertexFormat mcFormat) {
            this.wireName = wireName;
            this.mcFormat = mcFormat;
        }

        public String getWireName() {
            return wireName;
        }

        public VertexFormat getMcFormat() {
            return mcFormat;
        }

        public static MaterialVertexFormat parseOrDefault(String raw, MaterialVertexFormat fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "position_color_tex", "pos_col_tex", "pct" -> POSITION_COLOR_TEX;
                case "new_entity", "entity" -> NEW_ENTITY;
                default -> fallback;
            };
        }
    }

    public record MaterialKey(
        String shaderId,
        ResourceLocation texture,
        Fx3DBlendMode blendMode,
        boolean blur,
        boolean cull,
        boolean depthTest,
        boolean depthWrite,
        MaterialVertexFormat vertexFormat
    ) {}

    public record MaterialSpec(
        String id,
        String shaderId,
        String texture,
        Fx3DBlendMode blendMode,
        boolean blur,
        boolean cull,
        boolean depthTest,
        boolean depthWrite,
        MaterialVertexFormat vertexFormat
    ) {}

    private static final TransparencyStateShard PREMULTIPLIED_TRANSPARENCY = new TransparencyStateShard(
        "epiphy_premultiplied_transparency",
        () -> {
            RenderSystem.enableBlend();
            RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA
            );
        },
        () -> {
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
        }
    );

    private static final TransparencyStateShard MULTIPLY_TRANSPARENCY = new TransparencyStateShard(
        "epiphy_multiply_transparency",
        () -> {
            RenderSystem.enableBlend();
            RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.DST_COLOR,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ZERO,
                GlStateManager.DestFactor.ONE
            );
        },
        () -> {
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
        }
    );

    private static final TransparencyStateShard SCREEN_TRANSPARENCY = new TransparencyStateShard(
        "epiphy_screen_transparency",
        () -> {
            RenderSystem.enableBlend();
            RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_COLOR,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA
            );
        },
        () -> {
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
        }
    );

    private static final Object CACHE_LOCK = new Object();
    private static final BoundedCache<MaterialKey, RenderType> RENDER_TYPE_CACHE =
        new BoundedCache<>(MAX_RENDER_TYPE_CACHE_SIZE, EvictionPolicy.LRU);
    private static final ConcurrentHashMap<String, MaterialSpec> REGISTERED_MATERIALS = new ConcurrentHashMap<>();
    private static final AtomicInteger RELOAD_EPOCH = new AtomicInteger(1);

    private Fx3DRenderTypePool() {
        super("epiphy_fx3d_shards", () -> {}, () -> {});
    }

    public static int reloadEpoch() {
        return RELOAD_EPOCH.get();
    }

    public static void clearCache() {
        synchronized (CACHE_LOCK) {
            RENDER_TYPE_CACHE.clear();
        }
        RELOAD_EPOCH.incrementAndGet();
    }

    public static int cacheSize() {
        synchronized (CACHE_LOCK) {
            return RENDER_TYPE_CACHE.getSize();
        }
    }

    public static boolean registerMaterial(
        String id,
        String shaderId,
        String texture,
        Fx3DBlendMode blendMode,
        boolean blur,
        boolean cull,
        boolean depthTest,
        boolean depthWrite,
        MaterialVertexFormat vertexFormat
    ) {
        if (id == null) return false;
        String cleanId = id.trim();
        if (cleanId.isEmpty()) return false;
        if (!REGISTERED_MATERIALS.containsKey(cleanId) && REGISTERED_MATERIALS.size() >= MAX_REGISTERED_MATERIALS) {
            try {
                EpiphyRuntime.INSTANCE.ensureInitialized(null);
                EpiphyRuntime.INSTANCE.getLogEngine().warnOnce(
                    "EpiphyFx3D",
                    "material_registry_full",
                    "Declarative material registry reached cap (" + MAX_REGISTERED_MATERIALS + "); rejecting '" + cleanId + "'."
                );
            } catch (Throwable ignored) {
            }
            return false;
        }
        String cleanTex = (texture == null || texture.isBlank()) ? DEFAULT_WHITE_TEXTURE : texture.trim();
        String cleanShader = (shaderId == null || shaderId.isBlank()) ? null : shaderId.trim();
        REGISTERED_MATERIALS.put(
            cleanId,
            new MaterialSpec(
                cleanId,
                cleanShader,
                cleanTex,
                blendMode != null ? blendMode : Fx3DBlendMode.ADDITIVE,
                blur,
                cull,
                depthTest,
                depthWrite,
                vertexFormat != null ? vertexFormat : MaterialVertexFormat.POSITION_COLOR_TEX
            )
        );
        return true;
    }

    public static boolean unregisterMaterial(String id) {
        return id != null && REGISTERED_MATERIALS.remove(id.trim()) != null;
    }

    public static MaterialSpec getMaterialSpec(String id) {
        if (id == null || id.isBlank()) return null;
        return REGISTERED_MATERIALS.get(id.trim());
    }

    public static List<String> listRegisteredMaterials() {
        List<String> keys = new ArrayList<>(REGISTERED_MATERIALS.keySet());
        Collections.sort(keys);
        return keys;
    }

    public static RenderType resolveMaterialRenderType(String id) {
        MaterialSpec spec = getMaterialSpec(id);
        if (spec == null) return null;
        return getOrCreateRenderType(
            spec.shaderId(),
            spec.texture(),
            spec.blendMode(),
            spec.blur(),
            spec.cull(),
            spec.depthWrite(),
            spec.depthTest(),
            spec.vertexFormat()
        );
    }

    public static RenderType getOrCreateRenderType(
        String shaderId,
        String textureStr,
        Fx3DBlendMode blendMode,
        boolean blur,
        boolean cull,
        boolean depthWrite,
        boolean depthTest,
        MaterialVertexFormat vertexFormat
    ) {
        String normTex = (textureStr == null || textureStr.isBlank())
            ? DEFAULT_WHITE_TEXTURE
            : (textureStr.indexOf(':') >= 0 ? textureStr.trim() : "epiphy:" + textureStr.trim());
        ResourceLocation texRl = LevelLookup.parseResourceLocationCached(normTex);
        if (texRl == null) {
            texRl = DEFAULT_WHITE_RL;
        }
        String cleanShader = (shaderId == null || shaderId.isBlank()) ? null : shaderId.trim();
        MaterialKey key = new MaterialKey(
            cleanShader,
            texRl,
            blendMode != null ? blendMode : Fx3DBlendMode.ADDITIVE,
            blur,
            cull,
            depthTest,
            depthWrite,
            vertexFormat != null ? vertexFormat : MaterialVertexFormat.POSITION_COLOR_TEX
        );

        synchronized (CACHE_LOCK) {
            RenderType hit = RENDER_TYPE_CACHE.get(key);
            if (hit != null) {
                return hit;
            }
        }
        RenderType created = buildRenderTypeForKey(key);
        synchronized (CACHE_LOCK) {
            RenderType existing = RENDER_TYPE_CACHE.get(key);
            if (existing != null) {
                return existing;
            }
            RENDER_TYPE_CACHE.set(key, created);
        }
        return created;
    }

    private static RenderType buildRenderTypeForKey(MaterialKey k) {
        Supplier<ShaderInstance> fallbackShader = switch (k.vertexFormat()) {
            case NEW_ENTITY -> GameRenderer::getRendertypeEntityTranslucentEmissiveShader;
            case POSITION_COLOR_TEX -> GameRenderer::getPositionColorTexShader;
        };
        ShaderStateShard shaderShard;
        if (k.shaderId() != null) {
            String sid = k.shaderId();
            shaderShard = new ShaderStateShard(() -> {
                CompiledShaderHandle h = EpiphyCoreShaders.INSTANCE.getShaderByString(sid);
                return h != null ? h.getInstance() : fallbackShader.get();
            });
        } else {
            shaderShard = switch (k.vertexFormat()) {
                case NEW_ENTITY -> RENDERTYPE_ENTITY_TRANSLUCENT_EMISSIVE_SHADER;
                case POSITION_COLOR_TEX -> POSITION_COLOR_TEX_SHADER;
            };
        }

        TransparencyStateShard transparencyShard = switch (k.blendMode()) {
            case ADDITIVE -> LIGHTNING_TRANSPARENCY;
            case TRANSLUCENT -> TRANSLUCENT_TRANSPARENCY;
            case PREMULTIPLIED -> PREMULTIPLIED_TRANSPARENCY;
            case MULTIPLY -> MULTIPLY_TRANSPARENCY;
            case SCREEN -> SCREEN_TRANSPARENCY;
            case OPAQUE -> NO_TRANSPARENCY;
        };

        RenderType.CompositeState.CompositeStateBuilder stateBuilder = RenderType.CompositeState.builder()
            .setShaderState(shaderShard)
            .setTextureState(new TextureStateShard(k.texture(), k.blur(), false))
            .setTransparencyState(transparencyShard)
            .setDepthTestState(k.depthTest() ? LEQUAL_DEPTH_TEST : NO_DEPTH_TEST)
            .setCullState(k.cull() ? CULL : NO_CULL)
            .setWriteMaskState(k.depthWrite() ? COLOR_DEPTH_WRITE : COLOR_WRITE);

        if (k.vertexFormat() == MaterialVertexFormat.NEW_ENTITY) {
            stateBuilder.setOverlayState(OVERLAY);
            stateBuilder.setLightmapState(LIGHTMAP);
        }

        String safeName = "epiphy_fx3d_" + k.vertexFormat().getWireName() + "_" + Integer.toUnsignedString(k.hashCode(), 16);
        return RenderType.create(
            safeName,
            k.vertexFormat().getMcFormat(),
            VertexFormat.Mode.QUADS,
            1024,
            false,
            false,
            stateBuilder.createCompositeState(false)
        );
    }
}
