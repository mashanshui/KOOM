package com.example.koompublication

import android.app.Application
import androidx.lifecycle.LifecycleEventObserver
import com.kwai.koom.base.MonitorConfig
import com.kwai.koom.base.loop.LoopMonitor
import com.kwai.koom.base.registerProcessLifecycleObserver
import com.kwai.performance.overhead.thread.monitor.ThreadMonitor
import com.kwai.performance.overhead.thread.monitor.ThreadMonitorConfig

/** 编译探针：不直接依赖基础模块，仍可访问 Thread 监控公开父类和配置接口。 */
object ThreadApiProbe {
    fun config(): MonitorConfig<ThreadMonitor> = ThreadMonitorConfig.Builder().build()
    fun builder(): MonitorConfig.Builder<ThreadMonitorConfig> = ThreadMonitorConfig.Builder()
    fun monitor(): LoopMonitor<ThreadMonitorConfig> = ThreadMonitor
    fun register(application: Application, observer: LifecycleEventObserver) {
        application.registerProcessLifecycleObserver(observer)
    }
}
