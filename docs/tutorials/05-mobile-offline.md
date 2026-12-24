# 教程 05：移动端离线优先、Room 批量队列与自动续期会话

移动网络天然不稳定：地铁断网、弱网抖动、应用被系统杀进程、用户切换账号都是常态。KoTandem 的 `kotandem-offline` 与 `kotandem-offline-room` 把离线缓存、有序幂等写队列、安全凭证与后台恢复做成了一套可复用的标准积木。

## 1. 离线优先读取：`OfflineRepository` 与 5 种缓存策略

在 KMP `client` 共享层里，用 `OfflineRepository` 包装你的网络调用：

```kotlin
val product = cache.read(
    account = currentAccount,
    key = "product:$id",
    policy = FetchPolicy.NETWORK_FIRST,
) {
    remoteProductApi.getProduct(id)
}
```

所有缓存都按 `account` 严格命名空间隔离，支持 5 种策略：

- `NETWORK_FIRST`：先查服务端，仅在网络故障/超时时回退未过期的本地缓存（401/403 鉴权错误绝不静默掩盖）。
- `CACHE_AND_NETWORK`：通过 `observe()` 先立刻渲染本地缓存，再并发拉取最新数据并去重发射。
- `CACHE_FIRST` / `CACHE_ONLY` / `NETWORK_ONLY`：满足秒开、纯离线预览与强一致刷新。

## 2. 离线写入、幂等去重与版本冲突：`OfflineWriteQueue`

用户断网时修改资料或提交表单，先把写意图按幂等键落盘，恢复联网后按入队顺序重放：

```kotlin
// 1. 断网时入队（相同 operation + idempotencyKey 自动去重）
queue.enqueue(
    account = account,
    operation = "v1.user.update.versioned",
    payload = "Han",
    idempotencyKey = RequestIds.next(),
    expectedVersion = currentRevision,
)

// 2. 联网后严格按顺序提交，遇到未成功项立即停止以保护依赖顺序
queue.flushInOrder(account) { mutation ->
    try {
        remoteUserApi.update(mutation.payload, mutation.idempotencyKey, mutation.expectedVersion!!)
        MutationResult.Applied
    } catch (error: RpcFailure) {
        when (error.error) {
            RpcError.CONFLICT -> MutationResult.Conflict
            RpcError.INVALID_REQUEST, RpcError.FORBIDDEN -> MutationResult.Rejected
            else -> MutationResult.Retryable
        }
    }
}
```

- **性能保障**：`LocalStore` 与 `RoomLocalStore` 已内置批量查询/写入/删除接口（`getAllStrings` / `putStrings` / `deleteAll`，超过 500 键自动分块避免 SQLite 绑定参数上限），`OfflineWriteQueue` 读取整个大队列只需 **1 次 SQL 查询**，无 N+1 开销。
- **冲突不静默覆盖**：多设备同时修改触发 `CONFLICT` 后，记录保留在队列中等待用户确认，选择 `reapply`（绑定最新版本号与新幂等键重放）或 `discard`。

## 3. Refresh Token 安全持久化与单飞自动刷新

短生命周期访问令牌（14 分钟）在移动端离线数小时后会过期。在 `RememberedAccess` 中开启 `allowRefresh = true`（`AndroidProfiles` 默认开启）：

```kotlin
val access = RememberedAccess(
    store = AndroidCredentialStore(context, "io.kotandem.app"),
    endpoint = endpoint,
    login = username,
    file = context.getDatabasePath("kotandem-profiles.db").absolutePath,
    allowRefresh = true,
)
```

- **密钥隔离**：刷新令牌只存入平台加密凭证库（Android Keystore / Apple Keychain / Linux Secret Service），绝不写入 Room 或明文 JSON。
- **单飞刷新合并（Single-Flight）**：同一时刻多个并发请求同时遇到过期或 `401 UNAUTHENTICATED`，只有一个协程真正调用 `v1.auth.refresh` 并轮换新 `(access, refresh)`，其余并发请求等待并直接复用新令牌，避免触发服务端重放检测。
- **断网保护**：刷新时遇到临时断网保留刷新令牌；只有服务端明确拒绝/撤销时才清理本地会话。

## 4. Android Room + WorkManager 崩溃恢复与前台礼让

在 Android 端使用 [AndroidProfiles](../../samples/android-client/src/main/kotlin/io/kotandem/app/android/repository/AndroidProfiles.kt) 与 [ProfileSyncWorker](../../samples/android-client/src/main/kotlin/io/kotandem/app/android/repository/ProfileSyncWorker.kt) 时，针对四大中断窗口做了完整防护：

```kotlin
// 1. 应用冷启动 / 回到前台时自动核对 Room 积压队列与 WorkManager 活动任务，补调崩溃窗口遗漏的任务
profiles.recoverBackgroundSync()

// 2. 写入 Room 并调度联网后台同步（若系统调度抛错，自动回滚任务描述，不遗留孤立状态）
profiles.enqueueAndSchedule("NewName")

// 3. 多账号退出 / 切换时彻底清理该账号的 Room 缓存、游标、队列与凭证（不影响其他账号）
profiles.clearLocalAccountData()
```

当用户停留在前台持续订阅（长期持有账号仓储锁）时，后台 Worker 等待短暂窗口后以 `foreground_active` 礼让退出而**不会消耗重试次数**，待前台释放后自动补调。

## 5. iOS SwiftUI 接入

通过 `./build.sh xcframework` 导出静态 `<App>Client.xcframework` 后，SwiftUI 侧直接以 `async/await` 调用同一个 KMP 共享客户端（完整接入步骤见生成工程中的 `ios/README.md`）。

---

← 上一章：[教程 04：实时订阅与多实例同步](04-realtime-sync.md) · **下一章**：[教程 06：可观测性、配置热重载与无 JVM 原生部署](06-production-ops.md) →
