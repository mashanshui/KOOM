package com.kwai.koom.javaoom.monitor

import java.lang.ref.WeakReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 在普通 JVM 上验证弱引用重检和调度。 */
class ActivityLeakTrackerTest {
  /** 已回收的候选被移除且不会报告泄漏。 */
  @Test fun collectedCandidateDoesNotLeak() {
    val tracker = ActivityLeakTracker<Any>(2)
    val retained = Any()
    val reference = WeakReference(retained)
    assertTrue(tracker.enqueue(reference, 0, 2))
    reference.clear()
    val result = tracker.scan(2, 10, false) { }
    assertEquals(1, result.collectedCount)
    assertEquals(0, result.leakedCount)
    assertEquals(0, tracker.size)
  }

  /** 候选持续存活时按次数重检，达到上限后只报告一次。 */
  @Test fun retainedCandidateIsReportedAtLimit() {
    val tracker = ActivityLeakTracker<Any>(2)
    val retained = Any()
    val reference = WeakReference(retained)
    assertTrue(tracker.enqueue(reference, 0, 2))
    assertFalse(tracker.enqueue(reference, 0, 2))
    assertEquals(0, tracker.scan(2, 10, false) { }.leakedCount)
    assertEquals(12L, tracker.nextDueAtMillis())
    assertEquals(1, tracker.scan(12, 10, false) { }.leakedCount)
    assertEquals(0, tracker.scan(22, 10, false) { }.leakedCount)
    assertTrue(reference.get() === retained)
  }

  /** 调试器连接时延期，不执行 GC 也不累计次数。 */
  @Test fun debuggerDefersWithoutGcOrRecheck() {
    val tracker = ActivityLeakTracker<Any>(1)
    val retained = Any()
    var gcCount = 0
    tracker.enqueue(WeakReference(retained), 0, 1)
    val skipped = tracker.scan(1, 20, true) { gcCount++ }
    assertTrue(skipped.skippedByDebugger)
    assertEquals(1, skipped.deferredCount)
    assertEquals(0, gcCount)
    assertEquals(21L, tracker.nextDueAtMillis())
    assertEquals(1, tracker.scan(21, 20, false) { gcCount++ }.leakedCount)
    assertEquals(1, gcCount)
    assertTrue(retained.javaClass == Any::class.java)
  }

  /** 前后台切换按新间隔重新调度，关闭时清空待检查候选。 */
  @Test fun foregroundBackgroundAndCloseRescheduleCandidates() {
    val tracker = ActivityLeakTracker<Any>(2)
    val retained = Any()
    tracker.enqueue(WeakReference(retained), 0, 2)
    tracker.reschedule(5, 1_200_000)
    assertEquals(1_200_005L, tracker.nextDueAtMillis())
    tracker.reschedule(10, 60_000)
    assertEquals(60_010L, tracker.nextDueAtMillis())
    tracker.clear()
    assertEquals(null, tracker.nextDueAtMillis())
    assertEquals(0, tracker.scan(60_010, 1, false) { }.leakedCount)
    assertTrue(retained.javaClass == Any::class.java)
  }
}
