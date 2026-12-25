# Maven Central 发布与 Gradle 消费指南

KoTandem 通过 Maven Central（坐标组 `io.github.kairowan`，开源协议 Apache-2.0）发布全部框架模块、`kotandem-bom`、`kotandem-codegen` 以及 `kotandem-gradle-plugin`（插件 ID：`io.github.kairowan.kotandem`）。外部项目只需标准 Gradle 脚本即可直接引入，无需 clone 仓库、无需 `includeBuild`、也无需手写 `kotandemGenerator` 依赖。

原生服务运行包与部署说明仍见 [发布包与部署](../../deploy/README.md)。

## 外部项目如何通过 Gradle 直接使用 `0.0.1`

### 1. `settings.gradle.kts`

```kotlin
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "my-app"
include("contract", "client", "server")
```

### 2. 根 `build.gradle.kts`

```kotlin
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    kotlin("multiplatform") version "2.4.10" apply false
    kotlin("plugin.serialization") version "2.4.10" apply false
    id("io.github.kairowan.kotandem") version "0.0.1"
}

subprojects {
    val role = name
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    if (role == "contract") apply(plugin = "org.jetbrains.kotlin.plugin.serialization")
    extensions.configure<KotlinMultiplatformExtension> {
        jvm()
        macosArm64()
        sourceSets.commonMain.dependencies {
            implementation(project.dependencies.platform("io.github.kairowan:kotandem-bom:0.0.1"))
            if (role == "contract") {
                api("io.github.kairowan:kotandem-contract")
            } else {
                implementation(project(":contract"))
                implementation("io.github.kairowan:kotandem-$role")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            }
        }
    }
}

kotandem {
    application(
        packageName = "com.example.myapp",
        contract = project(":contract"),
        client = project(":client"),
        server = project(":server"),
    )
}
```

> 正式版本（如 `0.0.1`）下，`io.github.kairowan.kotandem` 插件会自动在 `kotandemGenerator` 配置中关联同版本的 `io.github.kairowan:kotandem-codegen:0.0.1`，无需额外声明。

## 安全与敏感信息隔离（严禁上传本地配置）

- **绝不提交任何密钥、GPG 私钥、Sonatype Token 或本地配置文件到 Git**。
- `.gitignore` 已强制忽略 `.env`、`.env.*`、`local.properties`、`publish.local.properties`、`gradle-local.properties`、`*.gpg`、`*.asc`、`*.key`、`*.pem`、`*.p12`、`*.jks`、`secring*` 以及 `config/*-local.*`、`config/*.secret.*`。
- `tools/publish_central.py` 在每次 `stage` / `verify` 前都会自动扫描 `git ls-files`，若检测到任何本地配置文件或私钥标记被 Git 跟踪将立即中止构建。
- 发布凭证与 GPG 私钥仅通过环境变量（推荐直接配置在 GitHub Repository Secrets）读取：
  - `CENTRAL_USERNAME`：Sonatype Central Portal User Token 用户名
  - `CENTRAL_PASSWORD`：Sonatype Central Portal User Token 密码
  - `SIGNING_KEY`：ASCII-armored GPG 私钥（支持原文或 Base64 编码）
  - `SIGNING_PASSWORD`：GPG 私钥口令

## 推送 `v0.0.1` 到 Maven Central 的标准步骤

1. **在 Sonatype Central Portal 验证命名空间**
   - 使用 GitHub 账号 `kairowan` 登录 [central.sonatype.com](https://central.sonatype.com)，一键验证 `io.github.kairowan` 命名空间，并生成 User Token。
2. **准备 GPG 密钥并上传公钥**
   - 本地生成 GPG 密钥对，将公钥上传到 `keys.openpgp.org` / `keyserver.ubuntu.com`；将私钥导出后填入 GitHub Secrets（本地密钥文件不要放在仓库目录内）。
3. **在 GitHub 仓库配置 4 个 Secrets**
   - 路径：`Settings -> Secrets and variables -> Actions -> Repository secrets`
   - 依次添加：`CENTRAL_USERNAME`、`CENTRAL_PASSWORD`、`SIGNING_KEY`、`SIGNING_PASSWORD`。
4. **推送标签触发自动发布**
   ```sh
   git tag v0.0.1
   git push origin v0.0.1
   ```
   [.github/workflows/release.yml](../../.github/workflows/release.yml) 中的 `maven-central` 任务会自动在 `macos-15` Runner 上执行全目标构建、GPG 签名、POM/javadoc/sources/命名空间校验、打包并上传到 Sonatype Central Portal。

## 本地演练与校验命令

在不上传远程仓库、不触碰敏感凭证的前提下，可在本地随时验证构建与 Maven Central 合规性：

```sh
# 1. 本地暂存、合规检查并打包（不签名、不上传）
python3 tools/publish_central.py all --version 0.0.1 --group io.github.kairowan --target jvm

# 2. 全目标（JVM + macOS/Linux/iOS Native + JS）本地演练
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer \
  python3 tools/publish_central.py all --version 0.0.1 --group io.github.kairowan

# 3. 若需要本地带签名演练并手动上传（通过环境变量注入，严禁写入仓库文件）
export SIGNING_KEY="$(gpg --armor --export-secret-keys <KEY_ID>)"
export SIGNING_PASSWORD="<passphrase>"
export CENTRAL_USERNAME="<token-user>"
export CENTRAL_PASSWORD="<token-pass>"
python3 tools/publish_central.py all --version 0.0.1 --group io.github.kairowan --require-signing --upload
```

## 内部构建兼容说明

- 仓库内部开发与复合构建（`includeBuild`）仍保持默认 `koGroup=io.kotandem`、`koVersion=0.1.0-SNAPSHOT` 与插件 ID `io.kotandem`，与现有示例和脚手架测试完全兼容。
- 当传入 `-PkoGroup=io.github.kairowan` 时，[tools/publishing.gradle.kts](../../tools/publishing.gradle.kts) 与 [kotandem-gradle-plugin/build.gradle.kts](../../kotandem-gradle-plugin/build.gradle.kts) 会自动切换到 `io.github.kairowan` 坐标并跳过 `io.kotandem` 插件标记发布，确保 100% 满足 Maven Central 命名空间校验。
