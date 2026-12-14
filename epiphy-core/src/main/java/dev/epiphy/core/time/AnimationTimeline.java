// RAL-1.6 WITH RAL-ECO-MC-1.0
package dev.epiphy.core.time;

/**
 * Each renderer owns a separate logical timeline. Sample the clock outside this monitor.
 * Limitations: assumes a stable source identity per epoch. Elapsed CPU time needs System.nanoTime().
 */
public final class AnimationTimeline {
    private Object source;
    private long sourceOrigin, logicalOrigin, lastLogical, lastWall;

    public AnimationTimeline(Object initialSource, long origin) {
        source = initialSource;
        sourceOrigin = logicalOrigin = lastLogical = lastWall = origin;
    }

    public synchronized long map(Object next, long raw, long wall) {
        if (source != next) {
            source = next;
            sourceOrigin = raw;
            logicalOrigin = lastLogical + Math.max(0L, wall - lastWall);
        }
        lastWall = Math.max(lastWall, wall);
        lastLogical = Math.max(lastLogical, logicalOrigin + Math.max(0L, raw - sourceOrigin));
        return lastLogical;
    }
}
