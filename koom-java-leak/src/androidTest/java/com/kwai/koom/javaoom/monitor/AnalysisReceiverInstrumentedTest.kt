package com.kwai.koom.javaoom.monitor

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kwai.koom.javaoom.monitor.analysis.AnalysisReceiver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 验证独立分析进程失败时不会调用成功回调。 */
@RunWith(AndroidJUnit4::class)
class AnalysisReceiverInstrumentedTest {
  /** RESULT_CODE_FAIL 只进入失败分支。 */
  @Test fun failedAnalysisDoesNotDeliverSuccess() {
    val success = AtomicInteger()
    val failure = CountDownLatch(1)
    val receiver = AnalysisReceiver()
    receiver.setResultCallBack(object : AnalysisReceiver.ResultCallBack {
      /** 记录意外的成功回调。 */
      override fun onSuccess() { success.incrementAndGet() }
      /** 记录预期的失败回调。 */
      override fun onError() { failure.countDown() }
    })
    receiver.send(AnalysisReceiver.RESULT_CODE_FAIL, null)
    assertTrue(failure.await(5, TimeUnit.SECONDS))
    assertEquals(0, success.get())
  }
}
