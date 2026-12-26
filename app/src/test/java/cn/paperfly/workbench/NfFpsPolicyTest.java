package cn.paperfly.workbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.TreeSet;

import org.junit.Test;

public final class NfFpsPolicyTest {
    @Test public void foregroundOverridesGlobalAndFallsBackWhenBlank() {
        assertEquals(20, NfFpsPolicy.effectiveForeground(20, 30));
        assertEquals(60, NfFpsPolicy.effectiveForeground(60, 30));
        assertEquals(30, NfFpsPolicy.effectiveForeground(0, 30));
        assertEquals(0, NfFpsPolicy.effectiveForeground(0, 0));
    }

    @Test public void limitIsEffectiveOnlyBelowPeakRefresh() {
        assertTrue(NfFpsPolicy.isLimitEffective(30, 60));
        assertFalse(NfFpsPolicy.isLimitEffective(60, 60));
        assertFalse(NfFpsPolicy.isLimitEffective(90, 60));
        assertFalse(NfFpsPolicy.isLimitEffective(0, 60));
    }

    @Test public void paceOnlyWhenTargetBelowMinimumRefresh() {
        assertTrue(NfFpsPolicy.needsPace(30, 60));
        assertTrue(NfFpsPolicy.needsPace(45, 120));
        assertFalse(NfFpsPolicy.needsPace(60, 60));
        assertFalse(NfFpsPolicy.needsPace(90, 60));
        assertFalse(NfFpsPolicy.needsPace(0, 60));
    }

    @Test public void pickFallsBackToTargetWhenNoSupportedRateBelow() {
        TreeSet<Integer> sixty = new TreeSet<>();
        sixty.add(60);
        assertEquals(30, NfFpsPolicy.pickFor(sixty, 30));
        assertEquals(60, NfFpsPolicy.pickFor(sixty, 60));
        TreeSet<Integer> high = new TreeSet<>();
        high.add(60);
        high.add(120);
        assertEquals(60, NfFpsPolicy.pickFor(high, 90));
        assertEquals(60, NfFpsPolicy.pickFor(high, 60));
        assertEquals(120, NfFpsPolicy.pickFor(high, 120));
    }

    @Test public void graceDisablesWhenSmartOff() {
        long now = 100_000_000_000L;
        assertEquals(0, NfFpsPolicy.graceUntil(false, now, now, now, 5_000_000_000L, 15_000_000_000L));
    }

    @Test public void graceUsesLaterOfColdStartAndWarmSwitch() {
        long now = 100_000_000_000L;
        long warm = 5_000_000_000L;
        long cold = 15_000_000_000L;
        // 新进程刚启动 2 秒：冷启动宽限到 进程创建+15s = now+13s
        long procStart = now - 2_000_000_000L;
        assertEquals(procStart + cold, NfFpsPolicy.graceUntil(true, now, now, procStart, warm, cold));
        // 老旧进程刚切前台：只有热切换宽限 now+5s
        long oldProc = now - 600_000_000_000L;
        assertEquals(now + warm, NfFpsPolicy.graceUntil(true, now, now, oldProc, warm, cold));
        // 取不到进程启动时间时退化为热切换宽限
        assertEquals(now + warm, NfFpsPolicy.graceUntil(true, now, now, 0, warm, cold));
    }

    @Test public void graceIsCappedWhenTimeSourceLooksBroken() {
        long now = 100_000_000_000L;
        long until = NfFpsPolicy.graceUntil(true, now, now, now + 900_000_000_000L, 5_000_000_000L, 15_000_000_000L);
        assertEquals(now + 5_000_000_000L, until);
    }
}