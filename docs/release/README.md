# 通过 GitHub Releases 安装 KoTandem

从 [KoTandem Releases](https://github.com/kairowan/KoTandem/releases) 选择含有 SDK 附件的版本。下载 `kotandem-sdk-<版本>.tar.gz` 和同名 `.sha256`。GitHub 自动生成的 Source code 归档不含预编译依赖。

## 安装和创建工程

在 macOS 或 Linux 上安装 JDK 17。以下命令中的版本号仅作示例，请替换为下载页上的实际版本，省略标签开头的 `v`。在下载目录执行，解压到新的版本目录。

```sh
set -eu
version=0.1.0
sdk="kotandem-sdk-$version"
shasum -a 256 -c "$sdk.tar.gz.sha256"
test ! -e "$sdk"
tar -xzf "$sdk.tar.gz"
export KOTANDEM_HOME="$PWD/$sdk"
export PATH="$KOTANDEM_HOME:$PATH"
kotandem --version
kotandem init my-shop --package dev.example.shop --preset fullstack
cd my-shop
kotandem doctor
```

Linux 也可以使用 `sha256sum -c`。校验不通过时停止安装。避免将新旧 SDK 解压到同一个目录。要使用最小工程，执行 `kotandem init hello`。

SDK 包内有 CLI、Gradle Wrapper、代码生成器、Gradle 插件、BOM 和预编译的框架模块。生成的工程从 SDK 内置的 `repository/` 目录解析 `io.kotandem` 依赖，不需要发布者账号、源码仓库或本机 Cargo。Gradle、Kotlin 工具链和第三方依赖在首次构建时仍需联网或准备缓存。

新工程通过 `.kotandem-home` 记录本机 SDK 位置，该文件被 Git 忽略。换机器或在 CI 中构建时，解压同版本 SDK 并设置 `KOTANDEM_HOME`。环境变量优先于本机记录，版本不匹配时构建会停止。源码检出的 CLI 仍使用原来的 Gradle 复合构建。已有源码工程请继续使用对应源码，直接切换目录不会自动改写原有的 `includeBuild` 设置。

## 选择发布附件

| 附件 | 用途 |
|---|---|
| `kotandem-sdk-<版本>.tar.gz` | 在开发机上创建和构建项目，包含各平台框架依赖 |
| `kotandem-<版本>-<目标>.tar.gz` | 部署示例后端和示例客户端，含配置、迁移和部署说明 |
| `kotandem-runtime-<版本>-<目标>-standard-http.zip` | 启用可选 Rust HTTP 传输 |
| `kotandem-runtime-<版本>-<目标>-performance-http.zip` | 使用性能优先的 Rust HTTP 传输 |
| `kotandem-runtime-<版本>-<目标>-performance-postgres.zip` | PostgreSQL 服务使用性能优先的 Rust 传输和可读事件等待 |

目标可选 `macosArm64`、`linuxX64` 和 `linuxArm64`。默认服务使用 CIO，无需下载运行库。选用 Rust 时，下载同版本、同目标的 ZIP 及其校验文件，先校验，再将以下属性写入生成工程的 `gradle.properties`。请替换路径和摘要，保留 ZIP 原文件。

```properties
koRuntime=standard
koRuntimeBundle=/absolute/path/to/kotandem-runtime-0.1.0-macosArm64-standard-http.zip
koRuntimeSha256=<校验文件中的64位十六进制摘要>
```

本地路径建议放在未提交的 Gradle 配置中或改用命令行 `-P` 参数。GitHub 的下载链接包含重定向，建议先下载到本地再交给插件。部署说明见[原生发布包与部署](https://github.com/kairowan/KoTandem/blob/main/deploy/README.md)。

## 维护者如何验证和发布

[Release 工作流](https://github.com/kairowan/KoTandem/blob/main/.github/workflows/release.yml) 支持在 Actions 中手动输入版本号演练。演练仅保留构建产物。推送符合版本规则的 `v*` 标签才会创建 GitHub Release。若同一仓库的 main 分支已有同一提交和版本的成功演练，且三个构建归档都未过期，标签流程会复用这些附件并重新校验。找不到匹配演练时会重新构建。预发布版本使用形如 `v0.1.0-rc.1` 的标签。工作流检查 SDK、三个原生包和九个可选运行库及其 SHA-256，不覆盖已有 Release，也不再自动上传 Sonatype。

在 Apple Silicon Mac 的源码根目录可单独演练 SDK 打包。下列 `stage` 命令会重建指定的临时目录，只向本机文件目录写入 Gradle 制品。不要将它指向已有仓库或个人文件目录。

```sh
set -eu
version=0.1.0-rc.1
python3 tools/publish_central.py stage --version "$version" --group io.kotandem --staging-dir build/sdk-repository
./gradlew -p kotandem-cli "-PkoSdkReleaseVersion=$version" installDist test
python3 tools/package_sdk.py --version "$version" --repository build/sdk-repository
python3 tools/test_sdk_release.py --version "$version"
```

## 已有 Maven Central 工程

已发布的 `0.0.1` 继续使用 `io.github.kairowan` 坐标和 `io.github.kairowan.kotandem` 插件。显式添加 `--sdk-mode maven` 仍可生成此类工程。GitHub Release 的下载地址不能直接作为 Gradle 仓库 URL。下面的示例仅适用于已发布到 Central 的旧版本。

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
