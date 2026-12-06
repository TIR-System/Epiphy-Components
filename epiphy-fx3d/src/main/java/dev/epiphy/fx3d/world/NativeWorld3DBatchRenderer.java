// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.world;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.epiphy.api.cache.BoundedCache;
import dev.epiphy.api.cache.EvictionPolicy;
import dev.epiphy.api.math.DeterministicHash;
import dev.epiphy.fx3d.client.material.Fx3DRenderTypePool;
import dev.epiphy.fx3d.common.Fx3DBlendMode;
import dev.epiphy.fx3d.common.PointInstanceShape;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import org.joml.Matrix4f;

import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * 世界空间 3D 基础几何图元（光环、光柱、双螺旋、球壳）预烘焙模板与顶点批发射引擎。
 *
 * 相较于脚本过渡期实现的优化改进：
 * 1. **单位几何模板缓存（{@code CIRCLE_TEMPLATE_CACHE} / {@code SPHERE_TEMPLATE_CACHE}）**：
 *    将指定分段数的单位圆周 {@code (cos, sin)} 与单位球壳全部 Quad 局部顶点数组缓存在有界 LRU 池中，
 *    稳态每帧发射圆环与球壳时仅执行浮点乘加与 3x3 旋转矩阵线性变换，消除内层循环每帧重复调用超越函数的开销；
 * 2. **多混合模式与深度穿透通道**：
 *    除默认半透明发光缓冲外，新增 {@link #acquireWorldBuffer} 支持 {@code additive} 加法高光、自定义贴图与 {@code seeThrough} 无深度遮挡渲染。
 *
 * 已知边界：所有顶点发射方法须在客户端主渲染线程且持有有效 {@link PoseStack} 与 {@link MultiBufferSource} 的阶段调用。
 */
public final class NativeWorld3DBatchRenderer {

    private static final int FULL_BRIGHT_LIGHT = 15728880;
    private static final int NO_OVERLAY = OverlayTexture.NO_OVERLAY;
    private static final String DEFAULT_WHITE_TEX = "epiphy:textures/effect/white_pixel.png";
    private static final ResourceLocation WHITE_PIXEL = new ResourceLocation("epiphy", "textures/effect/white_pixel.png");
    private static RenderType cachedEmissiveRenderType;

    private static final ThreadLocal<float[]> ROT_SCRATCH = ThreadLocal.withInitial(() -> new float[9]);

    // 预烘焙单位几何模板有界缓存（线程安全：读取/写入加同步锁，容量足够覆盖全部 6..64 分段组合）
    private static final BoundedCache<Integer, float[]> CIRCLE_TEMPLATE_CACHE =
            new BoundedCache<>(32, EvictionPolicy.LRU);
    private static final BoundedCache<Integer, float[]> SPHERE_TEMPLATE_CACHE =
            new BoundedCache<>(24, EvictionPolicy.LRU);
    private static final BoundedCache<Integer, float[]> HEMISPHERE_TEMPLATE_CACHE =
            new BoundedCache<>(24, EvictionPolicy.LRU);

    private static ClientLevel lastCachedLevel;
    private static final Map<UUID, Entity> entityUuidCache = new WeakHashMap<>();

    private NativeWorld3DBatchRenderer() {}

    public static RenderType getDefaultEmissiveRenderType() {
        RenderType rt = cachedEmissiveRenderType;
        if (rt == null) {
            rt = RenderType.entityTranslucentEmissive(WHITE_PIXEL, false);
            cachedEmissiveRenderType = rt;
        }
        return rt;
    }

    public static VertexConsumer acquireEmissiveBuffer(MultiBufferSource bufferSource) {
        if (bufferSource == null) return null;
        return bufferSource.getBuffer(getDefaultEmissiveRenderType());
    }

    public static RenderType resolveWorldRenderType(
            String texturePath,
            Fx3DBlendMode blendMode,
            boolean seeThrough
    ) {
        return resolveWorldRenderType(null, texturePath, blendMode, seeThrough, true, false, false);
    }

    public static RenderType resolveWorldRenderType(
            String shaderId,
            String texturePath,
            Fx3DBlendMode blendMode,
            boolean seeThrough,
            boolean blur,
            boolean cull,
            boolean depthWrite
    ) {
        String tex = (texturePath != null && !texturePath.isBlank()) ? texturePath.trim() : DEFAULT_WHITE_TEX;
        String cleanShader = (shaderId != null && !shaderId.isBlank()) ? shaderId.trim() : null;
        Fx3DBlendMode mode = (blendMode != null) ? blendMode : Fx3DBlendMode.ADDITIVE;
        return Fx3DRenderTypePool.getOrCreateRenderType(
                cleanShader,
                tex,
                mode,
                blur,
                cull,
                depthWrite,
                !seeThrough,
                Fx3DRenderTypePool.MaterialVertexFormat.NEW_ENTITY
        );
    }

    public static RenderType resolveWorldRenderType(
            String texturePath,
            String blendModeStr,
            boolean seeThrough
    ) {
        Fx3DBlendMode mode = Fx3DBlendMode.parseOrWarn(
                (blendModeStr != null && !blendModeStr.isBlank()) ? blendModeStr : "additive",
                "world3d",
                Fx3DBlendMode.ADDITIVE
        );
        return resolveWorldRenderType(texturePath, mode, seeThrough);
    }

    /**
     * 按材质参数（纹理路径、混合模式如 `additive` / `translucent`、是否透视无深度遮挡）获取对应的世界 3D `VertexConsumer`。
     */
    public static VertexConsumer acquireWorldBuffer(
            MultiBufferSource bufferSource,
            String texturePath,
            String blendModeStr,
            boolean seeThrough
    ) {
        if (bufferSource == null) return null;
        return bufferSource.getBuffer(resolveWorldRenderType(texturePath, blendModeStr, seeThrough));
    }

    public static void flushEmissiveBuffer(MultiBufferSource bufferSource) {
        if (bufferSource instanceof MultiBufferSource.BufferSource bs && cachedEmissiveRenderType != null) {
            bs.endBatch(cachedEmissiveRenderType);
        }
    }

    public static void flushWorldBuffer(
            MultiBufferSource bufferSource,
            String texturePath,
            String blendModeStr,
            boolean seeThrough
    ) {
        if (!(bufferSource instanceof MultiBufferSource.BufferSource bs)) return;
        bs.endBatch(resolveWorldRenderType(texturePath, blendModeStr, seeThrough));
    }

    /**
     * 获取或烘焙包含 {@code (segs + 1)} 对 {@code (cos, sin)} 的单位圆周模板数组（长度 {@code (segs + 1) * 2}）。
     */
    static synchronized float[] getOrBakeUnitCircle(int segs) {
        float[] cached = CIRCLE_TEMPLATE_CACHE.get(segs);
        if (cached != null) return cached;
        float[] table = new float[(segs + 1) * 2];
        double step = (Math.PI * 2.0) / segs;
        for (int i = 0; i <= segs; i++) {
            double a = (i == segs) ? 0.0 : (i * step);
            table[i * 2] = (float) Math.cos(a);
            table[i * 2 + 1] = (float) Math.sin(a);
        }
        CIRCLE_TEMPLATE_CACHE.set(segs, table);
        return table;
    }

    /**
     * 获取或烘焙单位半径球壳的全部 Quad 局部坐标模板（每个 Quad 12 个 float：{@code 4 顶点 × (ux, uy, uz)}）。
     */
    static synchronized float[] getOrBakeUnitSphere(int latSegs, int lonSegs) {
        int key = (latSegs << 16) | lonSegs;
        float[] cached = SPHERE_TEMPLATE_CACHE.get(key);
        if (cached != null) return cached;

        float[] verts = new float[latSegs * lonSegs * 12];
        double halfPi = Math.PI * 0.5;
        int cursor = 0;
        for (int la = 0; la < latSegs; la++) {
            double phi0 = -halfPi + ((double) la / latSegs) * Math.PI;
            double phi1 = -halfPi + ((double) (la + 1) / latSegs) * Math.PI;
            float cp0 = (float) Math.cos(phi0), sp0 = (float) Math.sin(phi0);
            float cp1 = (float) Math.cos(phi1), sp1 = (float) Math.sin(phi1);
            for (int lo = 0; lo < lonSegs; lo++) {
                double th0 = ((double) lo / lonSegs) * Math.PI * 2.0;
                double th1 = ((double) (lo + 1) / lonSegs) * Math.PI * 2.0;
                float ct0 = (float) Math.cos(th0), st0 = (float) Math.sin(th0);
                float ct1 = (float) Math.cos(th1), st1 = (float) Math.sin(th1);

                verts[cursor++] = cp0 * ct0; verts[cursor++] = sp0; verts[cursor++] = cp0 * st0;
                verts[cursor++] = cp0 * ct1; verts[cursor++] = sp0; verts[cursor++] = cp0 * st1;
                verts[cursor++] = cp1 * ct1; verts[cursor++] = sp1; verts[cursor++] = cp1 * st1;
                verts[cursor++] = cp1 * ct0; verts[cursor++] = sp1; verts[cursor++] = cp1 * st0;
            }
        }
        SPHERE_TEMPLATE_CACHE.set(key, verts);
        return verts;
    }

    public static boolean resolveEntityInterpolatedPos(String uuidStr, float partialTick, double[] outXyz) {
        if (uuidStr == null || uuidStr.isEmpty() || outXyz == null || outXyz.length < 3) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) return false;
        ClientLevel level = mc.level;
        if (level != lastCachedLevel) {
            entityUuidCache.clear();
            lastCachedLevel = level;
        }

        UUID targetUuid;
        try {
            targetUuid = UUID.fromString(uuidStr.trim());
        } catch (IllegalArgumentException ex) {
            return false;
        }

        if (mc.player != null && !mc.player.isRemoved() && targetUuid.equals(mc.player.getUUID())) {
            writeInterp(mc.player, partialTick, outXyz);
            return true;
        }

        Entity cached = entityUuidCache.get(targetUuid);
        if (cached != null) {
            if (!cached.isRemoved() && cached.level() == level) {
                writeInterp(cached, partialTick, outXyz);
                return true;
            }
            entityUuidCache.remove(targetUuid);
        }

        for (Entity ent : level.entitiesForRendering()) {
            if (ent != null && !ent.isRemoved() && targetUuid.equals(ent.getUUID())) {
                entityUuidCache.put(targetUuid, ent);
                writeInterp(ent, partialTick, outXyz);
                return true;
            }
        }
        return false;
    }

    private static void writeInterp(Entity ent, float partialTick, double[] out) {
        float pt = Math.max(0.0f, Math.min(1.0f, partialTick));
        out[0] = ent.xo + (ent.getX() - ent.xo) * pt;
        out[1] = ent.yo + (ent.getY() - ent.yo) * pt;
        out[2] = ent.zo + (ent.getZ() - ent.zo) * pt;
    }

    public static void emitRing(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float radius, float width, int segments,
            int rgbHex, float alpha
    ) {
        if (poseStack == null || vc == null || alpha <= 0.004f) return;
        Matrix4f pose = poseStack.last().pose();
        float[] rot = buildEulerRot3(tiltX, rotY, tiltZ);
        float r = ((rgbHex >> 16) & 0xFF) / 255.0f;
        float g = ((rgbHex >> 8) & 0xFF) / 255.0f;
        float b = (rgbHex & 0xFF) / 255.0f;
        float a = clamp01(alpha);
        float sideA = a * 0.72f;

        float effRadius = Math.max(0.1f, radius);
        float halfW = Math.max(0.02f, width * 0.5f);
        int segs = Math.max(8, Math.min(64, segments));
        float rIn = Math.max(0.02f, effRadius - halfW);
        float rOut = effRadius + halfW;

        float[] circle = getOrBakeUnitCircle(segs);
        for (int i = 0; i < segs; i++) {
            int idx0 = i * 2;
            int idx1 = (i + 1) * 2;
            float c0 = circle[idx0], s0 = circle[idx0 + 1];
            float c1 = circle[idx1], s1 = circle[idx1 + 1];

            emitQuad(vc, pose, rot, ox, oy, oz,
                    c0 * rIn, 0f, s0 * rIn,
                    c0 * rOut, 0f, s0 * rOut,
                    c1 * rOut, 0f, s1 * rOut,
                    c1 * rIn, 0f, s1 * rIn,
                    r, g, b, a);

            emitQuad(vc, pose, rot, ox, oy, oz,
                    c0 * effRadius, -halfW, s0 * effRadius,
                    c0 * effRadius, halfW, s0 * effRadius,
                    c1 * effRadius, halfW, s1 * effRadius,
                    c1 * effRadius, -halfW, s1 * effRadius,
                    r, g, b, sideA);
        }
    }

    public static void emitBeam(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float height, float width,
            int rgbHex, float alpha
    ) {
        if (poseStack == null || vc == null || alpha <= 0.004f) return;
        Matrix4f pose = poseStack.last().pose();
        float[] rot = buildEulerRot3(tiltX, rotY, tiltZ);
        float r = ((rgbHex >> 16) & 0xFF) / 255.0f;
        float g = ((rgbHex >> 8) & 0xFF) / 255.0f;
        float b = (rgbHex & 0xFF) / 255.0f;
        float a = clamp01(alpha);
        float outerA = a * 0.72f;

        float h = Math.max(0.2f, height);
        float hw = Math.max(0.04f, width * 0.5f);

        emitQuad(vc, pose, rot, ox, oy, oz, -hw, 0f, 0f, hw, 0f, 0f, hw, h, 0f, -hw, h, 0f, r, g, b, outerA);
        emitQuad(vc, pose, rot, ox, oy, oz, 0f, 0f, -hw, 0f, 0f, hw, 0f, h, hw, 0f, h, -hw, r, g, b, outerA);

        float cw = hw * 0.45f;
        float cr = Math.min(1.0f, r * 0.6f + 0.4f);
        float cg = Math.min(1.0f, g * 0.6f + 0.4f);
        float cb = Math.min(1.0f, b * 0.6f + 0.4f);
        emitQuad(vc, pose, rot, ox, oy, oz, -cw, 0f, 0f, cw, 0f, 0f, cw, h, 0f, -cw, h, 0f, cr, cg, cb, a);
        emitQuad(vc, pose, rot, ox, oy, oz, 0f, 0f, -cw, 0f, 0f, cw, 0f, h, cw, 0f, h, -cw, cr, cg, cb, a);
    }

    public static void emitHelix(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float radius, float height, float width, int segments, float turns,
            int rgbHex, float alpha
    ) {
        if (poseStack == null || vc == null || alpha <= 0.004f) return;
        Matrix4f pose = poseStack.last().pose();
        float[] rot = buildEulerRot3(tiltX, rotY, tiltZ);
        float r = ((rgbHex >> 16) & 0xFF) / 255.0f;
        float g = ((rgbHex >> 8) & 0xFF) / 255.0f;
        float b = (rgbHex & 0xFF) / 255.0f;
        float a = clamp01(alpha);

        float effRadius = Math.max(0.1f, radius);
        float h = Math.max(0.2f, height);
        float halfW = Math.max(0.03f, width * 0.5f);
        int segs = Math.max(8, Math.min(64, segments));
        float effTurns = Math.max(0.5f, turns);

        // 使用 64 段单位圆查表并进行线性插值，兼顾查表速度与连续角度精度（避免 5.625° 阶梯量化）
        float[] lut = getOrBakeUnitCircle(64);
        for (int strand = 0; strand < 2; strand++) {
            float strandTurnOffset = strand * 0.5f;
            for (int i = 0; i < segs; i++) {
                float t0 = (float) i / segs;
                float t1 = (float) (i + 1) / segs;
                float exact0 = (strandTurnOffset + t0 * effTurns) * 64.0f;
                float exact1 = (strandTurnOffset + t1 * effTurns) * 64.0f;

                int base0 = (int) Math.floor(exact0);
                float frac0 = exact0 - base0;
                int s0a = base0 & 63;
                int s0b = (base0 + 1) & 63;
                float c0 = lut[s0a * 2] + (lut[s0b * 2] - lut[s0a * 2]) * frac0;
                float s0 = lut[s0a * 2 + 1] + (lut[s0b * 2 + 1] - lut[s0a * 2 + 1]) * frac0;

                int base1 = (int) Math.floor(exact1);
                float frac1 = exact1 - base1;
                int s1a = base1 & 63;
                int s1b = (base1 + 1) & 63;
                float c1 = lut[s1a * 2] + (lut[s1b * 2] - lut[s1a * 2]) * frac1;
                float s1 = lut[s1a * 2 + 1] + (lut[s1b * 2 + 1] - lut[s1a * 2 + 1]) * frac1;

                float y0 = t0 * h;
                float y1 = t1 * h;
                float x0 = c0 * effRadius;
                float z0 = s0 * effRadius;
                float x1 = c1 * effRadius;
                float z1 = s1 * effRadius;

                emitQuad(vc, pose, rot, ox, oy, oz,
                        x0, y0 - halfW, z0,
                        x0, y0 + halfW, z0,
                        x1, y1 + halfW, z1,
                        x1, y1 - halfW, z1,
                        r, g, b, a);
            }
        }
    }

    public static void emitSphere(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float radius, int segments,
            int rgbHex, float alpha
    ) {
        if (poseStack == null || vc == null || alpha <= 0.004f) return;
        Matrix4f pose = poseStack.last().pose();
        float[] rot = buildEulerRot3(tiltX, rotY, tiltZ);
        float r = ((rgbHex >> 16) & 0xFF) / 255.0f;
        float g = ((rgbHex >> 8) & 0xFF) / 255.0f;
        float b = (rgbHex & 0xFF) / 255.0f;
        float shellA = clamp01(alpha) * 0.55f;

        float effRadius = Math.max(0.1f, radius);
        int lonSegs = Math.max(6, Math.min(24, segments));
        int latSegs = Math.max(4, Math.min(12, Math.round(lonSegs * 0.5f)));

        float[] unitSphere = getOrBakeUnitSphere(latSegs, lonSegs);
        for (int c = 0; c < unitSphere.length; c += 12) {
            emitQuad(vc, pose, rot, ox, oy, oz,
                    unitSphere[c] * effRadius,     unitSphere[c + 1] * effRadius,  unitSphere[c + 2] * effRadius,
                    unitSphere[c + 3] * effRadius, unitSphere[c + 4] * effRadius,  unitSphere[c + 5] * effRadius,
                    unitSphere[c + 6] * effRadius, unitSphere[c + 7] * effRadius,  unitSphere[c + 8] * effRadius,
                    unitSphere[c + 9] * effRadius, unitSphere[c + 10] * effRadius, unitSphere[c + 11] * effRadius,
                    r, g, b, shellA);
        }
    }

    static synchronized float[] getOrBakeUnitHemisphere(int latSegs, int lonSegs) {
        int key = (latSegs << 16) | lonSegs;
        float[] cached = HEMISPHERE_TEMPLATE_CACHE.get(key);
        if (cached != null) return cached;

        float[] verts = new float[latSegs * lonSegs * 12];
        double halfPi = Math.PI * 0.5;
        int cursor = 0;
        for (int la = 0; la < latSegs; la++) {
            double phi0 = ((double) la / latSegs) * halfPi;
            double phi1 = ((double) (la + 1) / latSegs) * halfPi;
            float cp0 = (float) Math.cos(phi0), sp0 = (float) Math.sin(phi0);
            float cp1 = (float) Math.cos(phi1), sp1 = (float) Math.sin(phi1);
            for (int lo = 0; lo < lonSegs; lo++) {
                double th0 = ((double) lo / lonSegs) * Math.PI * 2.0;
                double th1 = ((double) (lo + 1) / lonSegs) * Math.PI * 2.0;
                float ct0 = (float) Math.cos(th0), st0 = (float) Math.sin(th0);
                float ct1 = (float) Math.cos(th1), st1 = (float) Math.sin(th1);

                verts[cursor++] = cp0 * ct0; verts[cursor++] = sp0; verts[cursor++] = cp0 * st0;
                verts[cursor++] = cp0 * ct1; verts[cursor++] = sp0; verts[cursor++] = cp0 * st1;
                verts[cursor++] = cp1 * ct1; verts[cursor++] = sp1; verts[cursor++] = cp1 * st1;
                verts[cursor++] = cp1 * ct0; verts[cursor++] = sp1; verts[cursor++] = cp1 * st0;
            }
        }
        HEMISPHERE_TEMPLATE_CACHE.set(key, verts);
        return verts;
    }

    /**
     * 发射膨胀半球冲击波穹顶及底部前缘亮环（{@code kind = shockwave}）。
     */
    public static void emitShockwaveDome(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float curRadius, float rimWidth, int segments,
            int rgbHex, float alpha
    ) {
        if (poseStack == null || vc == null || alpha <= 0.004f) return;
        Matrix4f pose = poseStack.last().pose();
        float[] rot = buildEulerRot3(tiltX, rotY, tiltZ);
        float r = ((rgbHex >> 16) & 0xFF) / 255.0f;
        float g = ((rgbHex >> 8) & 0xFF) / 255.0f;
        float b = (rgbHex & 0xFF) / 255.0f;
        float a = clamp01(alpha);
        float domeA = a * 0.42f;

        float effR = Math.max(0.08f, curRadius);
        int lonSegs = Math.max(8, Math.min(32, segments));
        int latSegs = Math.max(4, Math.min(10, Math.round(lonSegs * 0.35f)));

        float[] hemi = getOrBakeUnitHemisphere(latSegs, lonSegs);
        for (int c = 0; c < hemi.length; c += 12) {
            emitQuad(vc, pose, rot, ox, oy, oz,
                    hemi[c] * effR,     hemi[c + 1] * effR,  hemi[c + 2] * effR,
                    hemi[c + 3] * effR, hemi[c + 4] * effR,  hemi[c + 5] * effR,
                    hemi[c + 6] * effR, hemi[c + 7] * effR,  hemi[c + 8] * effR,
                    hemi[c + 9] * effR, hemi[c + 10] * effR, hemi[c + 11] * effR,
                    r, g, b, domeA);
        }

        // 底部冲击波亮前缘圆环
        float hw = Math.max(0.03f, rimWidth * 0.5f);
        float rIn = Math.max(0.02f, effR - hw);
        float rOut = effR + hw;
        float[] circle = getOrBakeUnitCircle(lonSegs);
        for (int i = 0; i < lonSegs; i++) {
            float c0 = circle[i * 2], s0 = circle[i * 2 + 1];
            float c1 = circle[(i + 1) * 2], s1 = circle[(i + 1) * 2 + 1];
            emitQuad(vc, pose, rot, ox, oy, oz,
                    c0 * rIn, 0.01f, s0 * rIn,
                    c0 * rOut, 0.01f, s0 * rOut,
                    c1 * rOut, 0.01f, s1 * rOut,
                    c1 * rIn, 0.01f, s1 * rIn,
                    Math.min(1f, r * 0.7f + 0.3f), Math.min(1f, g * 0.7f + 0.3f), Math.min(1f, b * 0.7f + 0.3f), a);
        }
    }

    /**
     * 发射参数化正多边形几何环与内接星芒弦线（{@code kind = poly_ring}）。
     */
    public static void emitPolygonRing(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float radius, float width, int sides, int starStep,
            int rgbHex, float alpha
    ) {
        if (poseStack == null || vc == null || alpha <= 0.004f) return;
        Matrix4f pose = poseStack.last().pose();
        float[] rot = buildEulerRot3(tiltX, rotY, tiltZ);
        float r = ((rgbHex >> 16) & 0xFF) / 255.0f;
        float g = ((rgbHex >> 8) & 0xFF) / 255.0f;
        float b = (rgbHex & 0xFF) / 255.0f;
        float a = clamp01(alpha);

        int n = Math.max(3, Math.min(24, sides));
        float effR = Math.max(0.1f, radius);
        float hw = Math.max(0.02f, width * 0.5f);
        float[] verts = getOrBakeUnitCircle(n);

        // 外圈正多边形边带
        for (int i = 0; i < n; i++) {
            float x0 = verts[i * 2] * effR, z0 = verts[i * 2 + 1] * effR;
            float x1 = verts[(i + 1) * 2] * effR, z1 = verts[(i + 1) * 2 + 1] * effR;
            emitSegmentRibbonXZ(vc, pose, rot, ox, oy, oz, x0, z0, x1, z1, hw, r, g, b, a);
        }

        // 内接星芒弦线（连接顶点 i 与 (i + starStep) % n）
        if (starStep >= 2 && starStep < n) {
            float chordHw = hw * 0.68f;
            float chordA = a * 0.82f;
            for (int i = 0; i < n; i++) {
                int j = (i + starStep) % n;
                float x0 = verts[i * 2] * effR, z0 = verts[i * 2 + 1] * effR;
                float x1 = verts[j * 2] * effR, z1 = verts[j * 2 + 1] * effR;
                emitSegmentRibbonXZ(vc, pose, rot, ox, oy, oz, x0, z0, x1, z1, chordHw, r, g, b, chordA);
            }
        }
    }

    private static void emitSegmentRibbonXZ(
            VertexConsumer vc, Matrix4f pose, float[] rot,
            float ox, float oy, float oz,
            float x0, float z0, float x1, float z1,
            float hw, float r, float g, float b, float a
    ) {
        float dx = x1 - x0;
        float dz = z1 - z0;
        float len = (float) Math.hypot(dx, dz);
        if (len < 1e-4f) return;
        float nx = (-dz / len) * hw;
        float nz = (dx / len) * hw;
        emitQuad(vc, pose, rot, ox, oy, oz,
                x0 - nx, 0f, z0 - nz,
                x0 + nx, 0f, z0 + nz,
                x1 + nx, 0f, z1 + nz,
                x1 - nx, 0f, z1 - nz,
                r, g, b, a);
        emitQuad(vc, pose, rot, ox, oy, oz,
                x0, -hw * 0.7f, z0,
                x0, hw * 0.7f, z0,
                x1, hw * 0.7f, z1,
                x1, -hw * 0.7f, z1,
                r, g, b, a * 0.72f);
    }

    public static void emitPointInstances(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float spreadRadius, float instanceSize, int count, int seed,
            String pointShape, float ageSec, float speed,
            int rgbHex, float alpha
    ) {
        emitPointInstances(
                poseStack, vc, ox, oy, oz, tiltX, rotY, tiltZ,
                spreadRadius, instanceSize, count, seed,
                PointInstanceShape.fromWire(pointShape), ageSec, speed, rgbHex, alpha
        );
    }

    /**
     * 发射对接 V7 {@code fx3d.point_instance} 的空间锚点几何实例簇（强类型枚举 {@link PointInstanceShape} 分派）。
     */
    public static void emitPointInstances(
            PoseStack poseStack,
            VertexConsumer vc,
            float ox, float oy, float oz,
            float tiltX, float rotY, float tiltZ,
            float spreadRadius, float instanceSize, int count, int seed,
            PointInstanceShape pointShape, float ageSec, float speed,
            int rgbHex, float alpha
    ) {
        if (poseStack == null || vc == null || alpha <= 0.004f) return;
        Matrix4f pose = poseStack.last().pose();
        float[] rot = buildEulerRot3(tiltX, rotY, tiltZ);
        float r = ((rgbHex >> 16) & 0xFF) / 255.0f;
        float g = ((rgbHex >> 8) & 0xFF) / 255.0f;
        float b = (rgbHex & 0xFF) / 255.0f;
        float a = clamp01(alpha);

        int n = Math.max(1, Math.min(64, count));
        float effSpread = Math.max(0.05f, spreadRadius);
        float hs = Math.max(0.02f, instanceSize * 0.5f);
        PointInstanceShape mode = (pointShape != null) ? pointShape : PointInstanceShape.CROSS3;

        for (int i = 0; i < n; i++) {
            float u1 = DeterministicHash.hashUnitFloat(seed, i * 31 + 1);
            float u2 = DeterministicHash.hashUnitFloat(seed, i * 73 + 11);
            float u3 = DeterministicHash.hashUnitFloat(seed, i * 127 + 29);
            double theta = u1 * Math.PI * 2.0 + ageSec * speed * (0.6 + 0.6 * u2);
            double phi = (u2 - 0.5) * Math.PI * 0.78;
            float dist = effSpread * (0.30f + 0.70f * u3);

            float px = (float) (Math.cos(phi) * Math.cos(theta)) * dist;
            float py = (float) Math.sin(phi) * dist + (float) Math.sin(ageSec * 2.2 + i) * (hs * 0.45f);
            float pz = (float) (Math.cos(phi) * Math.sin(theta)) * dist;

            switch (mode) {
                case QUAD -> emitQuad(vc, pose, rot, ox, oy, oz,
                        px - hs, py - hs, pz, px + hs, py - hs, pz, px + hs, py + hs, pz, px - hs, py + hs, pz,
                        r, g, b, a);
                case CROSS2 -> {
                    emitQuad(vc, pose, rot, ox, oy, oz,
                            px - hs, py - hs, pz, px + hs, py - hs, pz, px + hs, py + hs, pz, px - hs, py + hs, pz,
                            r, g, b, a);
                    emitQuad(vc, pose, rot, ox, oy, oz,
                            px, py - hs, pz - hs, px, py - hs, pz + hs, px, py + hs, pz + hs, px, py + hs, pz - hs,
                            r, g, b, a);
                }
                case OCTA -> {
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py + hs, pz, px, py + hs, pz, px + hs, py, pz, px, py, pz + hs, r, g, b, a);
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py + hs, pz, px, py + hs, pz, px, py, pz + hs, px - hs, py, pz, r, g, b, a * 0.9f);
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py + hs, pz, px, py + hs, pz, px - hs, py, pz, px, py, pz - hs, r, g, b, a * 0.85f);
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py + hs, pz, px, py + hs, pz, px, py, pz - hs, px + hs, py, pz, r, g, b, a * 0.9f);
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py - hs, pz, px, py - hs, pz, px, py, pz + hs, px + hs, py, pz, r, g, b, a * 0.8f);
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py - hs, pz, px, py - hs, pz, px - hs, py, pz, px, py, pz + hs, r, g, b, a * 0.75f);
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py - hs, pz, px, py - hs, pz, px, py, pz - hs, px - hs, py, pz, r, g, b, a * 0.8f);
                    emitQuad(vc, pose, rot, ox, oy, oz, px, py - hs, pz, px, py - hs, pz, px + hs, py, pz, px, py, pz - hs, r, g, b, a * 0.75f);
                }
                case CROSS3 -> {
                    emitQuad(vc, pose, rot, ox, oy, oz,
                            px - hs, py - hs, pz, px + hs, py - hs, pz, px + hs, py + hs, pz, px - hs, py + hs, pz,
                            r, g, b, a);
                    emitQuad(vc, pose, rot, ox, oy, oz,
                            px, py - hs, pz - hs, px, py - hs, pz + hs, px, py + hs, pz + hs, px, py + hs, pz - hs,
                            r, g, b, a);
                    emitQuad(vc, pose, rot, ox, oy, oz,
                            px - hs, py, pz - hs, px + hs, py, pz - hs, px + hs, py, pz + hs, px - hs, py, pz + hs,
                            r, g, b, a * 0.88f);
                }
            }
        }
    }

    private static float[] buildEulerRot3(float rx, float ry, float rz) {
        float[] out = ROT_SCRATCH.get();
        float cx = (float) Math.cos(rx), sx = (float) Math.sin(rx);
        float cy = (float) Math.cos(ry), sy = (float) Math.sin(ry);
        float cz = (float) Math.cos(rz), sz = (float) Math.sin(rz);
        out[0] = cy * cz + sy * sx * sz;
        out[1] = -cy * sz + sy * sx * cz;
        out[2] = sy * cx;
        out[3] = cx * sz;
        out[4] = cx * cz;
        out[5] = -sx;
        out[6] = -sy * cz + cy * sx * sz;
        out[7] = sy * sz + cy * sx * cz;
        out[8] = cy * cx;
        return out;
    }

    private static void emitQuad(
            VertexConsumer vc,
            Matrix4f pose,
            float[] rot,
            float ox, float oy, float oz,
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            float r, float g, float b, float a
    ) {
        emitVert(vc, pose, rot, ox, oy, oz, x0, y0, z0, 0f, 0f, r, g, b, a);
        emitVert(vc, pose, rot, ox, oy, oz, x1, y1, z1, 1f, 0f, r, g, b, a);
        emitVert(vc, pose, rot, ox, oy, oz, x2, y2, z2, 1f, 1f, r, g, b, a);
        emitVert(vc, pose, rot, ox, oy, oz, x3, y3, z3, 0f, 1f, r, g, b, a);
    }

    private static void emitVert(
            VertexConsumer vc,
            Matrix4f pose,
            float[] rot,
            float ox, float oy, float oz,
            float lx, float ly, float lz,
            float u, float v,
            float r, float g, float b, float a
    ) {
        float wx = ox + rot[0] * lx + rot[1] * ly + rot[2] * lz;
        float wy = oy + rot[3] * lx + rot[4] * ly + rot[5] * lz;
        float wz = oz + rot[6] * lx + rot[7] * ly + rot[8] * lz;
        vc.vertex(pose, wx, wy, wz)
                .color(r, g, b, a)
                .uv(u, v)
                .overlayCoords(NO_OVERLAY)
                .uv2(FULL_BRIGHT_LIGHT)
                .normal(0.0f, 1.0f, 0.0f)
                .endVertex();
    }

    private static float clamp01(float v) {
        return v < 0.0f ? 0.0f : (Math.min(v, 1.0f));
    }
}
