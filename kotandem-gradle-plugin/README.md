# kotandem-gradle-plugin

KoTandem 的构建期 Gradle 插件（插件 ID：`io.kotandem`）。它将代码生成器类路径隔离在专用 `kotandemGenerator` 配置中，按模块声明注册可缓存的构建任务，并把生成源码自动挂接到对应的 Kotlin Multiplatform 源集，运行时不引入 Gradle 或 Kotlin 编译器依赖。

源码入口见 [KoTandemPlugin.kt](src/main/kotlin/io/kotandem/gradle/plugin/generation/KoTandemPlugin.kt)。

## 引入方式

当前通过 Gradle 复合构建加载插件：

```kotlin
// settings.gradle.kts
pluginManagement {
    includeBuild("$sdk/kotandem-gradle-plugin")
}

// build.gradle.kts
plugins {
    id("io.kotandem")
}

dependencies {
    add("kotandemGenerator", "io.kotandem:kotandem-codegen:0.1.0-SNAPSHOT")
}
```

## `kotandem { ... }` DSL 一览

| 声明方法 | 作用 | 生成任务 |
|---|---|---|
| `rpc(api, contract, client, server?, proxyPackage, bindingPackage, anonymousRoutes)` | 解析共享契约接口，生成请求/校验、客户端代理与服务端绑定（仅客户端目标时 `server` 可传 `null`） | `generateRpc.<api>` 与短别名 `generate<SimpleName>` |
| `compatibility(contract, baseline = "contract.json")` | 生成源码级契约清单并与基线比对兼容性 | `generate<Module>Manifest`、`check<Module>Compatibility` |
| `assembly(target, packageName, sourceSet = "commonMain") { ... }` | 按显式 `input` / `bind` 声明生成静态无反射模块装配代码 | `generate<Module>Assembly` |
| `repositories(target, packageName)` | 解析指定包内的 `@Entity` 与 `@Repository`，生成事务仓储与表结构描述 | `generate<Module>Repositories` |
| `transactions(target, packageName)` | 为指定服务包的 `@Transactional` 接口生成无反射事务包装类 | `generate<Module>Transactions` |
| `declaratives(target, packageName)` | 生成带授权、限流、缓存、事务、审计的声明式包装类与 `@Scheduled` 注册器 | `generate<Module>Declaratives` |
| `migrations(target, packageName)` / `migrations(target, packageName, variant)` | 将 `sql/` 或 `sql/<variant>/` 中已审阅的版本脚本编入清单 | `generate<Module>Migrations[Variant]` |
| `sql(target, packageName)` | 将 `src/commonMain/sql` 中的命名 SQL 编译为类型化 `SqlSession` 挂起扩展 | `generate<Module>Sql` |
| `mappers(target, packageName, sourceRoot)` | 解析显式 `@Mapper` 接口生成无反射 DTO 映射实现 | `generate<Module>Mappers` |

## 验证

```sh
./build.sh one kotandem-gradle-plugin jvm
./gradlew -p kotandem-gradle-plugin test
```
