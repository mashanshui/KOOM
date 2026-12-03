package com.kwai.koom.javaoom.monitor

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.kwai.koom.base.CommonConfig
import com.kwai.koom.base.MonitorManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 在 Android 运行时验证检测线程、状态切换及关闭。 */
@RunWith(AndroidJUnit4::class)
class ActivityLeakWatcherInstrumentedTest {
  /** 测试进程的 Application。 */
  private lateinit var application: Application

  /** 初始化 KOOM 日志所需的公共配置。 */
  @Before fun prepare() {
    application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    MonitorManager.initCommonConfig(
      CommonConfig.Builder().setApplication(application).setSdkVersionMatch(true)
        .setVersionNameInvoker { "watcher-test" }.build()
    )
  }

  /** 滞留候选在工作线程触发，关闭后的事件不再触发。 */
  @Test fun retainedCandidateRunsOffMainThreadAndStops() {
    val retained = createActivity()
    val callback = CountDownLatch(1)
    val callbackOnMain = AtomicBoolean(true)
    val callbacks = AtomicInteger()
    val watcher = ActivityLeakWatcher(
      application,
      ActivityLeakConfig(enabled = true, maxRecheckCount = 1, gcDelayMillis = 30),
      onLeakDetected = {
        callbackOnMain.set(Looper.myLooper() == Looper.getMainLooper())
        callbacks.incrementAndGet()
        callback.countDown()
      },
      gcAndFinalize = { }
    )
    try {
      watcher.onActivityDestroyed(retained)
      assertTrue(callback.await(5, TimeUnit.SECONDS))
      assertFalse(callbackOnMain.get())
      watcher.close()
      watcher.onActivityDestroyed(retained)
      Thread.sleep(100)
      assertEquals(1, callbacks.get())
    } finally {
      watcher.close()
    }
  }

  /** 调试器连接时不执行 GC；断开后可以继续检查。 */
  @Test fun debuggerDefersAndThenResumes() {
    val retained = createActivity()
    val debug = AtomicBoolean(true)
    val gcCalls = AtomicInteger()
    val callback = CountDownLatch(1)
    val watcher = ActivityLeakWatcher(
      application,
      ActivityLeakConfig(enabled = true, foregroundScanIntervalMillis = 40,
        backgroundScanIntervalMillis = 40, maxRecheckCount = 1, gcDelayMillis = 20),
      onLeakDetected = { callback.countDown() },
      isDebuggerConnected = { debug.get() },
      gcAndFinalize = { gcCalls.incrementAndGet() }
    )
    try {
      watcher.onActivityDestroyed(retained)
      Thread.sleep(180)
      assertEquals(0, gcCalls.get())
      assertEquals(1L, callback.count)
      debug.set(false)
      assertTrue(callback.await(5, TimeUnit.SECONDS))
      assertEquals(1, gcCalls.get())
    } finally {
      watcher.close()
    }
  }

  /** 后台切换延后重检，回到前台后重新按前台间隔触发。 */
  @Test fun foregroundAndBackgroundUseSeparateIntervals() {
    val retained = createActivity()
    val owner = object : LifecycleOwner {
      /** 被测代码只读取事件，不访问生命周期对象。 */
      override fun getLifecycle(): Lifecycle = throw UnsupportedOperationException()
    }
    val firstCheck = CountDownLatch(1)
    val callback = CountDownLatch(1)
    val watcher = ActivityLeakWatcher(
      application,
      ActivityLeakConfig(enabled = true, foregroundScanIntervalMillis = 200,
        backgroundScanIntervalMillis = 2_000, maxRecheckCount = 2, gcDelayMillis = 20),
      onLeakDetected = { callback.countDown() },
      gcAndFinalize = { firstCheck.countDown() }
    )
    try {
      watcher.onStateChanged(owner, Lifecycle.Event.ON_START)
      watcher.onActivityDestroyed(retained)
      assertTrue(firstCheck.await(5, TimeUnit.SECONDS))
      watcher.onStateChanged(owner, Lifecycle.Event.ON_STOP)
      assertFalse(callback.await(500, TimeUnit.MILLISECONDS))
      watcher.onStateChanged(owner, Lifecycle.Event.ON_START)
      assertTrue(callback.await(5, TimeUnit.SECONDS))
    } finally {
      watcher.close()
    }
  }

  /** 关闭前排队但未开始的检查不会执行或触发报告。 */
  @Test fun closeCancelsPendingCheck() {
    val retained = createActivity()
    val callbacks = AtomicInteger()
    val gcCalls = AtomicInteger()
    val watcher = ActivityLeakWatcher(
      application,
      ActivityLeakConfig(enabled = true, maxRecheckCount = 1, gcDelayMillis = 300),
      onLeakDetected = { callbacks.incrementAndGet() },
      gcAndFinalize = { gcCalls.incrementAndGet() }
    )
    watcher.onActivityDestroyed(retained)
    watcher.close()
    Thread.sleep(400)
    assertEquals(0, gcCalls.get())
    assertEquals(0, callbacks.get())
  }

  /** 实际启动并销毁 Activity，验证系统生命周期回调已注册。 */
  @Test fun realLifecycleIsObservedAndWatcherCanRestart() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val callback = CountDownLatch(1)
    val config = ActivityLeakConfig(enabled = true, maxRecheckCount = 1, gcDelayMillis = 30)
    val first = ActivityLeakWatcher(application, config, onLeakDetected = { callback.countDown() },
      gcAndFinalize = { })
    val activity = instrumentation.startActivitySync(
      Intent(application, WatcherTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    try {
      instrumentation.runOnMainSync { activity.finish() }
      assertTrue(callback.await(5, TimeUnit.SECONDS))
    } finally {
      first.close()
    }

    val restarted = CountDownLatch(1)
    val second = ActivityLeakWatcher(application, config, onLeakDetected = { restarted.countDown() },
      gcAndFinalize = { })
    try {
      val next = instrumentation.startActivitySync(
        Intent(application, WatcherTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      )
      instrumentation.runOnMainSync { next.finish() }
      assertTrue(restarted.await(5, TimeUnit.SECONDS))
    } finally {
      second.close()
    }
  }

  /** 在主线程创建未启动的 Activity，供测试直接发送生命周期事件。 */
  private fun createActivity(): Activity {
    lateinit var activity: Activity
    InstrumentationRegistry.getInstrumentation().runOnMainSync { activity = Activity() }
    return activity
  }
}

/** 只供设备测试启动的 Activity。 */
class WatcherTestActivity : Activity()
