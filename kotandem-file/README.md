# kotandem-file

第十一阶段网络与文件传输的基础模块。提供文件传输端口、内存与本地存储实现，以及 HTTP Range、进度、策略、
续传元数据和上传分块的纯模型辅助。HTTP 接入位于 `kotandem-server` 的 `/files` 路由（由 `kotandem(files = ...)`
启用）和 `kotandem-client` 的 `KoTandemClient.fileTransfer`；本模块不依赖 Ktor、认证授权或限流。

全部生产代码位于 `commonMain`，不导入 `java.*`、`javax.*`、`android.*` 或平台包。模块依赖：

- `kotlinx-serialization-json`（公开元数据带 `@Serializable`，`api` 依赖）
- `kotlinx-coroutines`（存储使用 `Mutex`、取消检查；公开签名只暴露 `suspend`）
- Okio common `FileSystem`（仅 `implementation`，不进入公开签名；本地实现使用 `FileSystem.SYSTEM`）

没有引入密码库；内置校验和是 FNV-1a 64 位，不是抗攻击的摘要。

## 包与职责

| 包 | 类型与职责 |
|---|---|
| `io.kotandem.file.model` | `FileInfo`、`FileChecksum`/`FileChecksumAccumulator`、`FileChecksumMismatchException`、`FileNames`、`FileContentTypes`、`FileLimits`、`FileRange` |
| `io.kotandem.file.store` | `FileSource`、`FileStorage`、`FileWriteRequest`、`ByteArrayFileSource`、`InMemoryFileStorage`、`FileLocalStorage`、存储异常 |
| `io.kotandem.file.transfer` | `FilePolicy`、`TransferProgress`/`TransferProgressListener`、`HttpRanges` 及结果、`ResumeState`、`UploadChunk`、`UploadChunkAssembler` |

## 数据模型与校验

`FileInfo(id, name, contentType, size, checksum?, createdAtMillis?)` 只包含可以暴露给客户端的元数据；不包含
存储路径、所有者、ACL、数据库标识或内部审计字段。`size` 是字节数，`createdAtMillis` 是 Unix 纪元毫秒（未知
时为 null），`checksum` 在存储保存后总是 FNV-1a 64 位值。构造和 JSON 反序列化都会校验字段。

- **文件 ID** 是存储键，规则为 `[A-Za-z0-9][A-Za-z0-9_-]{0,63}`（最多 64 个字符），不允许点号、空白、Unicode、
  `/`、`\` 或控制字符。`FileNames.requireId` 不合法时抛 `IllegalArgumentException`，消息不回显输入。
- **展示名** 最多 255 个 UTF-16 字符，非空白，拒绝 `.`、`..`、`/`、`\`、ASCII 控制字符、Unicode 方向格式控制
  字符和行分隔符；允许中文、日文、西里尔文、Emoji 和内部点号。名称从不拼入本地路径，展示或写入响应头前
  仍需按上下文编码。
- **媒体类型** 必须是规范化的小写基础类型（如 `application/pdf`）。`FileContentTypes.normalize` 可把带参数的
  声明（如 `IMAGE/PNG; charset=binary`）转成 `image/png`；通配符、参数形式或非法 token 的规范化返回 null。
  `contentType` 是调用方声明而非内容证明，入口应配合 `Content-Disposition: attachment`、
  `X-Content-Type-Options: nosniff`，必要时做内容嗅探。
- **FileRange** 是闭区间 `[start, endInclusive]`，两端非负且结束位置不能为 `Long.MAX_VALUE`，`length` 至少为 1。
- **FileChecksum** 的算法名首位为小写字母或数字，后续可含小写字母数字和 `._-`（最长 32），值为 2–128 位、
  偶数长度小写十六进制。
  `FileChecksum.fnv1a64(bytes)` 计算已知测试向量（空输入 `cbf29ce484222325`，`"foobar"` 为
  `85944171f73967e8`）。`FileChecksumAccumulator.update` 可流式累计。**FNV-1a 不是密码学哈希**，只用于偶然损坏
  与传输一致性，不能抵御能选择内容的攻击者；需要抗篡改时由上层使用可信 SHA-256 或签名。

`FileLimits` 固定边界：默认文件上限 64 MiB，默认分块 256 KiB，单次 `FileSource.read` 的 `limit` 上限 1 MiB，
ID 最长 64，展示名最长 255。`FilePolicy` 可注入更小上限，但单个分块读取不能超过 1 MiB。

## 存储端口与资源归属

`FileSource` 是有所有权的随机访问字节源：`val size: Long?` 未知时为 null；`suspend fun read(offset, limit):
ByteArray?` 按绝对偏移读取，EOF 返回 null，合法时返回 1..limit 字节（允许短读）；`suspend fun close()` 可重复
调用并释放资源。读取不得预读无界内容，每次调用只处理一个分块，调用方顺序处理即形成背压；取消必须传播
`CancellationException`。返回值是调用方拥有的新数组。实现不要求线程安全，同一源不应并发读取。**`save`
只消费源而不关闭它，打开存储或构造源的一方负责在 finally 中关闭**。

`FileStorage` 的四个挂起方法：

| 方法 | 约定 |
|---|---|
| `save(request, source)` | 以 256 KiB 的请求顺序拉取源，校验策略、期望长度（`expectedSize?`）和 FNV-1a 期望摘要（`expectedChecksum?`），原子发布；返回实际大小、计算出的摘要和创建时间；失败、取消或校验不通过不留下半文件，不破坏旧版本 |
| `open(id, range?)` | 不存在返回 null；`range == null` 表示完整内容（包括空文件），否则区间必须完全落在文件内；返回的源以 0 为起点索引区间，`size` 为区间长度，由调用方关闭 |
| `stat(id)` | 返回公开 `FileInfo`，不存在返回 null |
| `delete(id)` | 返回删除前是否存在；已经打开的源保持打开时的快照，不因此读到新版本或半文件 |

`FileWriteRequest(id, name, contentType, expectedSize?, expectedChecksum?, overwrite = false)` 在构造时校验标识、
名称与非参数媒体类型；`expectedChecksum` 只接受 `fnv1a64`，其他算法由上层自行验证。`overwrite = false` 时同 ID
已存在抛 `FileExistsException`；`true` 时只有完整新版本才替换旧文件。`FileSizeMismatchException`、
`FileChecksumMismatchException`（位于 model 包）、`FilePolicyException`、`FileStorageCorruptedException` 是稳定
失败类型。底层 Okio I/O 异常按原样传播，不吞掉也不伪装为不存在。

### InMemoryFileStorage

- 构造参数为 `FilePolicy`（默认策略）；`policy.maxFileSizeBytes` 必须不超过 `Int.MAX_VALUE`。每个已提交版本
  保存不可变字节与元数据，全部内容在内存中，重启丢失，不加密、不共享。
- 私有互斥锁保护提交和元数据；暂存读取不在锁内，因此可以用同一存储打开的源去保存新文件而不自锁。打开会
  复制范围或完整字节，之后的覆盖/删除不影响快照。
- 保存期间逐块检查协程取消与大小上限，提交时再次检查存在性。`overwrite = false` 的并发保存只有一个成功，
  其余抛 `FileExistsException`；`overwrite = true` 时最后提交者生效且版本完整。

### FileLocalStorage

- `FileLocalStorage(directory, policy = FilePolicy())`，目录不能空白，已存在的路径必须是目录；首次保存时创建目录。
  目录应专用于本存储。
  每个 ID 直接对应目录下的一个文件，文件头（4096 字节块，含 magic、长度和版本化 JSON 元数据）与内容在同一
  文件中，所以头部和内容由一个 `atomicMove` 一起发布。
- 保存先在目录内写随机的点号临时文件（`.<...>`，不可能是合法 ID），扩容写入内容并校验长度、摘要和策略，
  补齐头部后再原子移动覆盖目标。取消、源异常或校验失败都会在 finally 中删除临时文件；当前不会扫描或
  清理进程异常退出遗留的点号临时文件，它们也不会被 `stat`/`open` 暴露。
- 同一实例的进程内 `Mutex` 保护提交、元数据读取和删除；读取在锁外持有打开的文件句柄快照，因此已打开的
  源不受之后覆盖/删除影响。**不支持多实例或多进程协调同一目录，也没有跨进程文件锁**；外部截断/改写文件
  会得到 `FileStorageCorruptedException`。
- Okio 文件调用是阻塞的，协程取消只在分块边界、提交前和挂起调用处检查，不能在阻塞系统调用中途抢占。
  写入使用 `sink.flush()` 与 `atomicMove`，不额外 fsync 父目录；不承诺断电后的持久性。数据不加密，依赖
  操作系统文件权限。
- 依赖 `FileSystem.SYSTEM`：JVM 与 macOS/native 已在本模块测试；浏览器等没有可用系统文件系统的平台应
  不构造它，而改用 `InMemoryFileStorage` 或禁用本地文件功能。运行时可用性没有在 JS 目标验证。

## 传输策略、Range、进度与续传

`FilePolicy` 默认值：

- 体积上限 **64 MiB**；类型白名单：`image/png`、`image/jpeg`、`image/gif`、`image/webp`、`application/pdf`、
  `text/plain`、`text/csv`、`application/json`、`application/zip`、`application/octet-stream`。
- 扩展名白名单：`png`、`jpg`、`jpeg`、`gif`、`webp`、`pdf`、`txt`、`csv`、`json`、`zip`。
- 显式拒绝类型：`text/html`、`application/xhtml+xml`、`image/svg+xml`、`application/javascript`、
  `text/javascript`、`application/x-sh`、`application/x-msdownload`、`application/x-executable`、
  `application/x-dosexec`、`application/x-msi`。
- 显式拒绝扩展名：`html`、`htm`、`xhtml`、`svg`、`js`、`mjs`、`cjs`、`sh`、`bash`、`bat`、`cmd`、`ps1`、`exe`、
  `dll`、`msi`、`com`、`scr`、`php`、`jar`。

`checkMetadata`/`check`/`checkSize` 返回 `FilePolicyViolation?`（原因加可选的 `limitBytes`），
`requireAccepted` 抛出携带结构化 `violation` 的 `FilePolicyException`。拒绝列表优先于白名单；白名单为空时拒绝
全部；构造时集合会被规范化/校验。策略只检查声明，**不替代** `FileNames.requireName`；两者都应由入口调用。
大小检查除请求的期望长度外，还在存储流式读取过程中持续执行，避免依赖不可信 `Content-Length`。

`TransferProgress(direction, transferredBytes, totalBytes)` 的 `totalBytes` 未知时明确为 null；要求非负且不超过
已知总大小。`fraction` 在总大小已知时给出 0.0–1.0（空文件完成为 1.0），总大小未知为 null；`isComplete` 仅在
已知总大小且进度相等时为 true。`TransferProgressListener` 是同步 `fun interface`，传输循环在调用方协程按块
顺序调用，回调异常传播并中止传输，耗时工作由回调实现自行安排。

`HttpRanges` 只处理 `bytes` 单区间，不依赖 HTTP 库，也不构造响应体：

- `parse(header?, totalSize)` 返回带建议 `statusCode` 的 `HttpRangeResolution`：
  `Full`（200，无 Range 或空白）、`Partial(range, contentRange)`（206，`contentLength`）、
  `Unsatisfiable(contentRange)`（416，`bytes */size`）或 `Rejected(reason)`（400，`Malformed`、`UnsupportedUnit`、
  `MultipleRanges`）。入口可按 RFC 选择忽略不可用 Range 并返回完整 200。
- `bytes=start-end` 的 end 超过文件末尾时截断到最后一字节；`bytes=start-` 到末尾；`bytes=-n` 是末尾 n 字节（n
  大于总长时取全部）。`start >= size`、`bytes=-0` 和空文件上的任何区间是 416；`bytes=5-2`、非法数字、未知单位、
  多个区间等被拒绝。负数、控制字符、非 `bytes` 单位和多区间都不会被悄悄忽略。
- 生成辅助：`request(range) -> "bytes=a-b"`、`suffixRequest(n) -> "bytes=-n"`、
  `contentRange(range, totalSize) -> "bytes a-b/total"`、`unsatisfiableContentRange(total) -> "bytes */total"`。
  本模块不处理 `If-Range` 和多区间合并。

`ResumeState(uploadId, name, contentType, totalSize?, uploadedBytes, chunkSize, checksum?, updatedAtMillis?)` 是
服务端持久化的续传元数据，JSON 可序列化并在构造时校验。`uploadedBytes` 只表示从 0 开始的连续已确认前缀；
`isComplete`/`remainingBytes`/`nextChunkRange()` 给出进度与下一次 `FileRange`（总大小未知时 `nextChunkRange()`
为 null）。`offsetStatus(offset)` 返回 `Matches`、`Behind`、`Ahead` 或 `Invalid`；`requireNextOffset(offset)`
在非 `Matches` 时抛 `ResumeOffsetMismatchException(expectedOffset, actualOffset, status)`。`Behind` 的客户端应重新
读取元数据而不是重发旧块；`Ahead` 表示不能跳过未确认的字节。本类型不保存内容或写 HTTP。

`UploadChunk(offset, bytes, checksum?)` 构造时复制字节并校验非空、非负偏移和不溢出。`UploadChunkAssembler
(maxSizeBytes, expectedSize?, expectedChecksum?)` 在内存中按偏移接受分块：

- 乱序块可接受；从 0 起无空洞的前缀由 `contiguousBytes` 给出。完全相同偏移、长度和字节的重试返回
  `UploadChunkResult.Duplicate`，不重复计入 `receivedBytes`；任何其他重叠返回
  `UploadChunkRejection.OverlapConflict`。
- 分块结束位置不得超过 `maxSizeBytes` 或声明的 `expectedSize`，否则拒绝 `ExceedsSizeLimit`；块checksum 只
  支持 `fnv1a64`，不匹配返回 `ChecksumMismatch`，其他算法返回 `UnsupportedChecksum`，被拒绝块不改变状态。
- `isComplete`/`assemble()` 要求连续前缀满足已知期望总大小；总大小未知时连续已收内容即可组装。`assemble()`
  在未完成时抛 `IllegalStateException`，最终期望摘要不符时抛 `FileChecksumMismatchException`；成功时返回一份
  新数组。`maxSizeBytes` 必须不超过 `Int.MAX_VALUE` 且默认 64 MiB。
- 组装器是同步纯内存辅助，不挂起也不观察协程取消；生产环境的大文件上传应把分块落到临时存储并只复用这些
  偏移/去重/上限规则。它不解析 HTTP、不持久化上传元数据，也不发出 `ResumeState` 或进度回调。

## 限制与未验证项

- HTTP 接入由 `kotandem-server` 的 `/files` 路由和 `kotandem-client` 的 `FileTransferClient` 提供；认证之后的
  资源归属检查由 `kotandem(fileAccess = ...)` 注入，默认只验证 Bearer。认证授权、限流、配额、病毒扫描、
  内容嗅探、加密静态存储和审计不在本模块范围；`FileStorageException` 到 HTTP 状态的映射在服务端路由中。
- 没有跨进程锁；本地存储单实例内互斥，多个实例/进程共享目录不受协调。没有后台清理历史临时文件。
- 本模块不直接提供分块上传的磁盘持久化实现；它仍只包含内存组装辅助类型。服务端路由默认只在进程内按
  `FileResumeLimits` 有界保存会话，传入 `fileResumeDirectory` 时使用 Okio 目录存储把元数据与已确认前缀写入
  磁盘并在重启后恢复；该目录没有跨进程锁，同一目录只允许单个服务实例使用，完成、取消或过期会删除文件。
- 只在 JVM 与 macOS ARM64 上编译/测试；iOS、Linux、JS 目标与浏览器运行时未验证。
  macOS ARM64 测试链接需要有效 Xcode 选择（本次使用 `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer`）。

## 验证

在仓库根目录执行（本机：macOS ARM64，JDK 17）：

```sh
./gradlew -PkoTarget=jvm checkStandards
./gradlew -PkoTarget=jvm :kotandem-file:jvmTest
./gradlew -PkoTarget=macosArm64 :kotandem-file:compileKotlinMacosArm64
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer \
  ./gradlew -PkoTarget=macosArm64 :kotandem-file:macosArm64Test
```

结果：`checkStandards` 通过；JVM `jvmTest` 8 个测试类 33 个用例通过，macOS ARM64 同样 33 个用例通过。测试覆盖
内存/本地存储的保存、打开、范围、快照、删除、策略上限、期望长度/摘要、并发、取消清理、非法路径/名称、
损坏文件检测，以及 Range、进度、续传、分块组装、校验和向量、JSON 往返和多语言文件名。
