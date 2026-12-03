# Activity 泄漏检测接入

`koom-java-leak` 可以单独检测销毁后仍被强引用的 Activity，并复用 KOOM 的 HPROF 转储与 `:heap_analysis` 独立进程。原有内存压力检测仍然保留；Activity 检测默认关闭。

本次本地验收坐标为 `io.github.mashanshui:koom-java-leak:2.2.5-activity-local`，仅存在于当前机器的 Maven Local，不代表已发布到远程仓库。

## 初始化和结果接收

在应用的所有进程调用 `DefaultInitTask.init(application)`，使 `:heap_analysis` 进程也具备 KOOM 公共配置。在主进程注册以下配置并创建监控会话：

```kotlin
// 主进程：显式开启 Activity 检测；其他参数使用 KOOM 默认值。
val config = OOMMonitorConfig.Builder()
    .setActivityLeakConfig(ActivityLeakConfig(enabled = true))
    .build()
MonitorManager.addMonitorConfig(config)

// 会话先绑定成功回调，再启动本次拥有的 KOOM 监控。
val session = OOMMonitor.startOwnedLoop(object : OOMReportUploader {
    override fun upload(file: File, content: String) {
        // content 是完整 JSON；持久化成功后由接入方决定是否删除 file。
    }
}, 5_000L)

// 不再监控时关闭当前会话；关闭不会重置进程级转储额度。
session.close()
```

相关类型位于 `com.kwai.koom.javaoom.monitor`。`startOwnedLoop` 只在没有其他监控会话和报告绑定时取得所有权；重复接管会抛出异常。关闭句柄会解除本次绑定并停止本次启动的监控，在途任务不会改交给之后的接收方。回调位于分析结果处理线程，网络上传应由接入方自行调度。

默认首次检查延迟 2 秒、前台重检间隔 60 秒、后台间隔 20 分钟、最大重检 10 次；调试器连接时延期检查。独立 KOOM 用户可通过 `ActivityLeakConfig` 显式设置这些参数。两路检测及手动入口共享进程内一次新堆转储额度，并共同遵守 HPROF 分析总开关。

成功报告继续使用既有 JSON 结构。Activity 路径的 `runningInfo.dumpReason` 为 `activity_retained`，引用链位于 `gcPaths`；HPROF 留在本地，KOOM 不负责向 APM 服务上传。
