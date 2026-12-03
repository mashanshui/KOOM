package com.kwai.koom.demo.javaleak

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kwai.koom.base.MonitorManager
import com.kwai.koom.demo.javaleak.test.ActivityLeakMaker
import com.kwai.koom.javaoom.monitor.ActivityLeakConfig
import com.kwai.koom.javaoom.monitor.OOMHprofUploader
import com.kwai.koom.javaoom.monitor.OOMMonitor
import com.kwai.koom.javaoom.monitor.OOMMonitorConfig
import com.kwai.koom.javaoom.monitor.OOMReportUploader
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 仅使用 KOOM 示例程序验证真实 Activity 泄漏、堆分析和报告交付。 */
@RunWith(AndroidJUnit4::class)
class KoomStandaloneActivityLeakTest {
  /** 模拟业务强引用，检查 Activity 原因、HPROF 和报告引用路径。 */
  @Test fun retainedActivityProducesStandaloneReport() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val application = instrumentation.targetContext.applicationContext as Application
    val report = AtomicReference<String>()
    val reportReady = CountDownLatch(1)
    val hprofReady = CountDownLatch(1)
    val hprofSize = AtomicReference<Long>()
    val config = OOMMonitorConfig.Builder()
      .setLoopInterval(60_000L)
      .setActivityLeakConfig(ActivityLeakConfig(enabled = true, foregroundScanIntervalMillis = 1_000L,
        backgroundScanIntervalMillis = 1_000L, maxRecheckCount = 1, gcDelayMillis = 1_000L,
        skipWhenDebuggerConnected = false))
      .setHprofUploader(object : OOMHprofUploader {
        /** 只记录本地 HPROF 大小，不上传文件。 */
        override fun upload(file: File, type: OOMHprofUploader.HprofType) {
          hprofSize.set(file.length())
          hprofReady.countDown()
        }
      })
      .build()
    MonitorManager.addMonitorConfig(config)
    val receiver = object : OOMReportUploader {
      /** 保存成功的完整 JSON 供本次设备验收解析。 */
      override fun upload(file: File, content: String) {
        report.set(content)
        reportReady.countDown()
      }
    }
    val session = OOMMonitor.startOwnedLoop(receiver, 60_000L)
    var competingSessionRejected = false
    try {
      OOMMonitor.startOwnedLoop(receiver, 60_000L).close()
    } catch (expected: IllegalStateException) {
      competingSessionRejected = true
    }
    assertTrue("不能接管其他会话拥有的监控", competingSessionRejected)
    val foreground = instrumentation.startActivitySync(
      Intent(application, JavaLeakTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    try {
      instrumentation.waitForIdleSync()
      SystemClock.sleep(1_000L)
      instrumentation.runOnMainSync { ActivityLeakMaker().startLeak(foreground) }
      assertTrue("KOOM 未在限定时间内交付真实报告", reportReady.await(120, TimeUnit.SECONDS))
      assertTrue("KOOM 未回调本地 HPROF", hprofReady.await(10, TimeUnit.SECONDS))
      assertTrue("HPROF 为空", (hprofSize.get() ?: 0L) > 0L)
      val json = JSONObject(report.get())
      val runningInfo = json.getJSONObject("runningInfo")
      assertEquals("activity_retained", runningInfo.getString("dumpReason"))
      assertTrue("报告缺少堆内存信息", runningInfo.getString("jvmMax").toDouble() > 0.0)
      assertTrue("报告缺少设备内存信息", runningInfo.getString("deviceMemTotal").toDouble() > 0.0)
      val paths = json.getJSONArray("gcPaths")
      val activityPathFound = (0 until paths.length()).any { index ->
        val path = paths.getJSONObject(index)
        path.optString("leakReason") == "Activity Leak" &&
          path.optString("gcRoot").isNotBlank() &&
          path.getJSONArray("path").toString().contains("LeakedActivity")
      }
      assertTrue("报告没有泄漏 Activity 的 GC Root 引用链", activityPathFound)
      println("KOOM 验证：原因=activity_retained，HPROF 字节=${hprofSize.get()}，Activity 引用链存在")

      // 旧句柄重复关闭时不能停止新会话所拥有的监控。
      session.close()
      val successor = OOMMonitor.startOwnedLoop(receiver, 60_000L)
      try {
        session.close()
        var thirdSessionRejected = false
        try {
          OOMMonitor.startOwnedLoop(receiver, 60_000L).close()
        } catch (expected: IllegalStateException) {
          thirdSessionRejected = true
        }
        assertTrue("旧句柄错误停止了新会话", thirdSessionRejected)
      } finally {
        successor.close()
      }
    } finally {
      session.close()
      instrumentation.runOnMainSync { foreground.finish() }
    }
  }
}
