package cn.paperfly.workbench;

import java.util.TreeSet;

/**
 * 帧数限制的纯计算规则（不依赖 Android API，便于本地单元测试）。
 * 两个数值：全局帧数限制 global、前台帧数限制 foreground（前台和虚拟屏）；
 * 前台优先于全局：前台数值 > 0 时前台目标按前台值，其余按全局值；前台留空时前台也按全局值。
 */
final class NfFpsPolicy {
    /** 智能限制：冷启动（新进程）宽限 15 秒、热切换/切回前台宽限 5 秒。 */
    static final long GRACE_COLD_NS = 15_000_000_000L;
    static final long GRACE_WARM_NS = 5_000_000_000L;

    private NfFpsPolicy() {}

    static int clampFps(int value) {
        return (value >= 1 && value <= 1200) ? value : 0;
    }

    /** 前台有效目标：前台填了用前台，留空跟随全局。 */
    static int effectiveForeground(int foreground, int global) {
        return foreground > 0 ? foreground : Math.max(0, global);
    }

    static boolean isLimitEffective(int target, int peakHz) {
        return target > 0 && peakHz > 0 && target < peakHz;
    }

    static boolean needsPace(int target, int minHz) {
        return target > 0 && minHz > 0 && target < minHz;
    }

    /** 按设备支持刷新率档位向下取整；没有不高于目标的档位时直接返回目标值（由 SF divisor 负责）。 */
    static int pickFor(TreeSet<Integer> rates, int target) {
        int best = -1;
        if (rates != null) {
            for (int hz : rates) {
                if (hz <= target) best = Math.max(best, hz);
            }
        }
        return best > 0 ? best : target;
    }

    /**
     * 智能限制宽限期截止时间（纳秒时间基准）。
     * 冷启动按进程创建时间 + 冷启动宽限；热切换按首次成为可见目标的时间 + 热切换宽限，两者取更晚的。
     * 任一时间为 0（取不到）时该项不参与。
     */
    static long graceUntil(boolean smart, long nowNs, long firstSeenNs, long procStartNs, long warmNs, long coldNs) {
        if (!smart) return 0;
        long bySeen = firstSeenNs > 0 ? firstSeenNs + warmNs : 0;
        long byProc = procStartNs > 0 ? procStartNs + coldNs : 0;
        long until = Math.max(bySeen, byProc);
        // 宽限最多从首次发现起算也不会超过冷启动上限，避免时间来源异常导致长期不限帧
        if (until > nowNs + Math.max(warmNs, coldNs) + 1_000_000_000L) {
            until = nowNs + Math.min(warmNs, coldNs);
        }
        return until;
    }
}