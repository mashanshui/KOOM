package com.kwai.koom.demo.javaleak

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kwai.koom.base.MonitorManager
import com.kwai.koom.demo.MainActivity
import com.kwai.koom.javaoom.monitor.OOMHprofUploader
import com.kwai.koom.javaoom.monitor.OOMMonitor
import com.kwai.koom.javaoom.monitor.OOMMonitorConfig
import com.kwai.koom.javaoom.monitor.OOMReportUploader
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 验证默认关闭 Activity 检测时原有线程压力路径仍可独立工作。 */
@RunWith(AndroidJUnit4::class)
class KoomDefaultPressureInstrumentedTest {
  /** 销毁页面不创建检测器，真实线程压力仍产生 HPROF 和报告。 */
  @Test fun defaultDisabledActivityStillAllowsPressureReport() {
    /** 当前仪器会话及其目标应用。 */
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val application = instrumentation.targetContext.applicationContext as Application
    /** 报告内容及其分析完成信号。 */
    val report = AtomicReference<String>()
    val reportReady = CountDownLatch(1)
    /** HPROF 大小及其清理完成信号。 */
    val hprofReady = CountDownLatch(1)
    val hprofBytes = AtomicLong()
    /** 只配置压力阈值，保持 Activity 检测默认关闭。 */
    val config = OOMMonitorConfig.Builder().setThreadThreshold(50).setMaxOverThresholdCount(1)
      .setLoopInterval(60_000L).setEnableHprofDumpAnalysis(true)
      .setHprofUploader(object : OOMHprofUploader {
        /** 记录真实 HPROF 大小并清理测试文件。 */
        override fun upload(file: File, type: OOMHprofUploader.HprofType) {
          hprofBytes.set(file.length())
          if (file.exists() && !file.delete()) Log.w("KoomDefaultPressure", "测试 HPROF 清理失败")
          hprofReady.countDown()
        }
      })
      .setReportUploader(object : OOMReportUploader {
        /** 保存压力分析报告供测试断言。 */
        override fun upload(file: File, content: String) {
          report.set(content)
          reportReady.countDown()
        }
      }).build()
    assertFalse("独立 KOOM 默认不启用 Activity 检测", config.activityLeakConfig.enabled)
    MonitorManager.addMonitorConfig(config)
    /** 持续前台页面，确保 KOOM 能启动独立分析服务。 */
    val foreground = instrumentation.startActivitySync(
      Intent(application, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    /** 用于按测试结束信号释放线程压力。 */
    val releaseThreads = CountDownLatch(1)
    val threads = mutableListOf<Thread>()
    try {
      instrumentation.waitForIdleSync()
      SystemClock.sleep(1_000L)
      OOMMonitor.startLoop(true, false, 60_000L)
      /** 被正常销毁、但在测试栈中保持强引用的页面。 */
      val activity = instrumentation.startActivitySync(
        Intent(application, JavaLeakTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      instrumentation.runOnMainSync { activity.finish() }
      instrumentation.waitForIdleSync()
      SystemClock.sleep(2_500L)
      /** 直接核对没有创建 Activity 检测器，也没有受理堆转储。 */
      val watcher = OOMMonitor::class.java.getDeclaredField("mActivityLeakWatcher").apply { isAccessible = true }
      assertNull("默认关闭时不能创建 Activity 监听器", watcher.get(OOMMonitor))
      val coordinatorField = OOMMonitor::class.java.getDeclaredField("mDumpCoordinator").apply { isAccessible = true }
      val coordinator = coordinatorField.get(OOMMonitor)
      assertFalse("单独销毁 Activity 不应受理转储", coordinator.javaClass.getDeclaredMethod("hasDumped").invoke(coordinator) as Boolean)

      // 阻塞测试线程构造可控压力，再执行原有 OOM 采样入口。
      repeat(64) { index ->
        threads += Thread({ releaseThreads.await(120, TimeUnit.SECONDS) }, "koom-pressure-$index").apply { start() }
      }
      OOMMonitor.call()
      assertTrue("线程压力未生成分析报告", reportReady.await(120, TimeUnit.SECONDS))
      assertTrue("线程压力未回调 HPROF", hprofReady.await(10, TimeUnit.SECONDS))
      assertTrue("线程压力 HPROF 为空", hprofBytes.get() > 0)
      /** 服务端报告沿用原有线程压力原因。 */
      val reason = JSONObject(report.get()).getJSONObject("runningInfo").getString("dumpReason")
      assertTrue("未保留原有线程压力原因", reason.contains("reason_thread_oom"))
      Log.i("KoomDefaultPressure", "默认关闭 Activity 检测时线程压力报告已完成，HPROF 字节=${hprofBytes.get()}")
    } finally {
      releaseThreads.countDown()
      threads.forEach { it.join(1_000L) }
      OOMMonitor.stopLoop()
      instrumentation.runOnMainSync { foreground.finish() }
    }
  }
}
