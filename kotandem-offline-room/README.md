# kotandem-offline-room

KoTandem 的可选 Android 离线存储与凭证适配模块（Android Library，最低 API 23，编译目标 API 36），为 `kotandem-offline` 提供基于 **Room** 的事务型 `TransactionalLocalStore` 与基于 **Android Keystore** 的 `SecureCredentialStore`。

普通 JVM、Kotlin/Native、iOS 与 JS 构建无需 Android SDK；仅在传入 `-PkoAndroid=true` 时才会被根工程引入。

## 核心组件

- **[RoomLocalStore](src/main/kotlin/io/kotandem/offline/room/store/RoomLocalStore.kt)**：实现 `TransactionalLocalStore`，通过 Room `withTransaction` 将缓存写入与订阅游标更新合并在同一数据库事务内。可直接独立使用 `OfflineRoomDatabase`（版本 1 结构导出在 [schemas](schemas)），也可将 `RoomEntry` 与 `OfflineDao` 并入宿主现有 Room 数据库。
- **[AndroidCredentialStore](src/main/kotlin/io/kotandem/offline/room/store/AndroidCredentialStore.kt)**：实现 `SecureCredentialStore`，使用 `AndroidKeyStore` 中的 AES-256-GCM 应用密钥加密短期访问凭证，按服务名与账号隔离并拒绝损坏密文。

## 构建与模拟器验证

构建前需配置 Android SDK（或本地 `local.properties`），并先启动目标模拟器：

```sh
./gradlew -PkoTarget=jvm -PkoAndroid=true \
  :kotandem-offline-room:assembleDebugAndroidTest \
  :android-client:assembleDebugAndroidTest

adb -s "$ANDROID_SERIAL" install -r \
  kotandem-offline-room/build/outputs/apk/androidTest/debug/kotandem-offline-room-debug-androidTest.apk

adb -s "$ANDROID_SERIAL" shell am instrument -w \
  io.kotandem.offline.room.test/androidx.test.runner.AndroidJUnitRunner
```

批量按键读取与删除每组最多 500 个键。写队列通过一次查询读取同一命名空间的键和文本，遇到二进制记录立即报错。批量操作不改变表结构。

完整业务接入示例（`AndroidProfiles`、前台同步、WorkManager 后台提交、多设备冲突与退出语义）见 [离线业务与运维](../docs/engineering/offline-operations.md#3-android-room-和桌面存储)。
