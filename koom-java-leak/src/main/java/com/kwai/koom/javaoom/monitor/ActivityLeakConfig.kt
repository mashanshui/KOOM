package com.kwai.koom.javaoom.monitor

/** Activity 销毁后弱引用重检的配置；独立接入 KOOM 时默认关闭。 */
data class ActivityLeakConfig @JvmOverloads constructor(
  /** 是否在主进程启动 Activity 检测。 */
  val enabled: Boolean = false,
  /** 应用位于前台时的重检间隔。 */
  val foregroundScanIntervalMillis: Long = 60_000L,
  /** 应用位于后台时的重检间隔。 */
  val backgroundScanIntervalMillis: Long = 20L * 60L * 1_000L,
  /** 单个销毁的 Activity 允许的最大重检次数。 */
  val maxRecheckCount: Int = 10,
  /** Activity 销毁后首次执行 GC 和检查前的延迟。 */
  val gcDelayMillis: Long = 2_000L,
  /** 调试器连接时是否延期到期检查。 */
  val skipWhenDebuggerConnected: Boolean = true
) {
  /** 防止无效间隔或无限重检造成后台资源消耗。 */
  init {
    require(foregroundScanIntervalMillis in 1L..MAX_SCAN_INTERVAL_MILLIS)
    require(backgroundScanIntervalMillis in 1L..MAX_SCAN_INTERVAL_MILLIS)
    require(maxRecheckCount in 1..MAX_RECHECK_COUNT)
    require(gcDelayMillis in 1L..MAX_GC_DELAY_MILLIS)
  }

  /** 配置允许的上限。 */
  companion object {
    /** 前后台扫描周期最长为七天。 */
    const val MAX_SCAN_INTERVAL_MILLIS = 7L * 24L * 60L * 60L * 1_000L
    /** 单个候选最多重检一百次。 */
    const val MAX_RECHECK_COUNT = 100
    /** 首次检查最长延迟五分钟。 */
    const val MAX_GC_DELAY_MILLIS = 5L * 60L * 1_000L
  }
}
