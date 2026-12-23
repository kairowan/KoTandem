# 离线业务与运维

[路线图](roadmap-status.md) · [账号与桌面客户端](../../README.md#离线资料与写队列) · [Android 示例](../../samples/android-client)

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

`state` 公开阶段、剩余数量、最近成功时间和错误编码。认证失败需重新登录，阻塞时先处理队首，再重新启动同步。取消任务并等待退出后才能关闭数据库。宿主负责调度，示例未注册系统后台任务。

## 5. 凭证与退出

Android Keystore 保护加密短期凭证的密钥，凭证密文与 Room 分开保存。macOS 和 iOS 使用 Keychain，Linux 桌面使用 libsecret 和用户会话的 Secret Service。平台不可用时拒绝保存。示例不持久化密码和刷新令牌。每次开启会话时检查本地 14 分钟期限。服务端拒绝身份后清除凭证。联网注销用 `access.logout()`，离线用 `access.forget()`，后者不撤销服务端会话。两者均保留待提交资料。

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
python3 tools/test_soak.py macosArm64 --storage postgres --hours 24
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
