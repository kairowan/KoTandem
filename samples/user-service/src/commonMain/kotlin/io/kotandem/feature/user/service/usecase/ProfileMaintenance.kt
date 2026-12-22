package io.kotandem.feature.user.service.usecase

import io.kotandem.contract.declarative.Scheduled

/**
 * Project Name: KoTandem
 * Class Name: ProfileMaintenance
 * Description: 演示由 @Scheduled 登记的无参数挂起维护服务方法，不依赖调度器或全局容器。
 */
interface ProfileMaintenance {
    /** 每天 UTC 03:00 重建资料索引；默认任务 ID 由服务全限定名与方法名组成。 */
    @Scheduled(cron = "0 0 3 * * *")
    suspend fun rebuildProfileIndex()

    /** 每天 UTC 04:00 核对热资料；演示 jobId 覆盖及超时、重试、退避上限与并发映射。 */
    @Scheduled(
        cron = "0 0 4 * * *",
        jobId = "user-profile.reconcile",
        maxConcurrency = 1,
        maxRetries = 2,
        timeoutMillis = 1_000L,
        retryDelayMillis = 1_500L,
        retryBackoffFactor = 2.0,
        maxRetryDelayMillis = 2_000L,
        jitterMillis = 0L,
    )
    suspend fun reconcileProfiles()
}
