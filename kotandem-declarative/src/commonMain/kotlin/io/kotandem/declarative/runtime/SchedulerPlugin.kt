package io.kotandem.declarative.runtime

import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Resource
import io.kotandem.core.lifecycle.Services
import io.kotandem.scheduler.job.JobLock
import io.kotandem.scheduler.job.JobReporter
import io.kotandem.scheduler.job.JobScheduler
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.createApplicationPlugin

/**
 * Project Name: KoTandem
 * Class Name: SchedulerPluginConfig
 * Description: 定时任务调度插件的可定制配置项，控制并发、优雅排空超时、租约与任务注册回调。
 */
class SchedulerPluginConfig {
    /** 全局同时运行的最大任务数。 */
    var maxConcurrency: Int = 2

    /** 应用退出时等待在途任务优雅收尾的超时毫秒数；0 表示立即取消。 */
    var drainTimeoutMillis: Long = 5_000L

    /** 可选分布式/进程内互斥租约实现。 */
    var jobLock: JobLock? = null

    /** 任务租约持有时长（毫秒）。 */
    var jobLockLeaseMillis: Long = 60_000L

    /** 可选任务执行上报器。 */
    var reporter: JobReporter? = null

    internal val registrations = mutableListOf<suspend JobScheduler.(Services) -> Unit>()

    /** 登记需要在全部模块装配完成后启动的定时任务（例如生成的 `registerScheduledJobs`）。 */
    fun jobs(register: suspend JobScheduler.(Services) -> Unit) {
        registrations.add(register)
    }
}

/** [JobScheduler] 在 DI 容器中的稳定键。 */
val JobSchedulerKey: ModuleKey<JobScheduler> = ModuleKey("kotandem.scheduler")

/**
 * 官方调度器插件：在应用协程作用域内托管 [JobScheduler]，按序启动通过 `jobs { ... }` 登记的定时任务，
 * 并在服务关闭时自动执行带超时的优雅排空。
 */
val SchedulerPlugin: ApplicationPlugin<SchedulerPluginConfig> = createApplicationPlugin(
    id = "kotandem.scheduler",
    createConfig = ::SchedulerPluginConfig,
) {
    validate { _, cfg ->
        if (cfg.maxConcurrency < 1) throw InvalidSetting("SCHEDULER_MAX_CONCURRENCY")
        if (cfg.drainTimeoutMillis < 0) throw InvalidSetting("SCHEDULER_DRAIN_TIMEOUT_MS")
        if (cfg.jobLockLeaseMillis <= 0) throw InvalidSetting("SCHEDULER_LOCK_LEASE_MS")
    }
    val capturedCfg = config
    val appScope = scope
    modules {
        provide(JobSchedulerKey, close = { scheduler -> scheduler.close(capturedCfg.drainTimeoutMillis) }) {
            JobScheduler(
                parent = appScope,
                maxConcurrency = capturedCfg.maxConcurrency,
                reporter = capturedCfg.reporter,
                jobLock = capturedCfg.jobLock,
                jobLockLeaseMillis = capturedCfg.jobLockLeaseMillis,
            )
        }
    }
    if (capturedCfg.registrations.isNotEmpty()) {
        val pending = capturedCfg.registrations.toList()
        val jobsResourceKey = ModuleKey<Resource>("kotandem.scheduler.jobs")
        resources { services ->
            register(jobsResourceKey) {
                val scheduler = services[JobSchedulerKey]
                object : Resource {
                    override suspend fun start() {
                        for (register in pending) scheduler.register(services)
                    }

                    override suspend fun close() = Unit
                }
            }
        }
    }
}
