package com.kwai.koom.javaoom.monitor

import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 在同一把锁内竞争进程转储额度并冻结本次报告接收方。 */
internal class DumpRequestCoordinator {
  /** 保护接收方与转储额度。 */
  private val lock = Any()
  /** 本进程是否已经受理一次新的转储。 */
  private var hasDumped = false
  /** 新分析任务使用的当前接收方。 */
  private var currentBinding: Binding? = null

  /** 只在没有其他绑定时注册接收方，避免接管现有监控会话。 */
  fun bind(receiver: OOMReportUploader): Closeable = synchronized(lock) {
    check(currentBinding == null) { "report receiver is already owned by another session" }
    bindLocked(receiver)
  }

  /** 仅在没有其他接收方时建立独占绑定。 */
  fun bindIfAbsent(receiver: OOMReportUploader): Closeable? = synchronized(lock) {
    if (currentBinding != null) null else bindLocked(receiver)
  }

  /** 在持锁时建立绑定，关闭句柄只解除自身绑定。 */
  private fun bindLocked(receiver: OOMReportUploader): Closeable {
    val binding = Binding(receiver)
    currentBinding = binding
    return Closeable {
      synchronized(lock) {
        binding.active.set(false)
        if (currentBinding === binding) currentBinding = null
      }
    }
  }

  /** 检查条件并原子受理一次新转储，同时固定原因和接收方。 */
  fun accept(
    reason: String,
    enabled: Boolean,
    hasSpace: Boolean,
    fallback: OOMReportUploader?
  ): AcceptedRequest? = synchronized(lock) {
    if (!enabled || !hasSpace || hasDumped) return@synchronized null
    hasDumped = true
    AcceptedRequest(reason, snapshotLocked(fallback))
  }

  /** 恢复历史 HPROF 时只固定接收方，不占用新转储额度。 */
  fun snapshot(fallback: OOMReportUploader?): ReportDelivery = synchronized(lock) {
    snapshotLocked(fallback)
  }

  /** 查询进程额度是否已被消费。 */
  fun hasDumped(): Boolean = synchronized(lock) { hasDumped }

  /** 调用方持锁时冻结当前绑定或独立接入的默认回调。 */
  private fun snapshotLocked(fallback: OOMReportUploader?): ReportDelivery =
    ReportDelivery(lock, currentBinding, fallback)

  /** 一次转储的固定原因与报告交付目标。 */
  data class AcceptedRequest(val reason: String, val delivery: ReportDelivery)

  /** 保存某次绑定的有效状态。 */
  class Binding(val receiver: OOMReportUploader) {
    /** 关闭后，已经冻结此绑定的任务也不会再调用它。 */
    val active = AtomicBoolean(true)
  }

  /** 冻结的接收方；不会在结果返回时查询新的绑定。 */
  class ReportDelivery(
    private val lock: Any,
    private val binding: Binding?,
    private val fallback: OOMReportUploader?
  ) {
    /** 仅向本次有效绑定或原始默认回调交付报告。 */
    fun deliver(file: File, content: String) {
      if (binding != null) {
        // 关闭句柄须等待已开始的交付完成；关闭返回后不会再进入旧回调。
        synchronized(lock) {
          if (binding.active.get()) binding.receiver.upload(file, content)
        }
      } else {
        fallback?.upload(file, content)
      }
    }
  }
}
