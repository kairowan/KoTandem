# KoTandem 工程验证示例

这是一套 Kotlin Multiplatform 构建，用四个模块演示[工程规范](../../docs/engineering/README.md)。它只运行一次插件生命周期，输出三行 JSON 后退出。没有 HTTP 监听、RPC 生成器或外部日志服务。

请在完整仓库中构建。示例引用仓库的 [Gradle 规范检查](../../tools/standards.gradle.kts)，编译前会检查全仓手写 Kotlin 文件。执行 `./gradlew -PexampleTarget=jvm checkStandards` 可单独检查。单模块编译仍只编译指定模块及其必要依赖。类型模板和包路径见[代码与分包规范](../../docs/engineering/coding.md)。

在本目录使用 JDK 17 和自带的 Gradle Wrapper。首次 Native 构建还需下载 Kotlin/Native 和目标工具链。macOS 目标需要可用的 Xcode 环境。

```sh
./build.sh one core jvm
./build.sh one monitoring jvm
./build.sh all jvm
./build.sh rebuild jvm
./build.sh test jvm
```

| 命令 | 范围 |
|---|---|
| `one <module> [target] [variant]` | 选定一个模块及必要依赖。库产出 JVM JAR 或 Native KLIB，Native 的 backend 额外链接可执行文件 |
| `all [target] [variant]` | 当前目标全部模块，允许缓存与增量复用 |
| `rebuild [target] [variant]` | 全模块强制重跑 Gradle 任务，禁用构建缓存，保留编译器缓存和工作目录 |
| `test [target]` | 执行目标测试。脚本拒绝本机无法运行的测试，防止跳过测试却显示成功 |

模块可选 `core`、`server`、`monitoring`、`backend`。目标可选 `jvm`（默认）、`macosArm64`、`linuxX64`、`linuxArm64`。构建变体默认 `debug`，`release` 仅适用于 Native 可执行文件。测试和构建分开调用。JVM 仅用来快速运行测试，不作为生产端交付。

```sh
# Apple Silicon 本机
./build.sh one core macosArm64
./build.sh all macosArm64
./build.sh test macosArm64
./backend/build/bin/macosArm64/debugExecutable/backend.kexe

# Linux 服务按架构独立构建，在对应的 Linux 环境验收
./build.sh all linuxX64 release
./build.sh all linuxArm64 release
```

若本机只选中了 Command Line Tools，可在当前终端临时设置 `export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer`。不需要更改系统默认设置。Linux ARM64 的运行验证需在匹配环境执行二进制并检查三条事件。交叉链接成功不能替代运行验证。

## 验证生成代码与缓存

```sh
./gradlew :backend:generateBuildInfo -PbuildId=demo.42
cat backend/build/generated/buildInfo/BuildInfo.kt
./gradlew :backend:generateBuildInfo -PbuildId=demo.42
./gradlew :backend:generateBuildInfo -PbuildId='bad"input'  # 应失败
./build.sh test jvm
```

生成任务读取本次构建的 `buildId`。需要让后续所有脚本使用同一标识时，可设置 `ORG_GRADLE_PROJECT_buildId=demo.42` 并导出到当前终端。默认值为 `local`。生成目录由 Gradle 管理，手工编辑会破坏增量判断。

## 产物与诊断

- `<模块>/build/libs/` 是 JVM JAR 目录。示例不生成含完整运行时的 JVM 应用。
- `<模块>/build/classes/kotlin/<目标>/main/` 是 Native 编译输出目录。
- `backend/build/bin/<目标>/{debugExecutable,releaseExecutable}/` 是 Native 链接输出目录。
- `backend/build/reports/tests/<目标>Test/index.html` 保存测试报告。
- 重复执行相同命令观察 `UP-TO-DATE`、`FROM-CACHE` 和配置缓存复用。使用 `./gradlew :backend:jvmJar --profile` 可在本地生成构建分析报告。

## 只带二进制到目标机

将目标产物与 [smoke.sh](smoke.sh) 放到同一个目录，在匹配的目标系统执行 `./smoke.sh ./backend.kexe local`。若构建时传入自定义 ID，将 local 换成对应值。脚本只依赖 POSIX Shell，检查退出码、构建 ID、消息顺序与输出字段。示例无需安装 Java，仍需与目标匹配的动态链接器及系统库。

脚本用 `-PexampleTarget` 限制 Gradle 配置范围。直接用 IDE 同步或调用未指定该属性的 Gradle 命令时会恢复完整矩阵。
