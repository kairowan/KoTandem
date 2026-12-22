package io.kotandem.feature.user.service.usecase

import io.kotandem.contract.authorization.RequireRole
import io.kotandem.contract.declarative.Audit
import io.kotandem.contract.declarative.CacheEvict
import io.kotandem.contract.declarative.Cacheable
import io.kotandem.contract.declarative.RateLimit
import io.kotandem.contract.declarative.RateLimitScope
import io.kotandem.data.annotation.Transactional
import io.kotandem.feature.user.contract.dto.UserDto

/**
 * Project Name: KoTandem
 * Class Name: ProfileQueries
 * Description: 演示声明式缓存、限流、审计与提交后失效的服务接口，不改变既有用户业务。
 */
interface ProfileQueries {
    /** 读取用户资料，命中缓存时仍受限流保护；缓存键按当前主体隔离。 */
    @Cacheable(name = "user-profile", key = "{id}", ttlSeconds = 60)
    @RateLimit(requests = 5, periodSeconds = 60, scope = RateLimitScope.USER)
    @Audit(action = "user.profile", resource = "user")
    suspend fun profile(id: String): UserDto

    /** 管理员在事务内改名，提交后才失效资料缓存，回滚时保留旧缓存。 */
    @RequireRole("admin")
    @Transactional
    @CacheEvict(name = "user-profile", key = "{id}")
    suspend fun rename(id: String, name: String): UserDto
}
