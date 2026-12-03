package com.kwai.koom.javaoom.monitor

import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证双路转储竞争和分析结果的会话归属。 */
class DumpRequestCoordinatorTest {
  /** 两路同时请求时只有一个原因获准，且实际原因保持不变。 */
  @Test fun concurrentRequestsAcceptExactlyOneReason() {
    val coordinator = DumpRequestCoordinator()
    val ready = CountDownLatch(2)
    val start = CountDownLatch(1)
    val accepted = Collections.synchronizedList(mutableListOf<String>())
    val executor = Executors.newFixedThreadPool(2)
    try {
      listOf("oom", "activity_retained").forEach { reason ->
        executor.submit {
          ready.countDown()
          start.await()
          coordinator.accept(reason, true, true, null)?.let { accepted.add(it.reason) }
        }
      }
      assertTrue(ready.await(5, TimeUnit.SECONDS))
      start.countDown()
      executor.shutdown()
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
      assertEquals(1, accepted.size)
      assertTrue(accepted[0] == "oom" || accepted[0] == "activity_retained")
      assertTrue(coordinator.hasDumped())
    } finally {
      executor.shutdownNow()
    }
  }

  /** 禁用分析或磁盘不足时不消费进程额度。 */
  @Test fun rejectedConditionsDoNotConsumeQuota() {
    val coordinator = DumpRequestCoordinator()
    assertNull(coordinator.accept("oom", false, true, null))
    assertNull(coordinator.accept("oom", true, false, null))
    assertFalse(coordinator.hasDumped())
    assertNotNull(coordinator.accept("activity_retained", true, true, null))
  }

  /** 独占接入不会覆盖其他宿主已经注册的报告回调。 */
  @Test fun exclusiveBindingPreservesExistingReceiver() {
    val coordinator = DumpRequestCoordinator()
    val reports = mutableListOf<String>()
    val original = coordinator.bind(receiver(reports))
    assertNull(coordinator.bindIfAbsent(receiver(mutableListOf())))
    coordinator.snapshot(null).deliver(File("report.json"), "existing")
    assertEquals(listOf("existing"), reports)
    original.close()
    assertNotNull(coordinator.bindIfAbsent(receiver(mutableListOf())))
  }

  /** 独占会话启动后，普通绑定入口也不能替换当前接收方。 */
  @Test fun ordinaryBindingCannotReplaceOwnedReceiver() {
    /** 本次独立的绑定协调器。 */
    val coordinator = DumpRequestCoordinator()
    /** 原接收方与尝试接管的接收方分别记录结果。 */
    val ownedReports = mutableListOf<String>()
    val laterReports = mutableListOf<String>()
    /** 原宿主持有的独占句柄。 */
    val owned = coordinator.bindIfAbsent(receiver(ownedReports))!!
    try {
      /** 后续绑定必须被拒绝。 */
      val failure = runCatching { coordinator.bind(receiver(laterReports)) }.exceptionOrNull()
      assertTrue(failure is IllegalStateException)
      coordinator.accept("activity_retained", true, true, null)!!.delivery
        .deliver(File("report.json"), "owned")
      assertEquals(listOf("owned"), ownedReports)
      assertTrue(laterReports.isEmpty())
    } finally {
      owned.close()
    }
    /** 原会话关闭后，后续宿主可以正常取得绑定。 */
    val successor = coordinator.bind(receiver(laterReports))
    try {
      coordinator.snapshot(null).deliver(File("new.json"), "new")
      assertEquals(listOf("new"), laterReports)
    } finally {
      successor.close()
    }
  }

  /** 在途结果固定到原绑定，关闭旧句柄后不会交给新接收方。 */
  @Test fun inFlightResultNeverMovesToNewBinding() {
    val coordinator = DumpRequestCoordinator()
    val oldReports = mutableListOf<String>()
    val newReports = mutableListOf<String>()
    val old = coordinator.bind(receiver(oldReports))
    val oldRequest = coordinator.accept("activity_retained", true, true, null)!!
    old.close()
    coordinator.bind(receiver(newReports))
    oldRequest.delivery.deliver(File("old.json"), "old")
    assertTrue(oldReports.isEmpty())
    assertTrue(newReports.isEmpty())
    coordinator.snapshot(null).deliver(File("new.json"), "new")
    assertEquals(listOf("new"), newReports)
  }

  /** 关闭等待已开始的交付，关闭返回后旧结果不会再进入回调。 */
  @Test fun closeWaitsForInProgressDelivery() {
    val coordinator = DumpRequestCoordinator()
    val started = CountDownLatch(1)
    val finish = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val count = java.util.concurrent.atomic.AtomicInteger()
    val binding = coordinator.bind(object : OOMReportUploader {
      /** 阻塞本次交付以验证关闭顺序。 */
      override fun upload(file: File, content: String) {
        count.incrementAndGet()
        started.countDown()
        finish.await()
      }
    })
    val request = coordinator.accept("activity_retained", true, true, null)!!
    val executor = Executors.newFixedThreadPool(2)
    try {
      executor.submit { request.delivery.deliver(File("report.json"), "report") }
      assertTrue(started.await(5, TimeUnit.SECONDS))
      executor.submit { binding.close(); closed.countDown() }
      assertFalse(closed.await(100, TimeUnit.MILLISECONDS))
      finish.countDown()
      assertTrue(closed.await(5, TimeUnit.SECONDS))
      request.delivery.deliver(File("report.json"), "late")
      assertEquals(1, count.get())
    } finally {
      finish.countDown()
      executor.shutdownNow()
    }
  }

  /** 为测试创建记录报告内容的回调。 */
  private fun receiver(reports: MutableList<String>): OOMReportUploader = object : OOMReportUploader {
    /** 记录交付内容。 */
    override fun upload(file: File, content: String) { reports.add(content) }
  }
}
