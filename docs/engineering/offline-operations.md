# 离线业务与运维

[路线图](roadmap-status.md) · [账号与桌面客户端](../guide/reference.md#离线资料与写队列) · [Android 示例](../../samples/android-client)

## 1. 写队列与重放窗口

每个账号默认最多 1024 项，载荷合计上限 8 MiB，按 UTF-8 字节数计算。先按操作和幂等键去重。容量不足时拒绝新写入，CLI 返回 `queue_full`。已确认项移出队列，未知结果保留，禁止通过清空文件来恢复容量。

资料改名在首次发送前记录 `firstAttemptAt`。离线排队时间不占用重放窗口。已有尝试的旧记录缺少时间戳时沿用创建时间。若重试时距首次尝试已满 24 小时，或时钟退到首次尝试之前，队首进入冲突。该窗口需与服务端幂等保留期一起维护。内存服务重启后不保留去重记录。

## 2. 多设备修改

`v1.user.snapshot` 同时返回资料和版本，`v1.user.update.versioned` 在写事务内检查预期版本。原 `v1.user.update` 兼容旧调用。升级客户端前先升级服务端。先执行 `get` 获取版本，未拿到版本的旧队列也必须人工核对。CLI 的 `status` 只列本地 ID、状态和尝试次数。

```sh
"$client" --offline "$state" 8080 status
"$client" --offline "$state" 8080 latest
# 核对服务器最新内容后，若仍需提交冲突项，填入刚才核对过的版本
"$client" --offline "$state" 8080 reapply "$id@$revision"
"$client" --offline "$state" 8080 sync
```

`reapply` 仅接受冲突的队首，用新幂等键重新提交。若其他设备又修改了资料，再次进入冲突。确定放弃冲突或已拒绝的队首才执行 `discard "$id"`。后继操作依赖前一版本，需要重新确认。示例没有自动合并字段。

## 3. Android Room 和桌面存储

Android 使用 [RoomLocalStore](../../kotandem-offline-room/src/main/kotlin/io/kotandem/offline/room/store/RoomLocalStore.kt)，最低 API 23。通过 `-PkoAndroid=true -PkoTarget=jvm` 加载两个可选 Android 库，适配器编译使用 API 36，业务示例使用 API 37。普通 JVM、Native 构建无需 Android SDK。

已有 Room 数据库可将 `RoomEntry` 加入实体列表，增加 `abstract fun offlineDao(): OfflineDao`，按宿主的数据库版本编写迁移，传入 `RoomLocalStore(db, db.offlineDao())`。DAO 必须来自同一数据库。独立示例使用 `OfflineRoomDatabase`，版本 1 的结构在 [schemas](../../kotandem-offline-room/schemas)。升级时保留未提交记录，禁止破坏性重建。

以下片段在挂起函数中演示一次登录后的操作，需要导入 `kotlinx.coroutines.flow.first`。宿主持有 [AndroidProfiles](../../samples/android-client/src/main/kotlin/io/kotandem/app/android/repository/AndroidProfiles.kt)，已登录时跳过登录步骤。先注册账号，远端使用 HTTPS。

```kotlin
AndroidProfiles(context, endpoint, login).use { client ->
    client.access.login(password)
    client.withProfiles { profiles, sync ->
        profiles.get()
        profiles.enqueue("Han")
        sync.drain()
        val confirmed = profiles.watch().first()
        check(confirmed.username == "Han")
    }
    client.access.logout()
}
```

缓存和游标共享同一个 `TransactionalLocalStore` 实例时，每条订阅变更在一个事务中提交。游标写入失败会回滚对应缓存。桌面以 `.sqlite` 结尾的路径也支持事务。其余路径沿用 JSON，写入中断时通过版本比对恢复。CLI 用相邻锁文件保护单个路径，长时间运行的 `watch` 也持有锁。普通资料和队列未加密，使用应用私有目录和单个写入者。切换存储格式或服务部署时使用独立文件，先处理旧队列。

## 4. 前台同步

调用一次 `drain()` 处理积压，或让一个前台任务收集 `sync.run(enabled)`。宿主把前台状态和网络状态合成 `Flow<Boolean>`。关闭开关会取消在途等待，队列保留原键。每 5 秒检查积压，短暂传输错误使用带随机抖动的指数退避，延迟上限从 1 秒增加到 60 秒。CLI 的 `sync` 最多等待 120 秒，`flush` 遇错直接返回。

`state` 公开阶段、剩余数量、最近成功时间和错误编码。认证失败需重新登录，阻塞时先处理队首，再重新启动同步。取消任务并等待退出后才能关闭数据库。需要持续订阅时由前台持有连接。

### Android 后台提交

[AndroidProfiles](../../samples/android-client/src/main/kotlin/io/kotandem/app/android/repository/AndroidProfiles.kt) 可显式提交一次 [WorkManager 任务](../../samples/android-client/src/main/kotlin/io/kotandem/app/android/repository/ProfileSyncWorker.kt)。依赖只放在 Android 业务示例，Room 适配库不启动任务。已登录并用 `get()` 或订阅保存过版本后，可以在断网时排队。

```kotlin
val workId = AndroidProfiles(context, endpoint, login).use { client ->
    client.enqueueAndSchedule("Han")
}
```

应用启动或回到前台时，宿主可为已启用后台提交的账号执行以下检查。先完成恢复检查，再启动长期订阅。

```kotlin
val activeWorkId = AndroidProfiles(context, endpoint, login).use { client ->
    client.recoverBackgroundSync()
}
```

- Room 与 WorkManager 分开提交。若已入队但调度失败，调用 `recoverBackgroundSync()`，避免再次入队。调度异常时会尝试还原原来的任务描述。进程在两次提交之间退出时，恢复检查会为状态为 `PENDING` 或 `RETRY` 的队首补调，或返回同一会话已有的活动任务 ID。未登录、队列为空或队首阻塞时返回 `null`。
- 显式调用 `scheduleBackgroundSync()` 会替换同一服务和登录名的旧任务。Worker 自己打开 Room 并核对会话，调用方可以关闭示例实例。系统任务只接收作用域摘要，任务描述由 Keystore 保护，WorkManager 不接收密码、令牌或待提交的资料。
- HTTPS 远端要求联网。本机回环允许通过 adb reverse 访问。前台和后台在同一进程内按账号串行使用仓储。后台等待 5 秒仍未取得使用权时保留原任务，由系统退避重试，不计入传输失败次数。在 `withProfiles` 内等待同一账号的后台任务会阻止它取得使用权。
- 每轮提交最多 90 秒，暂时故障触发指数退避，初始间隔 10 秒，每个任务首次执行后最多再尝试 5 次传输。实际执行时机由系统决定。可用 `WorkManager.getInstance(context).getWorkInfoByIdFlow(workId)` 观察任务。

| 失败时的 `outputData.getString("reason")` | 宿主处理 |
|---|---|
| `auth_required` | 重新登录后检查积压 |
| `stale_task` | 任务或会话已更换，检查当前会话 |
| `blocked` | 先处理冲突或拒绝的队首 |
| `retry_exhausted` | 排除网络或服务故障后再调度 |
| `local_error`、`invalid_task` | 检查本地存储或任务输入 |

## 5. 凭证与退出

Android 示例通过 Keystore 保护密钥，加密保存访问令牌和刷新令牌，凭证密文与 Room 分开存放。macOS 和 iOS 使用 Keychain，Linux 桌面使用 libsecret 和用户会话的 Secret Service。平台不可用时拒绝保存。CLI 默认仅保存 14 分钟的访问凭证。密码不落盘。

- Android 开启 `RememberedAccess(allowRefresh = true)`。访问令牌满 14 分钟后，读取本地缓存和排队仍可离线进行。发起网络请求时才续期，刷新期限从初次登录起算 167 小时。并发刷新合并为一次，轮换不改变会话标识。
- 服务端拒绝访问令牌时，资料快照和携带原幂等键的版本写入可在续期后重试一次。不会重新执行整个业务回调，也不会重新收集订阅。
- 发送刷新请求前持久化轮换标记。连接建立超时可保留旧令牌。若响应丢失、刷新被取消或进程在轮换中退出，旧刷新令牌可能已被消费，禁止重放。重新登录后可恢复原队列。
- 切换账号前先停止前台收集，调用 `cancelBackgroundSync()`，再联网调用 `access.logout()` 或离线调用 `access.forget()`，两者都保留队列。只有确认放弃未提交资料时才在有效登录期间调用 `clearLocalAccountData()`。此方法取消后台任务，在 Room 事务中删除本账号缓存、游标和队列，随后移除本地凭证，不撤销服务端会话。未登录时无法定位用户，返回 `false`，保留 Room 数据。

## 6. 回归与长稳

[CI](../../.github/workflows/ci.yml) 配置了 Linux、macOS 的三库回归、故障测试、Android 模拟器、Collector 和定时 PostgreSQL 负载。每周一小时的检查与 24 小时验收分开。HTTP 长稳报告不包含 WebSocket 订阅和消息积压。下面的命令适用于 macOS ARM64，使用临时数据库。Android 测试需先启动专用模拟器，设置其序列号并将 adb 加入 PATH。

```sh
./build.sh smoke
./build.sh sync
./build.sh postgres
./build.sh redis
python3 tools/test_backend_databases.py macosArm64
python3 tools/test_backend_databases.py macosArm64 --mysql-home "$MYSQL_HOME"
./gradlew -PkoTarget=jvm -PkoAndroid=true :kotandem-offline-room:assembleDebugAndroidTest :android-client:assembleDebugAndroidTest
adb -s "$ANDROID_SERIAL" install -r kotandem-offline-room/build/outputs/apk/androidTest/debug/kotandem-offline-room-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w io.kotandem.offline.room.test/androidx.test.runner.AndroidJUnitRunner
python3 tools/test_android_profiles.py macosArm64 "$ANDROID_SERIAL"
python3 tools/test_soak.py macosArm64 --storage postgres --hours 24 --workers 2 --pause 2 --sample-interval 30
```

2026-12-24 完成的这组低负载测试耗时 86,402.259 秒，读写各 85,184 次，全部成功，就绪检查零失败。P50、P95、P99 分别为 11.501、19.318 和 21.886 毫秒。2,875 次进程采样中，RSS 峰值为 31,232 KiB，文件描述符最多 23 个，TCP 连接最多 3 个。报告对应启动时的调试构建，后续改动和生产负载需另测。

[Android 联调脚本](../../tools/test_android_profiles.py)分别验证两种中断。第一种只写入 Room，尚未调度。第二种用队首原键向真实后端提交，模拟本地未记录确认。每组测试都在临时 PostgreSQL 中使访问令牌过期，再启动新进程恢复任务。两组最终各有一次令牌轮换和一条改名记录。双会话用例验证冲突必须确认新版本后再提交。

以下两个选项可以单独使用。只选择专用模拟器，脚本拒绝真机序列号和重复的模拟器编号。示例中的 `ANDROID_PEER` 是第二台已启动模拟器的序列号。

```sh
python3 tools/test_android_profiles.py macosArm64 "$ANDROID_SERIAL" --idle --peer "$ANDROID_PEER"
```

- `--idle` 在主模拟器上短暂改变测试端口转发，让真实请求失败并进入 WorkManager 退避。随后强制进入深度 Doze，在恢复后端连接后等待 12 秒，核对仍未提交。脚本强制停止测试应用，解除强制空闲并重新启动应用。测试按原任务 ID 等待成功，不调用补调接口，再核对服务端只有一次改名。开始前模拟器须处于 `ACTIVE`，支持 `dumpsys deviceidle`。脚本在退出路径解除强制空闲。如果宿主进程被强杀，使用 `adb -s "$ANDROID_SERIAL" shell dumpsys deviceidle unforce` 恢复。
- `--peer` 使用两套独立的 Room、Keystore 和登录会话。临时测试密码通过应用私有命名管道传递，需要支持 `run-as` 的调试测试包。第一台保存游标并排队，第二台连续改名两次。第一台进程重启后须依次补读两个版本，旧版本写入进入冲突，确认最新版本后再提交。第二台重新订阅并核对缓存，脚本检查 PostgreSQL 中三条更新的顺序与数量。

两项均在 Android API 35 模拟器上运行。强制停止应用后由测试重新启动，不覆盖低内存回收、设备重启、厂商省电策略或长时间丢包。

专用 Android 真机需通过 USB 连接并授权 ADB，使用 `python3 tools/test_android_profiles.py macosArm64 "$ANDROID_SERIAL" --physical --idle`。只允许单台设备，检测到已有同名测试包会停止。脚本会安装调试测试包、临时改变端口转发、强制进入并解除 Doze，结束后保留测试包。强制停止进程无法证明系统在低内存或厂商省电策略下的行为，仍需单独验收。

### 浏览器离线测试

安装 Chrome 后运行以下命令。若 Chrome 未安装在默认位置，将 `CHROME_BIN` 指向浏览器可执行文件。Gradle 使用 Yarn 锁文件安装测试依赖并通过 Karma 启动 Chrome Headless。

```sh
./gradlew -PkoTarget=js :kotandem-offline:jsBrowserTest :user-client:jsBrowserTest
```

在 `jsMain` 通过 [BrowserLocalStore](../../kotandem-offline/src/jsMain/kotlin/io/kotandem/offline/store/BrowserLocalStore.kt) 接入同源持久化。为应用选一个稳定的文档名，业务仓储继续按端点、认证方式和用户隔离。

```kotlin
val store = BrowserLocalStore("profiles-v1")
val profiles = client.offlineProfiles(store, endpoint, accounts = true, subject = userId)
```

使用 HTTPS 或本机回环地址，浏览器需支持 Web Locks 和 localStorage。每次事务持锁读取最新文档，一次替换缓存与游标。仅用于小型明文数据，避免存入令牌、密码和敏感资料。存储被禁用、配额耗尽或文档损坏会报错。清除站点数据会丢失尚未提交的队列。一个账号只运行一个同步器，文档锁不覆盖网络请求。JS 本机文件读写仍明确失败。

Chrome 测试覆盖同源 iframe 重载、重建仓储后恢复缓存、原幂等键、游标和账号隔离，以及并发写入、取消和失败回滚。未覆盖浏览器主动清除存储或多标签页同时提交。

### 发布构建与订阅重连

[订阅负载脚本](../../tools/test_subscription_soak.py)在临时 PostgreSQL 上用实际 RPC 写入。收到事件后先断开连接，保留最后一次已提交的游标。离线期间继续写入，再重连逐条核对版本和内容，延迟确认。报告中的差值是该订阅已写入版本减客户端已应用版本，无法表示服务端全部订阅的积压。

```sh
./gradlew -PkoTarget=macosArm64 :backend:linkReleaseExecutableMacosArm64
python3 tools/test_soak.py macosArm64 --variant release --storage postgres --hours 0.1 --workers 4 --pause 0.1 --sample-interval 5
python3 tools/test_subscription_soak.py macosArm64 --seconds 360 --batch 5 --pause 0.5 --ack-delay 0.08
python3 tools/test_subscription_soak.py macosArm64 --seconds 86400 --batch 3 --pause 2 --ack-delay 0.1
```

2026-12-24 的两组 6 分钟本机测试中，HTTP 共 24,102 次成功请求，P99 为 16.919 毫秒。订阅重连 313 次，按序应用 1,878 条更新，版本差最大为 6，结束时为 0。这些数据仅描述本机负载和人为断线，不包含生产流量、真实无线网络抖动和丢包。

### 平台凭证存储验收

Linux 集成测试使用 [test_secret_service.sh](../../tools/test_secret_service.sh) 创建临时用户目录和独立的 D-Bus 会话。测试程序通过 libsecret 访问 GNOME Keyring。第一个进程验证服务与账号隔离、UTF-8、覆盖和删除，并留下测试条目。第二个进程连接不存在的会话总线，读、写、删均须失败。第三个进程重新连接原服务，确认原值未变并移除条目。脚本会检查每个用例都实际执行，传入普通单测程序会失败。

传入第二个参数后，脚本还会在同一隔离会话中运行[账号客户端联调](../../tools/test_keychain.py)。脚本使用临时 PostgreSQL，验证登录、断网读取、写入排队、后端重启后提交、订阅、认证失效、重新登录与注销。会话总线不可用时，客户端必须返回 `offline_error`。只检查凭证存取时，可省去第二条命令和最后一条命令的目标名参数。

在 Linux x64 上安装 Python 3、PostgreSQL 客户端与服务端、`dbus-daemon`、`dbus-session-bus-common`、`gnome-keyring` 和 `libsecret-1-0` 后执行以下命令。Linux ARM64 将目标名和任务名中的 `linuxX64`、`LinuxX64` 分别替换为 `linuxArm64`、`LinuxArm64`。交叉编译时需在匹配架构的 Linux 主机上运行脚本。

```sh
./gradlew -PkoTarget=linuxX64 -PkoSecretServiceTest=true :kotandem-offline:linkDebugTestLinuxX64
./gradlew -PkoTarget=linuxX64 :backend:linkDebugExecutableLinuxX64 :user-client:linkDebugExecutableLinuxX64
./tools/test_secret_service.sh kotandem-offline/build/integration/bin/linuxX64/debugTest/test.kexe linuxX64
```

设备目标可用 `./gradlew -PkoTarget=iosArm64 :kotandem-offline:compileTestKotlinIosArm64` 编译同一套钥匙串用例。真机实测需要已授权设备和签名测试宿主。

macOS 使用临时钥匙串。iOS 的[验收脚本](../../tools/test_ios_keychain.py)创建临时 iPhone 模拟器，等待完整启动后运行测试，退出时只删除本次创建的模拟器。普通 Kotlin 测试的独立启动模式无法访问钥匙串服务。`-PkoKeychainSimulator=<UDID>` 仅为模拟器集成测试程序链接应用标识并选择已启动的设备。测试使用随机服务名，结束时清理测试条目。以下命令适用于 Apple Silicon 主机，最后一条需要 Xcode 已安装可用的 iOS 模拟器运行时。可用 `xcrun simctl list runtimes` 核对。

```sh
./gradlew -PkoTarget=macosArm64 :kotandem-offline:macosArm64Test
python3 tools/test_keychain.py
python3 tools/test_ios_keychain.py
```

## 7. 连接池重载

在[配置](../../config/application.yaml)的 `kotandem.datasource.default.pool` 下设置 `reloadIntervalMillis`，范围 0 至 3600000，默认 0 关闭轮询。持久化后端可修改该池的 `maximumSize`、`acquireTimeoutMillis`、`idleTimeoutMillis`、`maxLifetimeMillis` 和同级 `transaction.timeoutMillis`。新池验证通过后接收新请求，旧池等待已借用的事务和流退出。候选失败保留旧池和配置版本。

同时轮询 OTLP 时两处间隔须相同。一次只更新一种资源。数据库连接身份、驱动、监听端口等变更需重启。重载时需预留两代连接池同时存在的容量。

<a id="消息归档"></a>
## 8. 消息归档

PostgreSQL 应用 [011](../../samples/backend/sql/011_message_archive.sql) 后，使用 `PostgresMessageMaintenance(database, topic).statistics()` 读取待处理、已到期、租约中、死信数量及最早到期消息的等待时间。故障解除后需要重投的死信用 `requeueDeadLetter`。确定不再重投的死信通过 `archiveDeadLetters(beforeMillis, limit)` 分批移入归档表，归档失败保留原记录。归档保留载荷，权限和备份策略与原表一致。

仅在确定所有来源均不能重放对应消息后，按消费者调用 `PostgresInbox.archiveProcessed`。它跳过当前发件箱内仍有的消息，归档表不参与去重。没有自动清理任务。

## 9. Collector

构建原生后端后运行 `python3 tools/test_collector.py macosArm64 "$OTELCOL"`。测试启动本地 Collector，在接收端核对追踪 ID 和 RPC 名，并检查测试凭证未出现在输出。Linux CI 固定了发行包版本和 SHA-256。

## 10. 控制台、SDK 和测试助手

`python3 tools/dev_console.py --port 8080 --offline "$state"` 启动仅绑定回环地址的只读控制台，使用终端打印的临时地址访问。可用 `--events` 指定 JSON Lines 日志，`--contract` 指定契约清单。仅展示聚合状态，不提供修改资料、删除队列或执行 SQL 的入口。

生成的 TypeScript 传输配置可传入 `webSocket: url => new WebSocket(url)`，Swift 设置 `options.useWebSocket = true`。默认仍走 SSE。WebSocket 每条订阅使用单独连接，调用方负责重连。安装 Node 22、TypeScript 和 Swift 后执行 `./build.sh one kotandem-cli jvm` 与 `python3 tools/test_sdk_websocket.py macosArm64`，验证两个客户端收到快照、确认后继续收到增量。Swift WebSocket 最多缓存 64 项，消费过慢时报告 `slow_consumer` 并终止订阅。`kotandem-test` 提供带超时的 `assertSse`、`assertWebSocket` 与 `assertStreamPrefix`。
