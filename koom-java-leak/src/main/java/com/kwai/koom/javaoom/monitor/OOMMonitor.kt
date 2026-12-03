/**
 * Copyright 2020 Kwai, Inc. All rights reserved.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * @author Rui Li <lirui05@kuaishou.com>
 */

package com.kwai.koom.javaoom.monitor

import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.kwai.koom.base.*
import com.kwai.koom.base.MonitorManager.getApplication
import com.kwai.koom.base.loop.LoopMonitor
import com.kwai.koom.fastdump.ForkJvmHeapDumper
import com.kwai.koom.javaoom.monitor.OOMFileManager.hprofAnalysisDir
import com.kwai.koom.javaoom.monitor.OOMFileManager.manualDumpDir
import com.kwai.koom.javaoom.monitor.analysis.AnalysisExtraData
import com.kwai.koom.javaoom.monitor.analysis.AnalysisReceiver
import com.kwai.koom.javaoom.monitor.analysis.HeapAnalysisService
import com.kwai.koom.javaoom.monitor.tracker.*
import com.kwai.koom.javaoom.monitor.tracker.model.SystemInfo
import java.io.Closeable
import java.io.File
import java.util.*

object OOMMonitor : LoopMonitor<OOMMonitorConfig>(), LifecycleEventObserver {
  private const val TAG = "OOMMonitor"

  private val mOOMTrackers = mutableListOf(
    HeapOOMTracker(), ThreadOOMTracker(), FdOOMTracker(),
    PhysicalMemoryOOMTracker(), FastHugeMemoryOOMTracker()
  )
  /** 竞争进程转储额度并固定分析任务的报告接收方。 */
  private val mDumpCoordinator = DumpRequestCoordinator()

  private var mMonitorInitTime = 0L

  private var mForegroundPendingRunnables = mutableListOf<Runnable>()

  /** 保护后台追加与前台取出待分析任务。 */
  private val mPendingAnalysisLock = Any()

  /** 本次宿主是否仍要求监控运行。 */
  @Volatile
  private var mMonitorRequested = false

  /** 本次监控拥有的 Activity 弱引用检测器。 */
  private var mActivityLeakWatcher: ActivityLeakWatcher? = null

  /** 每次新启动递增，防止旧句柄停止后续宿主启动的监控。 */
  private var mStartGeneration = 0L

  @Volatile
  private var mIsLoopStarted = false

  @Volatile
  private var mIsLoopPendingStart = false

  @Volatile
  private var mHasProcessOldHprof = false // Only trigger one time in process running lifecycle.

  override fun init(commonConfig: CommonConfig, monitorConfig: OOMMonitorConfig) {
    super.init(commonConfig, monitorConfig)

    mMonitorInitTime = SystemClock.elapsedRealtime()

    OOMPreferenceManager.init(commonConfig.sharedPreferencesInvoker)
    OOMFileManager.init(commonConfig.rootFileInvoker)

    for (oomTracker in mOOMTrackers) {
      oomTracker.init(commonConfig, monitorConfig)
    }

    getApplication().registerProcessLifecycleObserver(this)
  }

  /** 启动宿主请求的监控，Activity 检测与 OOM 循环分别管理。 */
  @Synchronized
  override fun startLoop(clearQueue: Boolean, postAtFront: Boolean, delayMillis: Long) {
    throwIfNotInitialized { return }

    if (!isMainProcess()) {
      return
    }

    if (!sdkVersionMatch()) {
      MonitorLog.i(TAG, "monitor not started because the SDK version is unsupported")
      return
    }

    if (mMonitorRequested) return
    mMonitorRequested = true
    try {
      if (monitorConfig.activityLeakConfig.enabled) {
        mActivityLeakWatcher = ActivityLeakWatcher(
          getApplication(), monitorConfig.activityLeakConfig,
          onLeakDetected = { requestDump(ACTIVITY_RETAINED_REASON) }
        )
      }
      startOomLoop(clearQueue, postAtFront, delayMillis)
      mStartGeneration++
      MonitorLog.i(TAG, "monitor started activity=${monitorConfig.activityLeakConfig.enabled}")
    } catch (throwable: Throwable) {
      mMonitorRequested = false
      mActivityLeakWatcher?.close()
      mActivityLeakWatcher = null
      throw throwable
    }
  }

  /** 宿主显式停止时同时释放本次 Activity 检测，不重置进程转储额度。 */
  @Synchronized
  override fun stopLoop() {
    throwIfNotInitialized { return }

    if (!isMainProcess()) {
      return
    }

    mMonitorRequested = false
    mIsLoopPendingStart = false
    pauseOomLoop()
    mActivityLeakWatcher?.close()
    mActivityLeakWatcher = null
    MonitorLog.i(TAG, "monitor stopped")
  }

  /** 只启动 OOM 采样，供前台恢复使用。 */
  private fun startOomLoop(clearQueue: Boolean, postAtFront: Boolean, delayMillis: Long) {
    if (mIsLoopStarted) return
    mIsLoopStarted = true
    super.startLoop(clearQueue, postAtFront, delayMillis)
    getLoopHandler().postDelayed({
      if (mMonitorRequested) async { processOldHprofFile() }
    }, delayMillis)
  }

  /** 只暂停 OOM 采样，不能关闭后台仍需运行的 Activity 检测。 */
  private fun pauseOomLoop() {
    super.stopLoop()
    mIsLoopStarted = false
  }

  /** 独占绑定成功报告接收方，不能覆盖已有会话。 */
  fun bindReportUploader(receiver: OOMReportUploader): Closeable = mDumpCoordinator.bind(receiver)

  /** 绑定回调并启动本次监控；句柄关闭时只停止本次拥有的监控。 */
  @Synchronized
  fun startOwnedLoop(receiver: OOMReportUploader, delayMillis: Long): Closeable {
    check(isInitialized && isMainProcess()) { "monitor is not initialized in the main process" }
    check(sdkVersionMatch()) { "monitor is not supported on this SDK version" }
    check(!mMonitorRequested) { "monitor is already owned by another session" }
    check(monitorConfig.activityLeakConfig.enabled) { "activity leak detection is not enabled" }
    val binding = checkNotNull(mDumpCoordinator.bindIfAbsent(receiver)) {
      "report receiver is already owned by another session"
    }
    try {
      startLoop(true, false, delayMillis)
    } catch (throwable: Throwable) {
      binding.close()
      throw throwable
    }
    val generation = mStartGeneration
    return Closeable {
      binding.close()
      synchronized(this) {
        if (mMonitorRequested && mStartGeneration == generation) stopLoop()
      }
    }
  }

  override fun call(): LoopState {
    if (!sdkVersionMatch()) {
      return LoopState.Terminate
    }

    if (mDumpCoordinator.hasDumped()) {
      return LoopState.Terminate
    }

    return trackOOM()
  }

  override fun getLoopInterval() = monitorConfig.loopInterval

  private fun isExceedAnalysisTimes(): Boolean {
    MonitorLog.i(
      TAG,
      "OOMPreferenceManager.getAnalysisTimes:${OOMPreferenceManager.getAnalysisTimes()}"
    )

    if (MonitorBuildConfig.DEBUG) {
      return false
    }

    return (OOMPreferenceManager.getAnalysisTimes() > monitorConfig.analysisMaxTimesPerVersion)
      .also { if (it) MonitorLog.e(TAG, "current version is out of max analysis times!") }
  }

  private fun isExceedAnalysisPeriod(): Boolean {
    MonitorLog.i(
      TAG,
      "OOMPreferenceManager.getFirstAnalysisTime():" + OOMPreferenceManager.getFirstLaunchTime()
    )

    if (MonitorBuildConfig.DEBUG) {
      return false
    }

    val analysisPeriod = System.currentTimeMillis() - OOMPreferenceManager.getFirstLaunchTime()

    return (analysisPeriod > monitorConfig.analysisPeriodPerVersion)
      .also { if (it) MonitorLog.e(TAG, "current version is out of max analysis period!") }
  }

  private fun trackOOM(): LoopState {
    val trackReasons = synchronized(SystemInfo) {
      SystemInfo.refresh()
      mutableListOf<String>().also { reasons ->
        for (oomTracker in mOOMTrackers) {
          if (oomTracker.track()) reasons.add(oomTracker.reason())
        }
      }
    }

    if (trackReasons.isNotEmpty() && monitorConfig.enableHprofDumpAnalysis) {
      if (isExceedAnalysisPeriod() || isExceedAnalysisTimes()) {
        MonitorLog.e(TAG, "Triggered, but exceed analysis times or period!")
      } else {
        // 进入异步任务前固定本次原因，避免被其他采样覆盖。
        val reason = trackReasons.joinToString()
        async { requestDump(reason) }
      }

      return LoopState.Terminate
    }

    return LoopState.Continue
  }

  private fun processOldHprofFile() {
    MonitorLog.i(TAG, "processHprofFile")
    if (mHasProcessOldHprof) {
      return
    }
    mHasProcessOldHprof = true;
    reAnalysisHprof()
    manualDumpHprof()
  }

  private fun reAnalysisHprof() {
    for (file in hprofAnalysisDir.listFiles().orEmpty()) {
      if (!file.exists()) continue

      if (!file.name.startsWith(MonitorBuildConfig.VERSION_NAME)) {
        MonitorLog.i(TAG, "delete other version files ${file.name}")
        file.delete()
        continue
      }

      if (file.canonicalPath.endsWith(".hprof")) {
        val jsonFile = File(file.canonicalPath.replace(".hprof", ".json"))
        if (!jsonFile.exists()) {
          MonitorLog.i(TAG, "create json file and then start service")
          jsonFile.createNewFile()
          startAnalysisService(file, jsonFile, "reanalysis", mDumpCoordinator.snapshot(monitorConfig.reportUploader))
        } else {
          MonitorLog.i(
            TAG,
            if (jsonFile.length() == 0L) "last analysis isn't succeed, delete file"
            else "delete old files", true
          )
          jsonFile.delete()
          file.delete()
        }
      }
    }
  }

  private fun manualDumpHprof() {
    for (hprofFile in manualDumpDir.listFiles().orEmpty()) {
      MonitorLog.i(TAG, "manualDumpHprof upload:${hprofFile.absolutePath}")
      monitorConfig.hprofUploader?.upload(hprofFile, OOMHprofUploader.HprofType.STRIPPED)
    }
  }

  private fun startAnalysisService(
    hprofFile: File,
    jsonFile: File,
    reason: String,
    delivery: DumpRequestCoordinator.ReportDelivery
  ) {
    if (hprofFile.length() == 0L) {
      hprofFile.delete()
      MonitorLog.i(TAG, "hprof file size 0", true)
      return
    }

    synchronized(mPendingAnalysisLock) {
      if (!getApplication().isForeground) {
        MonitorLog.i(TAG, "analysis deferred until foreground")
        mForegroundPendingRunnables.add(Runnable {
          startAnalysisService(hprofFile, jsonFile, reason, delivery)
        })
        return
      }
    }

    OOMPreferenceManager.increaseAnalysisTimes()

    val extraData = AnalysisExtraData().apply {
      this.reason = reason
      this.currentPage = getApplication().currentActivity?.localClassName.orEmpty()
      this.usageSeconds = "${(SystemClock.elapsedRealtime() - mMonitorInitTime) / 1000}"
    }

    HeapAnalysisService.startAnalysisService(
      getApplication(),
      hprofFile.canonicalPath,
      jsonFile.canonicalPath,
      extraData,
      object : AnalysisReceiver.ResultCallBack {
        override fun onError() {
          MonitorLog.e(TAG, "heap analysis error, do file delete", true)

          hprofFile.delete()
          jsonFile.delete()
        }

        override fun onSuccess() {
          MonitorLog.i(TAG, "heap analysis success, do upload", true)

          val content = jsonFile.readText()

          MonitorLogger.addExceptionEvent(content, Logger.ExceptionType.OOM_STACKS)

          delivery.deliver(jsonFile, content)
          monitorConfig.hprofUploader?.upload(hprofFile, OOMHprofUploader.HprofType.ORIGIN)
        }
      })
  }

  /** 供独立 KOOM 宿主手动申请转储，仍遵守全局开关和进程额度。 */
  fun dumpAndAnalysis() {
    requestDump("")
  }

  /** 统一受理 OOM、Activity 与手动路径，并携带获准时的原因和接收方。 */
  private fun requestDump(reason: String) {
    MonitorLog.i(TAG, "dump requested reason=$reason")
    runCatching {
      if (!sdkVersionMatch()) {
        MonitorLog.i(TAG, "dump skipped because the SDK version is unsupported")
        return@runCatching
      }
      if (!monitorConfig.enableHprofDumpAnalysis) {
        MonitorLog.i(TAG, "dump skipped because analysis is disabled")
        return@runCatching
      }
      val hasSpace = OOMFileManager.isSpaceEnough()
      if (!hasSpace) {
        MonitorLog.e(TAG, "available space not enough", true)
        return@runCatching
      }
      val request = mDumpCoordinator.accept(reason, true, hasSpace, monitorConfig.reportUploader)
      if (request == null) {
        MonitorLog.i(TAG, "dump skipped because process quota is consumed")
        return@runCatching
      }

      if (reason == ACTIVITY_RETAINED_REASON) {
        // Activity 可能早于第一次 OOM 采样触发，需要先准备报告中的运行时数据。
        synchronized(SystemInfo) { SystemInfo.refresh() }
      }

      val date = Date()

      val jsonFile = OOMFileManager.createJsonAnalysisFile(date)
      val hprofFile = OOMFileManager.createHprofAnalysisFile(date).apply {
        createNewFile()
        setWritable(true)
        setReadable(true)
      }

      MonitorLog.i(TAG, "hprof analysis dir:$hprofAnalysisDir")

      ForkJvmHeapDumper.getInstance().run {
        dump(hprofFile.absolutePath)
      }

      MonitorLog.i(TAG, "end hprof dump", true)
      Thread.sleep(1000) // make sure file synced to disk.
      MonitorLog.i(TAG, "start hprof analysis")

      startAnalysisService(hprofFile, jsonFile, request.reason, request.delivery)
    }.onFailure {
      it.printStackTrace()

      MonitorLog.i(TAG, "onJvmThreshold Exception " + it.message, true)
    }
  }

  /** 根据进程前后台状态暂停或恢复 OOM 采样，不影响 Activity 检测。 */
  @Synchronized
  override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
    when (event) {
      Lifecycle.Event.ON_START -> {
        if (mMonitorRequested && !mDumpCoordinator.hasDumped() && mIsLoopPendingStart) {
          MonitorLog.i(TAG, "foreground")
          startOomLoop(true, false, 0L)
          mIsLoopPendingStart = false
        }

        val pending = synchronized(mPendingAnalysisLock) {
          mForegroundPendingRunnables.toList().also { mForegroundPendingRunnables.clear() }
        }
        pending.forEach { it.run() }
      }
      Lifecycle.Event.ON_STOP -> {
        mIsLoopPendingStart = mMonitorRequested && mIsLoopStarted
        MonitorLog.i(TAG, "background")
        pauseOomLoop()
      }
      else -> Unit
    }
  }

  /** Activity 触发的报告原因。 */
  private const val ACTIVITY_RETAINED_REASON = "activity_retained"
}
