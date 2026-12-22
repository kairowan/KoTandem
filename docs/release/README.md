# Maven 构件与 BOM

根工程为 `settings.gradle.kts` 中所有 `kotandem-*` 框架模块启用 `maven-publish`，并包含一个 `java-platform` 约束 BOM。`kotandem-cli`、`kotandem-gradle-plugin`、样例工程和独立示例不在根构建中，本阶段不发布；见[未发布范围](#未发布范围)。原生发布包与部署流程仍见[发布包与部署](../../deploy/README.md)。

## 坐标与版本

- `group` 为 `io.kotandem`，`version` 来自 `gradle.properties` 的 `koVersion`（默认 `0.1.0-SNAPSHOT`），根构建允许用 `-PkoVersion=<版本>` 覆盖。`build.sh` 的 `KOTANDEM_VERSION` 环境变量仍由脚本转换为 `-PkoVersion`；直接调用 Gradle 发布时请显式传 `-PkoVersion`。
- 每个框架模块发布 Kotlin Multiplatform 默认 publications：公共根 publication（如 `io.kotandem:kotandem-core`）以及已配置目标的 publication（如 `kotandem-core-jvm`、`kotandem-core-macosarm64`）。各目标 publication 由 Kotlin Gradle 插件按 `koTarget` 及根脚本的目标规则生成。
- `kotandem-codegen` 只配置 JVM 目标，发布 `kotandem-codegen` 与 `kotandem-codegen-jvm`。
- `kotandem-bom` 的坐标为 `io.kotandem:kotandem-bom`，使用 `java-platform`，发布 packaging 为 `pom` 的 BOM。

当前根 `settings.gradle.kts` 中会随条件进入构建的框架模块包括 `kotandem-core`、`kotandem-contract`、`kotandem-config`、`kotandem-sync`、`kotandem-rpc`、`kotandem-client`、`kotandem-server`、`kotandem-data`、`kotandem-data-postgres`、`kotandem-data-sqlite`、`kotandem-data-mysql`、`kotandem-cache`、`kotandem-cache-redis`、`kotandem-auth`、`kotandem-monitoring`、`kotandem-scheduler`、`kotandem-offline`、`kotandem-file`、`kotandem-declarative` 和 `kotandem-codegen`。根脚本按名称前缀统一开启发布；新增的 `kotandem-*` 根模块会自动获得相同配置并出现在 BOM 约束中。

## 发布命令

默认暂存仓库是根目录的 `build/repository`，仓库名为 `staging`；可用 `-PkoPublishUrl=<URL>` 指向其他本地目录或远程 Maven 仓库。脚本不配置任何推送凭证。以下命令均在仓库根目录执行：

```sh
# 发布单个模块到本地 Maven 缓存或 build/repository
./gradlew -PkoTarget=jvm :kotandem-core:publishToMavenLocal
./gradlew -PkoTarget=jvm :kotandem-core:publishAllPublicationsToStagingRepository
./gradlew -PkoTarget=jvm :kotandem-bom:publishAllPublicationsToStagingRepository

# 发布当前 koTarget 包含的全部模块、目标 publication 和 BOM
./gradlew -PkoTarget=jvm publishAllPublicationsToStagingRepository

# 指定版本或发布仓库
./gradlew -PkoTarget=jvm -PkoVersion=0.2.0 \
  -PkoPublishUrl=file:///tmp/kotandem-maven publishAllPublicationsToStagingRepository
```

`publishAllPublicationsToStagingRepository` 也会在根工程下匹配所有子项目的同名任务。不带 `-PkoTarget` 时根脚本会配置 `settings.gradle.kts` 允许的全部模块和目标（含 Native 与 JS）；Native 或 JS publication 需要能够在当前宿主构建对应产物，未在本阶段做全目标发布验收。

`-PkoTarget` 仍决定哪些项目实际进入构建。例如 `-PkoTarget=jvm` 的 `settings.gradle.kts` 不包含 `kotandem-data-postgres`、`kotandem-data-sqlite`、`kotandem-data-mysql` 和 `kotandem-cache-redis`，根 BOM 因而不会为它们生成约束；`kotandem-data-postgres` 与 `kotandem-cache-redis` 也不配置 JVM 目标。使用 `-PkoTarget=macosArm64` 等非 JVM 目标时这些模块会进入构建并出现在 BOM 中。BOM 约束只读取当前 `rootProject.subprojects` 的 `kotandem-*` 项目（排除 BOM 自身），不会为被排除的模块生成占位约束。

`koPublishUrl` 支持 `file:` URL 或其他 Gradle Maven 仓库 URL。需要认证的远端仓库应在仓库外通过用户 Gradle 属性、init script 或 CI 注入凭证；不要提交凭证。当前构建未应用签名插件，没有生成 `.asc` 签名，也未配置 Maven Central/Sonatype 发布或相应的准入检查。

## BOM 使用

```kotlin
repositories {
    mavenLocal()
    // 或已配置的发布仓库，例如构建根目录下的 build/repository
}

dependencies {
    implementation(platform("io.kotandem:kotandem-bom:0.1.0-SNAPSHOT"))
    implementation("io.kotandem:kotandem-rpc")
    implementation("io.kotandem:kotandem-server")
}
```

`kotandem-bom` 以 `dependencyManagement` 约束当前根构建实际包含的每个框架模块，坐标形如 `io.kotandem:<模块名>:<版本>`，版本与模块 publication 一致。BOM 只约束公共根坐标；KMP 使用带 `-jvm`、`-macosarm64` 等后缀的目标构件时由 Kotlin Gradle 插件发布的 Gradle Module Metadata 关联。需要强制统一版本时可使用 `enforcedPlatform`。

## 签名、SNAPSHOT 与发布边界

- 默认 `koVersion=0.1.0-SNAPSHOT` 适合本地验证；SNAPSHOT 发布到文件仓库会生成带时间戳的构件和 `maven-metadata.xml`，`publishToMavenLocal` 只用于开发机消费。
- 仓库未配置 GPG 签名、签名校验、javadoc 发布或中央仓库所需的凭证/发布流程，因此当前产物不能视为可提交 Maven Central 的正式发布。正式发布前需另行配置签名、凭证、仓库准入和全部目标构建。
- 本阶段的验证范围为 JVM 目标的 publication 与 BOM POM/metadata；Native、iOS、JS 的 publication 任务可生成，但未做全目标产物发布验证，也未验证签名或远端仓库上传。
- 默认 publication 包含根模块 metadata 与已配置的模块 sources jar（Kotlin Gradle 插件行为）；不包含 Dokka/javadoc 构件。发布前应按消费者需要补齐。

## 未发布范围

- `kotandem-cli` 与 `kotandem-gradle-plugin`：有各自的独立 Gradle 构建（插件通过 `pluginManagement.includeBuild` 使用），不在根 `settings.gradle.kts` 的 `subprojects` 中，本阶段没有为它们配置 Maven 发布，仍沿用 `./build.sh one kotandem-cli jvm` 或 `./build.sh one kotandem-gradle-plugin jvm` 的本地构建入口。
- `samples/user-contract`、`user-client`、`user-service`、`backend`：根构建中的接入示例，不发布 Maven 构件。
- `examples/engineering`：独立示例工程，不在根构建中。
- 根工程本身：没有 `maven-publish` publication；只发布框架模块和 `kotandem-bom`。

## 本地核对

```sh
./gradlew -PkoTarget=jvm checkStandards
./gradlew -PkoTarget=jvm :kotandem-bom:generatePomFileForBomPublication
./gradlew -PkoTarget=jvm :kotandem-core:publishAllPublicationsToStagingRepository
```

生成文件位于各模块的 `build/publications/<publication>/`（如 `kotandem-bom/build/publications/bom/pom-default.xml`）；发布到默认暂存仓库后的文件位于 `build/repository/io/kotandem/`。
