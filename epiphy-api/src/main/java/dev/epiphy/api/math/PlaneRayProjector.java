// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.math;

import java.util.Locale;

/**
 * 三维空间悬浮 2D 平面（{@code surface = world_plane}）的正交基构建与视线射线求交器（纯标量数学实现，无 Minecraft 类依赖）。
 *
 * <p>坐标系约定（与 Minecraft 世界渲染及 {@code GuiGraphics} 2D 局部像素平面一致）：
 * <ul>
 *   <li>世界平面锚点位于 {@code (planeX, planeY, planeZ)}；</li>
 *   <li>局部右轴 {@code right} 对应 {@code +u}（向右像素增加），局部下轴 {@code down} 对应 {@code +v}（向下像素增加），法线 {@code normal} 指向正面观察侧；</li>
 *   <li>支持 {@link BillboardMode#FIXED}、{@link BillboardMode#VERTICAL} 与 {@link BillboardMode#CENTER} 三种姿态模式。</li>
 * </ul>
 *
 * <p>已知边界：
 * <ul>
 *   <li>当视线方向与平面法线近乎正交（{@code |dot(rayDir, normal)| <= 1e-6}）或交点位于射线起点后方（{@code t < 0}）时返回 {@code null}；</li>
 *   <li>本类仅计算几何空间射线与有界矩形平面的精确交点，物理方块遮挡判定需在调用侧结合世界方块碰撞体射线检测二次核验。</li>
 * </ul>
 */
public final class PlaneRayProjector {

    private static final double DEG_TO_RAD = Math.PI / 180.0;
    public static final double DEFAULT_BLOCKS_PER_PIXEL = 1.0 / 64.0;

    private PlaneRayProjector() {}

    public enum BillboardMode {
        CENTER,
        VERTICAL,
        FIXED;

        public static BillboardMode fromWire(String raw) {
            if (raw == null) {
                return VERTICAL;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "center" -> CENTER;
                case "fixed" -> FIXED;
                default -> VERTICAL;
            };
        }
    }

    /**
     * 世界平面在当前帧的局部三维正交单位基向量组。
     */
    public static final class PlaneBasis {
        public final double rightX;
        public final double rightY;
        public final double rightZ;
        public final double downX;
        public final double downY;
        public final double downZ;
        public final double normalX;
        public final double normalY;
        public final double normalZ;

        public PlaneBasis(
                double rightX, double rightY, double rightZ,
                double downX, double downY, double downZ,
                double normalX, double normalY, double normalZ
        ) {
            this.rightX = rightX;
            this.rightY = rightY;
            this.rightZ = rightZ;
            this.downX = downX;
            this.downY = downY;
            this.downZ = downZ;
            this.normalX = normalX;
            this.normalY = normalY;
            this.normalZ = normalZ;
        }
    }

    /**
     * 射线与有界世界 2D 平面的求交结果。
     */
    public static final class RayHitResult {
        public final double distance;
        public final double worldX;
        public final double worldY;
        public final double worldZ;
        public final double localX;
        public final double localY;
        public final double normalizedU;
        public final double normalizedV;
        public final boolean frontFace;

        public RayHitResult(
                double distance,
                double worldX,
                double worldY,
                double worldZ,
                double localX,
                double localY,
                double normalizedU,
                double normalizedV,
                boolean frontFace
        ) {
            this.distance = distance;
            this.worldX = worldX;
            this.worldY = worldY;
            this.worldZ = worldZ;
            this.localX = localX;
            this.localY = localY;
            this.normalizedU = normalizedU;
            this.normalizedV = normalizedV;
            this.frontFace = frontFace;
        }
    }

    public static PlaneBasis computeBasis(
            BillboardMode mode,
            double planeX, double planeY, double planeZ,
            double cameraX, double cameraY, double cameraZ
    ) {
        return computeBasis(mode, planeX, planeY, planeZ, cameraX, cameraY, cameraZ, 0.0, 0.0, 0.0);
    }

    public static PlaneBasis computeBasis(
            BillboardMode mode,
            double planeX, double planeY, double planeZ,
            double cameraX, double cameraY, double cameraZ,
            double yawDeg, double pitchDeg, double rollDeg
    ) {
        double nx;
        double ny;
        double nz;
        double rx;
        double ry;
        double rz;
        double ux;
        double uy;
        double uz;

        switch (mode != null ? mode : BillboardMode.VERTICAL) {
            case VERTICAL -> {
                double dx = cameraX - planeX;
                double dz = cameraZ - planeZ;
                double horizLen = Math.hypot(dx, dz);
                if (horizLen > 1e-6) {
                    nx = dx / horizLen;
                    ny = 0.0;
                    nz = dz / horizLen;
                } else {
                    nx = 0.0;
                    ny = 0.0;
                    nz = 1.0;
                }
                rx = -nz;
                ry = 0.0;
                rz = nx;
                ux = 0.0;
                uy = 1.0;
                uz = 0.0;
            }
            case CENTER -> {
                double dx = cameraX - planeX;
                double dy = cameraY - planeY;
                double dz = cameraZ - planeZ;
                double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (len > 1e-6) {
                    nx = dx / len;
                    ny = dy / len;
                    nz = dz / len;
                } else {
                    nx = 0.0;
                    ny = 0.0;
                    nz = 1.0;
                }
                if (Math.abs(ny) < 0.999) {
                    double crx = -nz;
                    double crz = nx;
                    double rLen = Math.hypot(crx, crz);
                    rx = crx / rLen;
                    ry = 0.0;
                    rz = crz / rLen;
                } else {
                    rx = 1.0;
                    ry = 0.0;
                    rz = 0.0;
                }
                ux = ry * nz - rz * ny;
                uy = rz * nx - rx * nz;
                uz = rx * ny - ry * nx;
            }
            case FIXED -> {
                double yawRad = yawDeg * DEG_TO_RAD;
                double pitchRad = pitchDeg * DEG_TO_RAD;
                double cy = Math.cos(yawRad);
                double sy = Math.sin(yawRad);
                double cp = Math.cos(pitchRad);
                double sp = Math.sin(pitchRad);

                nx = -sy * cp;
                ny = -sp;
                nz = cy * cp;

                rx = -cy;
                ry = 0.0;
                rz = -sy;

                ux = ry * nz - rz * ny;
                uy = rz * nx - rx * nz;
                uz = rx * ny - ry * nx;
            }
            default -> throw new AssertionError();
        }

        double dxAxis = -ux;
        double dyAxis = -uy;
        double dzAxis = -uz;

        if (Math.abs(rollDeg) > 1e-6) {
            double rollRad = rollDeg * DEG_TO_RAD;
            double cr = Math.cos(rollRad);
            double sr = Math.sin(rollRad);
            double nRx = rx * cr + dxAxis * sr;
            double nRy = ry * cr + dyAxis * sr;
            double nRz = rz * cr + dzAxis * sr;

            double nDx = -rx * sr + dxAxis * cr;
            double nDy = -ry * sr + dyAxis * cr;
            double nDz = -rz * sr + dzAxis * cr;

            rx = nRx;
            ry = nRy;
            rz = nRz;
            dxAxis = nDx;
            dyAxis = nDy;
            dzAxis = nDz;
        }

        return new PlaneBasis(rx, ry, rz, dxAxis, dyAxis, dzAxis, nx, ny, nz);
    }

    public static RayHitResult intersectRay(
            double rayOriginX, double rayOriginY, double rayOriginZ,
            double rayDirX, double rayDirY, double rayDirZ,
            double planeX, double planeY, double planeZ,
            PlaneBasis basis,
            double minLocalX, double maxLocalX,
            double minLocalY, double maxLocalY
    ) {
        return intersectRay(
                rayOriginX, rayOriginY, rayOriginZ,
                rayDirX, rayDirY, rayDirZ,
                planeX, planeY, planeZ,
                basis,
                minLocalX, maxLocalX,
                minLocalY, maxLocalY,
                DEFAULT_BLOCKS_PER_PIXEL,
                64.0,
                true
        );
    }

    public static RayHitResult intersectRay(
            double rayOriginX, double rayOriginY, double rayOriginZ,
            double rayDirX, double rayDirY, double rayDirZ,
            double planeX, double planeY, double planeZ,
            PlaneBasis basis,
            double minLocalX, double maxLocalX,
            double minLocalY, double maxLocalY,
            double blocksPerPixel
    ) {
        return intersectRay(
                rayOriginX, rayOriginY, rayOriginZ,
                rayDirX, rayDirY, rayDirZ,
                planeX, planeY, planeZ,
                basis,
                minLocalX, maxLocalX,
                minLocalY, maxLocalY,
                blocksPerPixel,
                64.0,
                true
        );
    }

    public static RayHitResult intersectRay(
            double rayOriginX, double rayOriginY, double rayOriginZ,
            double rayDirX, double rayDirY, double rayDirZ,
            double planeX, double planeY, double planeZ,
            PlaneBasis basis,
            double minLocalX, double maxLocalX,
            double minLocalY, double maxLocalY,
            double blocksPerPixel,
            double maxDistance,
            boolean doubleSided
    ) {
        if (basis == null || blocksPerPixel <= 0.0 || maxLocalX <= minLocalX || maxLocalY <= minLocalY) {
            return null;
        }
        double dirLen = Math.sqrt(rayDirX * rayDirX + rayDirY * rayDirY + rayDirZ * rayDirZ);
        if (dirLen <= 1e-9) {
            return null;
        }
        double dx = rayDirX / dirLen;
        double dy = rayDirY / dirLen;
        double dz = rayDirZ / dirLen;

        double denom = dx * basis.normalX + dy * basis.normalY + dz * basis.normalZ;
        if (Math.abs(denom) <= 1e-6) {
            return null;
        }

        boolean frontFace = denom < 0.0;
        if (!doubleSided && !frontFace) {
            return null;
        }

        double diffX = planeX - rayOriginX;
        double diffY = planeY - rayOriginY;
        double diffZ = planeZ - rayOriginZ;
        double t = (diffX * basis.normalX + diffY * basis.normalY + diffZ * basis.normalZ) / denom;
        if (!Double.isFinite(t) || t < 0.0 || t > maxDistance) {
            return null;
        }

        double hitX = rayOriginX + dx * t;
        double hitY = rayOriginY + dy * t;
        double hitZ = rayOriginZ + dz * t;

        double relX = hitX - planeX;
        double relY = hitY - planeY;
        double relZ = hitZ - planeZ;

        double localX = (relX * basis.rightX + relY * basis.rightY + relZ * basis.rightZ) / blocksPerPixel;
        double localY = (relX * basis.downX + relY * basis.downY + relZ * basis.downZ) / blocksPerPixel;

        if (localX < minLocalX || localX > maxLocalX || localY < minLocalY || localY > maxLocalY) {
            return null;
        }

        double u = Math.max(0.0, Math.min(1.0, (localX - minLocalX) / (maxLocalX - minLocalX)));
        double v = Math.max(0.0, Math.min(1.0, (localY - minLocalY) / (maxLocalY - minLocalY)));

        return new RayHitResult(t, hitX, hitY, hitZ, localX, localY, u, v, frontFace);
    }
}
