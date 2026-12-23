# kotandem-codegen

KoTandem 的构建期代码生成器，仅编译并运行于 JVM（作为 `kotandem-gradle-plugin` 的外置 `kotandemGenerator` 类路径执行），不会进入任何客户端或 Kotlin/Native 服务端的运行时依赖。

核心入口为 [Main.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Main.kt)，通过 Kotlin 编译器 PSI 在构建期静态分析源码，实现全链路零反射代码生成。

## 生成能力

| 模块文件 | 生成内容 |
|---|---|
| [Api.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Api.kt) / [Validation.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Validation.kt) | 共享接口的 RPC/HTTP 过程定义、无反射 `RequestValidator`、客户端 `Remote*` 代理与服务端 `bind*` 路由绑定 |
| [ContractCompatibility.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/ContractCompatibility.kt) | 版本 1 源码级契约清单（路由、HTTP 参数绑定、策略、角色/权限组、版本与废弃元数据、校验约束）及向后兼容性检查 |
| [Assembly.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Assembly.kt) | 静态依赖图验证与无反射应用模块装配代码 |
| [Repositories.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Repositories.kt) | `@Entity` 表结构描述与 `@Repository` 事务仓储实现（含显式投影、写入白名单、乐观锁与逻辑删除） |
| [Transactions.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Transactions.kt) | `@Transactional` 接口的无反射声明式事务包装类 |
| [Declaratives.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Declaratives.kt) / [Scheduled.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Scheduled.kt) | 声明式包装类（授权、限流、缓存、事务、审计）与 `@Scheduled` 调度注册器 |
| [Migrations.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Migrations.kt) | `BEGIN; ... COMMIT;` 事务迁移脚本校验与 SHA-256 摘要清单 |
| [Sql.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Sql.kt) | `src/commonMain/sql` 命名 SQL 的类型化挂起调用扩展 |
| [Mappers.kt](src/jvmMain/kotlin/io/kotandem/codegen/generator/Mappers.kt) | `@Mapper` 显式字段映射的无反射实现类 |

## 测试

```sh
./gradlew -PkoTarget=jvm :kotandem-codegen:jvmTest
```
