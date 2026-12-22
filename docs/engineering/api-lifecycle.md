# API 版本与废弃元数据

`io.kotandem.contract.route` 提供两个只进入编译期契约的注解：

```kotlin
@ApiVersion("v1")
@Group("/users")
interface UserApi {
    @DeprecatedApi(since = "1.2.0", replacement = "getUserV2")
    @Get("/{id}")
    suspend fun getUser(@Path id: Long): UserDto
}
```

- `@ApiVersion` 可以写在接口（所有方法继承）或方法（覆盖接口值）上。版本标签只允许 `[A-Za-z0-9][A-Za-z0-9._-]{0,31}`。
- `@DeprecatedApi` 必须显式导入，`since` 必填，`replacement` 可选；两者的变化会被契约清单保存并作为不兼容变更报告。
- 契约清单保存 `apiVersion`、`deprecatedSince`、`deprecatedReplacement`；OpenAPI 输出 `x-kotandem-api-version`、`deprecated: true` 和 `x-kotandem-deprecated`。
- 生成器把这些字段写入 `RpcMethodPolicy`；服务端 `RpcTrace` 在完成回调中包含相同字段，应用可在 `onTrace` 中统计废弃接口调用。
- 不兼容检查会把版本或废弃信息变化视为契约变化，即使路由路径不变。

生成的 TypeScript 接口方法带 `@deprecated ...` JSDoc，Swift 协议方法带 `@available(*, deprecated, message: ...)`。

仍未实现：按版本自动路由、内置废弃接口调用计数，以及版本移除前的调用情况检查。
