package com.example.koompublication

import android.app.Application
import androidx.lifecycle.LifecycleEventObserver
import com.kwai.koom.base.MonitorConfig
import com.kwai.koom.base.loop.LoopMonitor
import com.kwai.koom.base.registerProcessLifecycleObserver
import com.kwai.koom.javaoom.monitor.ActivityLeakConfig
import com.kwai.koom.javaoom.monitor.OOMMonitor
import com.kwai.koom.javaoom.monitor.OOMMonitorConfig
import com.kwai.koom.javaoom.monitor.OOMReportUploader
import java.io.Closeable

/** 编译探针：验证基础父类、Builder 接口和 Lifecycle 公开类型可传递解析。 */
object JavaApiProbe {
    fun config(): MonitorConfig<OOMMonitor> = OOMMonitorConfig.Builder().build()
    fun builder(): MonitorConfig.Builder<OOMMonitorConfig> = OOMMonitorConfig.Builder()
    fun monitor(): LoopMonitor<OOMMonitorConfig> = OOMMonitor
    fun observer(): LifecycleEventObserver = OOMMonitor
    fun register(application: Application) {
        application.registerProcessLifecycleObserver(observer())
    }

    /** 验证独立消费者能够启用新的 Activity 检测配置。 */
    fun activityConfig(): OOMMonitorConfig = OOMMonitorConfig.Builder()
        .setActivityLeakConfig(ActivityLeakConfig(enabled = true))
        .build()

    /** 验证报告回调绑定和释放句柄通过发布坐标可见。 */
    fun bind(receiver: OOMReportUploader): Closeable = OOMMonitor.bindReportUploader(receiver)

    /** 验证独占监控会话及其释放句柄通过发布坐标可见。 */
    fun startSession(receiver: OOMReportUploader): Closeable = OOMMonitor.startOwnedLoop(receiver, 5_000L)
}
