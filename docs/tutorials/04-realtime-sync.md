# 教程 04：实时订阅（WebSocket / SSE）与多实例同步

在移动端和协作应用里，光有“请求-响应”不够，往往还需要把服务端变更实时推送到客户端。在 KoTandem 中，实时订阅也是**共享契约的一部分**——客户端直接用 Kotlin `Flow` 消费，无需手写 WebSocket 帧解析和重连状态机。

## 1. 在契约中声明实时流接口

使用 `@StreamMethod` 声明一个返回 `Flow<T>` 的订阅方法：

```kotlin
package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.StreamMethod
import io.kotandem.feature.user.contract.dto.UserDto
import kotlinx.coroutines.flow.Flow

interface UserUpdates {
    @StreamMethod("v1.user.observe")
    fun observeUser(id: String): Flow<UserDto>
}
```

编译期生成器会自动绑定两条传输入口：
- **WebSocket 增量同步**：`GET /sync/v1.user.observe`（带游标续传、逐条确认 ACK 与心跳）
- **SSE 服务端事件流**：`GET /events/v1.user.observe`（适合浏览器与轻量订阅）

## 2. 客户端像普通 Flow 一样消费

客户端复用同一个 `KoTandemClient`，直接 `collect` 即可：

```kotlin
RemoteUserUpdates(connection).observeUser(userId).collect { user ->
    renderProfile(user)
}
```

底层协议已经为你处理好了最容易出错的细节：

1. **安全首帧握手**：令牌通过首个 JSON 文本帧发送，绝不拼接在 URL 查询参数里（避免泄漏到代理/接入层日志）。
2. **快照 + 有序增量**：首次连接下发当前快照；之后每条变更附带单调递增的 `cursor` 版本号。
3. **逐条确认（ACK）背压**：收集者处理完当前记录（例如已经落盘到本地 Room 数据库）后才回发 `ACK`，服务端收到 `ACK` 才推送下一条，避免慢客户端内存堆积。
4. **心跳与断线续传**：空闲约 3 秒发送心跳；网络瞬断后自动指数退避重连，并携带上次已确认的 `cursor` 跳过已处理增量。

> [!TIP]
> 你可以在 [在线调试台 → WebSocket / SSE 调试](../../debugger/) 中直接输入 `ws://127.0.0.1:8080/sync/v1.user.observe`，观察真实的首帧握手、快照下发与 `ACK` 帧交互。

## 3. 多实例下的 PostgreSQL 分区通知唤醒

当后端水平扩展到多个实例时，客户端 A 连在实例 1，客户端 B 在实例 2 修改了资料——实例 1 如何零轮询地立刻感知？

KoTandem 通过 PostgreSQL 原生 `LISTEN / NOTIFY` + 版本历史表解决：

1. 写入事务在更新业务表的同时写入版本历史表，并通过触发器发出轻量分区通知（如 `v1:17`，只含分区号与版本，**不包含用户名或隐私数据**）。
2. 每个服务实例只需占用 **1 条独立监听连接**，按分区批量唤醒本实例上挂起的订阅协程。
3. 即使极端情况下通知丢失或监听连接重连，订阅仍保留心跳补读与数据库版本真相源，保证**最终一致且不丢变更**。

| 已应用的数据库脚本 | 服务端启动事件 | 空闲订阅行为 |
|---|---|---|
| 内存模式 / `001` + `003` | `sync.polling` | 约 300ms 轮询版本表 |
| 追加 `004` 通知触发器 | `sync.listening` | 提交后唤醒全部订阅 |
| 追加 `005` 分区通知 | `sync.listening` | 仅唤醒同分区订阅（64 分区） |

---

← 上一章：[教程 03：三库持久化与 Redis](03-database-and-cache.md) · **下一章**：[教程 05：移动端离线优先、Room 批量队列与自动续期会话](05-mobile-offline.md) →
