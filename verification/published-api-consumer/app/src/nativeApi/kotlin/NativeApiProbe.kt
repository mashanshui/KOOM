package com.example.koompublication

import android.app.Application
import androidx.lifecycle.LifecycleEventObserver
import com.kwai.koom.base.MonitorConfig
import com.kwai.koom.base.loop.LoopMonitor
import com.kwai.koom.base.registerProcessLifecycleObserver
import com.kwai.koom.nativeoom.leakmonitor.LeakMonitor
import com.kwai.koom.nativeoom.leakmonitor.LeakMonitorConfig

/** 编译探针：不直接依赖基础模块，仍可访问 Native 监控公开父类和配置接口。 */
object NativeApiProbe {
    fun config(): MonitorConfig<LeakMonitor> = LeakMonitorConfig.Builder().build()
    fun builder(): MonitorConfig.Builder<LeakMonitorConfig> = LeakMonitorConfig.Builder()
    fun monitor(): LoopMonitor<LeakMonitorConfig> = LeakMonitor
    fun register(application: Application, observer: LifecycleEventObserver) {
        application.registerProcessLifecycleObserver(observer)
    }
}
