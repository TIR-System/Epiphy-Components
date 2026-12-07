// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.fbo;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

/**
 * {@link TextureTarget} (FBO) 按需离屏缓存池，供静态或低频变更的声明式 2D 节点子树复用合成纹理。
 *
 * <p>工作机制：
 * <ol>
 *   <li>尺寸对齐与上限钳制：逻辑宽高钳制在 {@code [32, 2048]} 并按 32px 向上对齐分桶，以便相近尺寸面板复用空闲 {@link TextureTarget}；</li>
 *   <li>独立正交投影与预乘 Alpha 混合：离屏烘焙期间切换至匹配 {@code bucketWidth × bucketHeight} 像素空间的独立正交投影矩阵，
 *       贴回屏幕或世界平面时使用 {@code blendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)} 减少半透明边缘二次衰减；</li>
 *   <li>状态恢复：离屏绘制结束后在 {@code finally} 中解绑离屏目标、恢复先前投影矩阵与主 {@link RenderTarget}，并重置裁剪、混合函数与着色器颜色。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>仅限客户端主渲染线程调用（内部执行 {@link RenderSystem#assertOnRenderThread()}）；</li>
 *   <li>按 32px 向上对齐会产生至多 31px 的右侧与底部纹理留白开销；不适用于依赖主帧深度缓冲与三维几何相互穿插遮挡的图层。</li>
 * </ul>
 */
public final class FboCachePool {

    public static final int MIN_FBO_DIM = 32;
    public static final int MAX_FBO_DIM = 2048;
    private static final int BUCKET_STEP = 32;

    public static final class CachedFboSurface {
        public final String key;
        public int logicalWidth;
        public int logicalHeight;
        public final int bucketWidth;
        public final int bucketHeight;
        public final TextureTarget target;
        public boolean dirty;
        public long bakedRevision;
        public long lastUsedAtMs;

        CachedFboSurface(
                String key,
                int logicalWidth,
                int logicalHeight,
                int bucketWidth,
                int bucketHeight,
                TextureTarget target,
                boolean dirty,
                long bakedRevision,
                long lastUsedAtMs
        ) {
            this.key = key;
            this.logicalWidth = logicalWidth;
            this.logicalHeight = logicalHeight;
            this.bucketWidth = bucketWidth;
            this.bucketHeight = bucketHeight;
            this.target = target;
            this.dirty = dirty;
            this.bakedRevision = bakedRevision;
            this.lastUsedAtMs = lastUsedAtMs;
        }
    }

    private record IdleTargetEntry(TextureTarget target, long recycledAtMs) {}

    private final int maxActiveEntries;
    private final int maxIdleBuckets;
    private final long idleExpireMs;

    private final LinkedHashMap<String, CachedFboSurface> activeSurfaces = new LinkedHashMap<>(32, 0.75f, true);
    private final Map<Long, ArrayDeque<IdleTargetEntry>> idlePoolByBucket = new HashMap<>();

    public FboCachePool() {
        this(32, 16, 30_000L);
    }

    public FboCachePool(int maxActiveEntries, int maxIdleBuckets, long idleExpireMs) {
        this.maxActiveEntries = Math.max(1, maxActiveEntries);
        this.maxIdleBuckets = Math.max(0, maxIdleBuckets);
        this.idleExpireMs = Math.max(1_000L, idleExpireMs);
    }

    public synchronized int getActiveCount() {
        return activeSurfaces.size();
    }

    public synchronized void invalidate(String key) {
        CachedFboSurface entry = activeSurfaces.get(key);
        if (entry != null) {
            entry.dirty = true;
        }
    }

    public synchronized void release(String key) {
        CachedFboSurface removed = activeSurfaces.remove(key);
        if (removed != null) {
            recycleTarget(removed.bucketWidth, removed.bucketHeight, removed.target);
        }
    }

    public synchronized CachedFboSurface acquireOrRender(
            String key,
            int width,
            int height,
            long revision,
            Consumer<TextureTarget> drawAction
    ) {
        return acquireOrRender(key, width, height, revision, false, drawAction);
    }

    public synchronized CachedFboSurface acquireOrRender(
            String key,
            int width,
            int height,
            long revision,
            boolean forceDirty,
            Consumer<TextureTarget> drawAction
    ) {
        RenderSystem.assertOnRenderThread();
        int lw = clampInt(width, 1, MAX_FBO_DIM);
        int lh = clampInt(height, 1, MAX_FBO_DIM);
        int bw = alignBucketDim(lw);
        int bh = alignBucketDim(lh);
        long now = System.currentTimeMillis();

        CachedFboSurface entry = activeSurfaces.get(key);
        if (entry != null && (entry.bucketWidth != bw || entry.bucketHeight != bh)) {
            activeSurfaces.remove(key);
            recycleTarget(entry.bucketWidth, entry.bucketHeight, entry.target);
            entry = null;
        }

        if (entry == null) {
            while (activeSurfaces.size() >= maxActiveEntries) {
                Iterator<Map.Entry<String, CachedFboSurface>> it = activeSurfaces.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                CachedFboSurface evicted = it.next().getValue();
                it.remove();
                recycleTarget(evicted.bucketWidth, evicted.bucketHeight, evicted.target);
            }
            TextureTarget borrowed = borrowOrCreateTarget(bw, bh);
            entry = new CachedFboSurface(key, lw, lh, bw, bh, borrowed, true, revision, now);
            activeSurfaces.put(key, entry);
        } else {
            boolean dimChanged = entry.logicalWidth != lw || entry.logicalHeight != lh;
            boolean revChanged = entry.bakedRevision != revision;
            entry.logicalWidth = lw;
            entry.logicalHeight = lh;
            entry.lastUsedAtMs = now;
            if (forceDirty || dimChanged || revChanged) {
                entry.dirty = true;
                entry.bakedRevision = revision;
            }
        }

        if (entry.dirty) {
            Minecraft mc = Minecraft.getInstance();
            RenderTarget mainTarget = mc.getMainRenderTarget();
            boolean scissorWasEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            boolean blendWasEnabled = GL11.glIsEnabled(GL11.GL_BLEND);
            Matrix4f savedProjection = new Matrix4f(RenderSystem.getProjectionMatrix());
            VertexSorting savedSorting = RenderSystem.getVertexSorting();
            try {
                if (scissorWasEnabled) {
                    GL11.glDisable(GL11.GL_SCISSOR_TEST);
                }
                entry.target.setClearColor(0f, 0f, 0f, 0f);
                entry.target.clear(Minecraft.ON_OSX);
                entry.target.bindWrite(true);

                Matrix4f fboOrtho = new Matrix4f().setOrtho(0.0f, (float) bw, (float) bh, 0.0f, -1000.0f, 3000.0f);
                RenderSystem.setProjectionMatrix(fboOrtho, VertexSorting.ORTHOGRAPHIC_Z);

                RenderSystem.enableBlend();
                RenderSystem.blendFuncSeparate(
                        GlStateManager.SourceFactor.SRC_ALPHA,
                        GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                        GlStateManager.SourceFactor.ONE,
                        GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA
                );
                drawAction.accept(entry.target);
                entry.dirty = false;
            } finally {
                entry.target.unbindWrite();
                RenderSystem.setProjectionMatrix(savedProjection, savedSorting);
                mainTarget.bindWrite(true);
                if (scissorWasEnabled) {
                    GL11.glEnable(GL11.GL_SCISSOR_TEST);
                }
                RenderSystem.defaultBlendFunc();
                if (!blendWasEnabled) {
                    RenderSystem.disableBlend();
                }
                RenderSystem.setShaderColor(1f, 1f, 1f, 1f);
            }
        }

        return entry;
    }

    public void blitPremultiplied(
            CachedFboSurface surface,
            PoseStack poseStack,
            float x,
            float y,
            float width,
            float height,
            float alpha
    ) {
        RenderSystem.assertOnRenderThread();
        float clampedAlpha = Math.max(0f, Math.min(1f, alpha));
        if (clampedAlpha <= 0.001f) {
            return;
        }

        float uMax = (float) surface.logicalWidth / (float) surface.bucketWidth;
        float vMin = 1.0f - ((float) surface.logicalHeight / (float) surface.bucketHeight);

        boolean blendWasEnabled = GL11.glIsEnabled(GL11.GL_BLEND);
        RenderSystem.enableBlend();
        RenderSystem.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        RenderSystem.setShaderTexture(0, surface.target.getColorTextureId());
        surface.target.setFilterMode(GL11.GL_LINEAR);
        RenderSystem.setShaderColor(clampedAlpha, clampedAlpha, clampedAlpha, clampedAlpha);

        try {
            Matrix4f mat = poseStack.last().pose();
            Tesselator tesselator = Tesselator.getInstance();
            BufferBuilder buf = tesselator.getBuilder();
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
            buf.vertex(mat, x, y + height, 0f).uv(0f, vMin).endVertex();
            buf.vertex(mat, x + width, y + height, 0f).uv(uMax, vMin).endVertex();
            buf.vertex(mat, x + width, y, 0f).uv(uMax, 1f).endVertex();
            buf.vertex(mat, x, y, 0f).uv(0f, 1f).endVertex();
            tesselator.end();
        } finally {
            RenderSystem.setShaderColor(1f, 1f, 1f, 1f);
            RenderSystem.defaultBlendFunc();
            if (!blendWasEnabled) {
                RenderSystem.disableBlend();
            }
        }
    }

    public synchronized void purgeIdle() {
        purgeIdle(System.currentTimeMillis());
    }

    public synchronized void purgeIdle(long nowMs) {
        if (activeSurfaces.isEmpty() && idlePoolByBucket.isEmpty()) {
            return;
        }
        RenderSystem.assertOnRenderThread();
        Iterator<Map.Entry<String, CachedFboSurface>> iter = activeSurfaces.entrySet().iterator();
        while (iter.hasNext()) {
            CachedFboSurface entry = iter.next().getValue();
            if ((nowMs - entry.lastUsedAtMs) > idleExpireMs) {
                iter.remove();
                destroyBuffersQuietly(entry.target);
            }
        }

        Iterator<Map.Entry<Long, ArrayDeque<IdleTargetEntry>>> bucketIter = idlePoolByBucket.entrySet().iterator();
        while (bucketIter.hasNext()) {
            ArrayDeque<IdleTargetEntry> queue = bucketIter.next().getValue();
            Iterator<IdleTargetEntry> qIter = queue.iterator();
            while (qIter.hasNext()) {
                IdleTargetEntry idleEntry = qIter.next();
                if ((nowMs - idleEntry.recycledAtMs()) > idleExpireMs) {
                    qIter.remove();
                    destroyBuffersQuietly(idleEntry.target());
                }
            }
            if (queue.isEmpty()) {
                bucketIter.remove();
            }
        }
    }

    public synchronized void destroyAll() {
        for (CachedFboSurface entry : activeSurfaces.values()) {
            destroyBuffersQuietly(entry.target);
        }
        activeSurfaces.clear();
        for (ArrayDeque<IdleTargetEntry> q : idlePoolByBucket.values()) {
            for (IdleTargetEntry idleEntry : q) {
                destroyBuffersQuietly(idleEntry.target());
            }
            q.clear();
        }
        idlePoolByBucket.clear();
    }

    private TextureTarget borrowOrCreateTarget(int bw, int bh) {
        long bKey = packBucketKey(bw, bh);
        ArrayDeque<IdleTargetEntry> queue = idlePoolByBucket.get(bKey);
        if (queue != null && !queue.isEmpty()) {
            TextureTarget borrowed = queue.removeLast().target();
            if (queue.isEmpty()) {
                idlePoolByBucket.remove(bKey);
            }
            return borrowed;
        }
        TextureTarget created = new TextureTarget(bw, bh, true, Minecraft.ON_OSX);
        created.setClearColor(0f, 0f, 0f, 0f);
        created.setFilterMode(GL11.GL_LINEAR);
        return created;
    }

    private void recycleTarget(int bw, int bh, TextureTarget target) {
        int totalIdle = 0;
        for (ArrayDeque<IdleTargetEntry> q : idlePoolByBucket.values()) {
            totalIdle += q.size();
        }
        if (totalIdle >= maxIdleBuckets) {
            destroyBuffersQuietly(target);
            return;
        }
        long bKey = packBucketKey(bw, bh);
        idlePoolByBucket.computeIfAbsent(bKey, k -> new ArrayDeque<>(4))
                .addLast(new IdleTargetEntry(target, System.currentTimeMillis()));
    }

    private static void destroyBuffersQuietly(TextureTarget target) {
        try {
            target.destroyBuffers();
        } catch (Throwable ignored) {
        }
    }

    public static int alignBucketDim(int raw) {
        int clamped = clampInt(raw, MIN_FBO_DIM, MAX_FBO_DIM);
        int rem = clamped % BUCKET_STEP;
        return rem == 0 ? clamped : Math.min(MAX_FBO_DIM, clamped + BUCKET_STEP - rem);
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static long packBucketKey(int w, int h) {
        return (((long) w) << 32) | (((long) h) & 0xFFFF_FFFFL);
    }
}
