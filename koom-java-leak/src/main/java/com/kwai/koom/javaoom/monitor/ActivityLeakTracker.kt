package com.kwai.koom.javaoom.monitor

import java.lang.ref.WeakReference

/** 不依赖 Android 线程的弱引用重检状态机。 */
internal class ActivityLeakTracker<T : Any>(
  /** 到达此次数时移除并报告仍存活的候选。 */
  private val maxRecheckCount: Int
) {
  /** 仅保存弱引用及其下一次检查状态。 */
  private data class Candidate<T : Any>(
    val reference: WeakReference<T>,
    var nextCheckAtMillis: Long,
    var recheckCount: Int
  )

  /** 保护生命周期线程和扫描线程共享的候选。 */
  private val lock = Any()
  /** 尚未完成重检的候选。 */
  private val candidates = ArrayList<Candidate<T>>()

  /** 当前候选数量，仅用于诊断和测试。 */
  val size: Int
    get() = synchronized(lock) { candidates.size }

  /** 记录弱引用，同一存活对象不会重复入队。 */
  fun enqueue(reference: WeakReference<T>, nowMillis: Long, delayMillis: Long): Boolean {
    val target = reference.get() ?: return false
    return synchronized(lock) {
      if (candidates.any { it.reference.get() === target }) {
        false
      } else {
        candidates.add(Candidate(reference, safeAdd(nowMillis, delayMillis), 0))
        true
      }
    }
  }

  /** 扫描到期候选，只返回数量，调用方在本方法返回后才申请堆转储。 */
  fun scan(
    nowMillis: Long,
    nextCheckDelayMillis: Long,
    debuggerConnected: Boolean,
    gcAndFinalize: () -> Unit
  ): ScanResult {
    if (debuggerConnected) {
      val deferred = synchronized(lock) {
        candidates.count {
          if (it.nextCheckAtMillis <= nowMillis) {
            it.nextCheckAtMillis = safeAdd(nowMillis, nextCheckDelayMillis)
            true
          } else {
            false
          }
        }
      }
      return ScanResult(0, 0, 0, deferred, true)
    }

    if (!synchronized(lock) { candidates.any { it.nextCheckAtMillis <= nowMillis } }) {
      return ScanResult.EMPTY
    }
    // GC 在扫描线程执行，不能持有候选锁或 Activity 强引用。
    gcAndFinalize()
    var checked = 0
    var collected = 0
    var leaked = 0
    synchronized(lock) {
      val iterator = candidates.iterator()
      while (iterator.hasNext()) {
        val candidate = iterator.next()
        if (candidate.nextCheckAtMillis > nowMillis) continue
        if (candidate.reference.get() == null) {
          iterator.remove()
          collected++
        } else {
          checked++
          candidate.recheckCount++
          if (candidate.recheckCount >= maxRecheckCount) {
            iterator.remove()
            leaked++
          } else {
            candidate.nextCheckAtMillis = safeAdd(nowMillis, nextCheckDelayMillis)
          }
        }
      }
    }
    return ScanResult(checked, collected, leaked, 0, false)
  }

  /** 返回最早的到期时间。 */
  fun nextDueAtMillis(): Long? = synchronized(lock) {
    candidates.map { it.nextCheckAtMillis }.min()
  }

  /** 前后台切换时按新状态的间隔重新调度候选。 */
  fun reschedule(nowMillis: Long, nextCheckDelayMillis: Long) = synchronized(lock) {
    candidates.forEach { it.nextCheckAtMillis = safeAdd(nowMillis, nextCheckDelayMillis) }
  }

  /** 停止检测时丢弃尚未处理的候选。 */
  fun clear() = synchronized(lock) { candidates.clear() }

  /** 一次扫描的统计，不携带被检测对象。 */
  data class ScanResult(
    val checkedCount: Int,
    val collectedCount: Int,
    val leakedCount: Int,
    val deferredCount: Int,
    val skippedByDebugger: Boolean
  ) {
    companion object {
      /** 没有到期候选时的结果。 */
      val EMPTY = ScanResult(0, 0, 0, 0, false)
    }
  }

  private companion object {
    /** 避免非常大的时间值加法溢出。 */
    fun safeAdd(first: Long, second: Long): Long {
      if (second <= 0L) return first
      return if (first > Long.MAX_VALUE - second) Long.MAX_VALUE else first + second
    }
  }
}
