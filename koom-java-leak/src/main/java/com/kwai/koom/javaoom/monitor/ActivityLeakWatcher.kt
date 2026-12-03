package com.kwai.koom.javaoom.monitor

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.kwai.koom.base.MonitorLog
import com.kwai.koom.base.registerProcessLifecycleObserver
import com.kwai.koom.base.unregisterProcessLifecycleObserver
import java.io.Closeable
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/** 生命周期回调只维护弱引用；GC、重检和转储请求在独立线程执行。 */
internal class ActivityLeakWatcher(
  /** 生命周期回调注册目标。 */
  private val application: Application,
  /** 本次检测的配置。 */
  private val config: ActivityLeakConfig,
  /** 候选持续存活时调用的转储请求。 */
  private val onLeakDetected: () -> Unit,
  /** 可替换的单调时钟。 */
  private val clock: () -> Long = { SystemClock.uptimeMillis() },
  /** 可替换的调试器状态来源。 */
  private val isDebuggerConnected: () -> Boolean = { Debug.isDebuggerConnected() },
  /** 可替换的 GC 动作，始终在工作线程执行。 */
  private val gcAndFinalize: () -> Unit = {
    Runtime.getRuntime().gc()
    try {
      Thread.sleep(100L)
    } catch (interrupted: InterruptedException) {
      Thread.currentThread().interrupt()
    }
    Runtime.getRuntime().runFinalization()
  }
) : Application.ActivityLifecycleCallbacks, LifecycleEventObserver, Closeable {
  /** 防止关闭后接受新的候选或触发检查。 */
  private val closed = AtomicBoolean(false)
  /** 当前进程是否位于前台。 */
  private val foreground = AtomicBoolean(isProcessForeground())
  /** 保护待执行扫描任务。 */
  private val stateLock = Any()
  /** 只保存弱引用的重检状态机。 */
  private val tracker = ActivityLeakTracker<Activity>(config.maxRecheckCount)
  /** 负责 GC 和重检的专用线程。 */
  private val worker = HandlerThread(THREAD_NAME).apply { start() }
  /** 用于调度工作线程任务的 Handler。 */
  private val handler = Handler(worker.looper)
  /** 当前排队的扫描任务。 */
  private var scheduledScan: Runnable? = null
  /** 是否已注册生命周期回调。 */
  private var lifecycleCallbacksRegistered = false
  /** 是否已注册进程前后台观察者。 */
  private var processObserverRegistered = false

  /** 注册失败时释放已经创建的线程。 */
  init {
    try {
      application.registerActivityLifecycleCallbacks(this)
      lifecycleCallbacksRegistered = true
      application.registerProcessLifecycleObserver(this)
      processObserverRegistered = true
      MonitorLog.i(TAG, "activity leak watcher started")
    } catch (throwable: Throwable) {
      if (lifecycleCallbacksRegistered) {
        runCatching { application.unregisterActivityLifecycleCallbacks(this) }
      }
      closeWorker()
      MonitorLog.e(TAG, "unable to register activity lifecycle callbacks")
      throw throwable
    }
  }

  /** 该事件无需参与弱引用检测。 */
  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

  /** 前后台由进程生命周期维护，避免中途启动监听时丢失已有 Activity。 */
  override fun onActivityStarted(activity: Activity) = Unit

  /** 该事件无需参与弱引用检测。 */
  override fun onActivityResumed(activity: Activity) = Unit

  /** 该事件无需参与弱引用检测。 */
  override fun onActivityPaused(activity: Activity) = Unit

  /** 前后台由进程生命周期维护。 */
  override fun onActivityStopped(activity: Activity) = Unit

  /** 该事件无需参与弱引用检测。 */
  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

  /** 按进程前后台切换调整已排队候选的重检时间。 */
  override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
    when (event) {
      Lifecycle.Event.ON_START -> updateForeground(true)
      Lifecycle.Event.ON_STOP -> updateForeground(false)
      else -> Unit
    }
  }

  /** 为销毁的 Activity 记录弱引用，不在主线程执行 GC。 */
  override fun onActivityDestroyed(activity: Activity) {
    runCatching {
      synchronized(stateLock) {
        if (closed.get()) return
        if (tracker.enqueue(WeakReference(activity), clock(), config.gcDelayMillis)) {
          MonitorLog.i(TAG, "destroyed activity queued")
          scheduleNextScan()
        }
      }
    }.onFailure { MonitorLog.e(TAG, "unable to enqueue destroyed activity") }
  }

  /** 注销生命周期、清空候选并停止工作线程。 */
  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    if (lifecycleCallbacksRegistered) {
      runCatching { application.unregisterActivityLifecycleCallbacks(this) }
        .onFailure { MonitorLog.e(TAG, "unable to unregister lifecycle callbacks") }
      lifecycleCallbacksRegistered = false
    }
    if (processObserverRegistered) {
      application.unregisterProcessLifecycleObserver(this)
      processObserverRegistered = false
    }
    synchronized(stateLock) {
      scheduledScan?.let { handler.removeCallbacks(it) }
      scheduledScan = null
      tracker.clear()
    }
    closeWorker()
    MonitorLog.i(TAG, "activity leak watcher stopped")
  }

  /** 与停止操作互斥地更新前后台状态和候选时间。 */
  private fun updateForeground(isForeground: Boolean) {
    synchronized(stateLock) {
      if (closed.get()) return
      foreground.set(isForeground)
      tracker.reschedule(clock(), currentScanIntervalMillis())
      scheduleNextScan()
    }
  }

  /** 在工作线程扫描，并在 tracker 返回后按数量发起转储。 */
  private fun scan() {
    if (closed.get()) return
    runCatching {
      val result = tracker.scan(
        clock(), currentScanIntervalMillis(),
        config.skipWhenDebuggerConnected && isDebuggerConnected(), gcAndFinalize
      )
      if (result.checkedCount > 0 || result.collectedCount > 0 || result.deferredCount > 0) {
        MonitorLog.i(TAG, "scan checked=${result.checkedCount} collected=${result.collectedCount} " +
          "leaked=${result.leakedCount} deferred=${result.deferredCount}")
      }
      // 此时 tracker 的局部强引用均已退出作用域。
      if (result.leakedCount > 0 && !closed.get()) onLeakDetected()
    }.onFailure { MonitorLog.e(TAG, "activity leak scan failed") }
    if (!closed.get()) scheduleNextScan()
  }

  /** 将下一次扫描排入工作线程，并与 close 互斥。 */
  private fun scheduleNextScan() {
    synchronized(stateLock) {
      if (closed.get()) return
      val dueAt = tracker.nextDueAtMillis() ?: return
      val delay = (dueAt - clock()).coerceAtLeast(0L)
      lateinit var task: Runnable
      task = Runnable {
        synchronized(stateLock) {
          if (scheduledScan === task) scheduledScan = null
        }
        scan()
      }
      scheduledScan?.let { handler.removeCallbacks(it) }
      scheduledScan = task
      if (!handler.postDelayed(task, delay)) {
        scheduledScan = null
        MonitorLog.e(TAG, "unable to schedule activity leak scan")
      }
    }
  }

  /** 获取当前前后台状态对应的重检间隔。 */
  private fun currentScanIntervalMillis(): Long =
    if (foreground.get()) config.foregroundScanIntervalMillis else config.backgroundScanIntervalMillis

  /** 停止工作线程并等待其退出；线程自身关闭时不等待自身。 */
  private fun closeWorker() {
    runCatching { handler.removeCallbacksAndMessages(null) }
      .onFailure { MonitorLog.e(TAG, "unable to clear activity leak tasks") }
    runCatching { worker.quitSafely() }
      .onFailure { MonitorLog.e(TAG, "unable to stop activity leak thread") }
    if (Thread.currentThread() !== worker) {
      runCatching { worker.join(THREAD_JOIN_TIMEOUT_MILLIS) }
        .onFailure { MonitorLog.e(TAG, "unable to join activity leak thread") }
    }
  }

  private companion object {
    /** 日志标签。 */
    const val TAG = "ActivityLeakWatcher"
    /** 后台工作线程名称。 */
    const val THREAD_NAME = "koom-activity-leak"
    /** 停止时等待线程退出的最长时间。 */
    const val THREAD_JOIN_TIMEOUT_MILLIS = 2_000L

    /** 查询初始进程状态，查询失败时使用前台间隔。 */
    fun isProcessForeground(): Boolean = runCatching {
      val info = ActivityManager.RunningAppProcessInfo()
      ActivityManager.getMyMemoryState(info)
      info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(true)
  }
}
