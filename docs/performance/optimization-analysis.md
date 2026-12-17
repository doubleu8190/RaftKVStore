# RaftKVStore 性能提升分析

分析对象：`perf/performance-improvement` 分支（起点 `6b42cc0`，与 `master` 一致）。结论来自源码阅读和 [2026-12-08 性能测试报告](2026-12-08/report.md)，各项收益需要通过剖析和受控实验确认。

## 已有基线

测试使用项目自带 `ClientBenchmark` 的 blocking 模式，value 为 128 字符、1,000 个键循环覆盖、64 并发、每轮 10 万次纯写/混合或 50 万次纯读，服务端保留代码默认值和 INFO 日志。

| 负载 | 单节点吞吐 req/s | 三节点吞吐 req/s | 单节点 P99 ms | 三节点 P99 ms |
|---|---:|---:|---:|---:|
| 纯写 SET | 13,290 | 7,634 | 8.42 | 16.95 |
| 50% GET / 50% SET | 25,409 | 7,448 | 4.89 | 16.11 |
| 纯读 GET | 110,781 | 108,585 | 1.10 | 1.19 |

三节点写入吞吐约为单节点的 57%（纯写）和 29%（混合负载），主要差异来自复制合并窗口和多数派确认；纯读吞吐两种部署接近。单节点写入路径中，每条 SET 都会触发多次元数据落盘、重复编解码和热路径 INFO 日志。

## 优先级总览

| 优先级 | 方向 | 主要影响 | 主要位置 |
|---|---|---|---|
| P0 | 热路径日志降级 | 单节点写、三节点写、三节点读探针 | [GlobalContext.java:461](../../server/src/main/java/cn/ttplatform/wh/GlobalContext.java#L461)、[DataManager.java:589](../../server/src/main/java/cn/ttplatform/wh/data/DataManager.java#L589)、[Node.java:179](../../server/src/main/java/cn/ttplatform/wh/Node.java#L179) |
| P0 | Follower 同任期同 Leader 快速路径 | 三节点写与读 | [Node.java:146](../../server/src/main/java/cn/ttplatform/wh/Node.java#L146)、[AppendLogEntriesMessageHandler.java:66](../../server/src/main/java/cn/ttplatform/wh/message/handler/AppendLogEntriesMessageHandler.java#L66) |
| P0 | 读索引探针按轮合并、增量确认 | 三节点读，降低内部消息放大 | [GlobalContext.java:880](../../server/src/main/java/cn/ttplatform/wh/GlobalContext.java#L880)、[GlobalContext.java:908](../../server/src/main/java/cn/ttplatform/wh/GlobalContext.java#L908) |
| P1 | 追加-提交-应用快路径，去除重复读写与反序列化 | 单节点写、三节点写 | [SetCommandHandler.java:22](../../server/src/main/java/cn/ttplatform/wh/handler/SetCommandHandler.java#L22)、[GlobalContext.java:778](../../server/src/main/java/cn/ttplatform/wh/GlobalContext.java#L778) |
| P1 | 元数据 group commit | 单节点写、三节点 Leader 写 | [DataManager.java:472](../../server/src/main/java/cn/ttplatform/wh/data/DataManager.java#L472)、[DataManager.java:579](../../server/src/main/java/cn/ttplatform/wh/data/DataManager.java#L579) |
| P1 | 异步块缓存刷盘与淘汰路径 | 持续写入、大工作集下的尾延迟 | [PriorityFlushStrategy.java:24](../../server/src/main/java/cn/ttplatform/wh/data/support/PriorityFlushStrategy.java#L24)、[AsyncFileOperator.java:61](../../server/src/main/java/cn/ttplatform/wh/data/support/AsyncFileOperator.java#L61) |
| P2 | Netty 线程、TCP 选项、序列化缓冲池 | 纯读吞吐、P99 | [GlobalContext.java:167](../../server/src/main/java/cn/ttplatform/wh/GlobalContext.java#L167)、[ServerDuplexChannelHandler.java:32](../../server/src/main/java/cn/ttplatform/wh/support/ServerDuplexChannelHandler.java#L32)、[FixedSizeLinkedBufferPool.java:26](../../core/src/main/java/cn/ttplatform/wh/support/FixedSizeLinkedBufferPool.java#L26) |
| P2 | Client SDK 请求开销 | 压测吞吐与延迟，顺带提升真实客户端 | [DefaultRaftKVClient.java:522](../../client/src/main/java/cn/ttplatform/wh/DefaultRaftKVClient.java#L522)、[ResponseFuture.java:41](../../client/src/main/java/cn/ttplatform/wh/support/ResponseFuture.java#L41) |
| P3 | 快照与成员配置辅助结构 | 大数据集、长周期 | [DataManager.java:305](../../server/src/main/java/cn/ttplatform/wh/data/DataManager.java#L305)、[Cluster.java:213](../../server/src/main/java/cn/ttplatform/wh/group/Cluster.java#L213) |

## P0：低风险、直接减少热路径开销

### 1. 热路径 INFO 日志

每个提交推进都会打印 INFO：

- `DataManager.advanceCommitIndex` 在每次 commitIndex 前进时执行 `logger.info("commitIndex {}", commitIndex)`。
- `GlobalContext.advanceLastApplied` 在每次应用推进时执行 `logger.info("advanceLastApplied, newCommitIndex is {}.", newCommitIndex)`。
- `Node.changeToFollower` 每次执行都会打印 `node become follower in term, leaderId`。
- `ServerDuplexChannelHandler.canHandler` 对每个被重定向的请求打印 INFO。

单节点每个 SET 都会先后推进 commitIndex 和 applied，因而产生两条提交 INFO。三节点中每个 SET 复制批次的提交、每个跟随者收到的每次 AppendEntries（包括每次读探针）都会触发日志。服务端默认根日志级别为 INFO，`server/src/main/resources/A/server.properties` 同时配置了 stdout 与文件 appender。

改法：提交推进日志降到 DEBUG；角色日志只在 term、leader 或角色真正变化时打印；重定向日志降级或限频。验证：构建后对比关闭日志/降低级别前后的吞吐与 P99，并确认故障排查需要的状态变化仍有日志。

### 2. Follower 重复初始化角色与选举定时器

`AppendLogEntriesMessageHandler.process` 对每条 AppendEntries 都调用 `node.changeToFollower(...)`，即使当前已经是同任期、同 Leader 的 Follower。`Node.changeToFollower` 每次都执行：

- `persistNodeState`（同 term、同 voteTo 时已提前返回，这部分开销小）；
- `role.cancelTask()` 取消当前选举超时任务；
- `follower.setScheduledFuture(context.electionTimeoutTask())` 通过共享单线程调度器重新分配随机超时任务；
- INFO 日志。

读探针复用 AppendEntries 消息，因此三节点纯读时每个 GET 会触发两个跟随者各做一次上述操作。建议按以下顺序处理：

1. 在 `changeToFollower` 入口检测 `role.getType() == FOLLOWER && role.getTerm() == term && Objects.equals(follower.getLeaderId(), leaderId)`，只更新心跳时间和必要的投票记录后返回，跳过取消/重建定时器与日志。
2. 将该路径的日志移入实际角色转换分支。
3. 进一步可把每次消息重排选举任务改为“单一周期任务检查 lastHeartBeat 截止时间”，去掉每条 AppendEntries 对 `ScheduledThreadPoolExecutor` 的取消与重排。

选举超时语义仍需由现有选举和分区集成测试覆盖；第 3 步改动面大于前两步。

### 3. 三节点读索引按轮合并

当前每次 GET（非 localOnly）走 `GlobalContext.registerRead`：

- 每次分配唯一的 `round`，为每个投票节点构造并发送一条 AppendEntries 探针；
- 每个响应进入 `tryConfirmReads` 时遍历全部 `pendingReads`，对每条未确认读调用 `cluster.hasReplicationQuorum(...)`；该方法又对旧配置、新配置各做一次 stream 过滤计数，且 `Cluster` 方法带 `synchronized`；
- `pendingReads` 与 `pendingGetCommandMap` 对同一请求各存一份，`replyGetResult(index)` 再按 index 找命令并逐个匹配。

高并发读时，内部探针消息数约为客户端 GET 数的“投票节点数”倍，确认阶段是待确认请求数 × 节点数的重复扫描。可以保留线性一致读的既有安全性约束，改为批量轮次：

- 每个 Leader 同一时刻只保持一个未完成的读轮次，使用单调递增的轮次号；轮次进行期间到达的 GET 加入下一轮或共享本轮确认结果（只对在探针发出前已到达的读共享本轮，保证线性化点不早于请求到达）。
- 每轮向投票节点各发送一次探针；响应处理更新该轮的确认集合，达到多数派后一次性确认该轮所有请求，再对 `stateMachine.getApplied() >= index` 的请求回包。
- 以 `readRound -> ReadBatch` 的有序结构替代对全部待确认请求的反复遍历，将确认降到每个响应近似 O(节点数)，移除热路径 stream、`ArrayList` 分配和多余的 `pendingGetCommandMap` 查找。
- Follower 对纯读探针走轻量分支：只做 term/leader 检查并回带 `readRound`，跳过 `pendingLogs`、commit/applied 推进等日志复制逻辑；同时配合第 2 项避免每次探针重置选举定时器。

该方向只改变探针组织方式，仍要求多数派确认后才读，并保留 applied 下界检查。需要线性一致读测试、Leader 切换和分区场景测试覆盖。

## P1：写路径的重复工作与落盘批次

### 4. 追加、提交、应用三段重复读写

一次 SET 当前经过的重复步骤：

- `SetCommandHandler` 把 `KeyValuePair` 经 `KVEntrySerializer` 序列化成 byte[] 作为日志内容。
- `pendingLog` 写出日志与索引，并更新 mmap 元数据。
- 单节点 `SetCommandHandler` 随即调用 `canAdvanceCommitIndex(index, term)`，该方法通过 `dataManager.getLog(newCommitIndex)` 再把刚追加的日志读出来。
- `advanceLastApplied` 调用 `dataManager.range(applied + 1, newCommitIndex + 1)`，`AsyncLogFile.loadLogsIntoList` 逐字段调用 `fileOperator.getInt/get`，每个字段加一次 Block 监视器锁并按需组 byte[]。
- `applyLog` → `replySetResult` 对同一份日志字节再执行一次 `KVEntrySerializer.deserialize`，然后才写入状态机并构造响应。

可做：

- 在追加阶段保留刚写入的 `Log` 对象（含已序列化 command 字节；可同时缓存解析好的 `KeyValuePair`），以有界结构按 index 保存到应用完成；`canAdvanceCommitIndex` 单节点路径直接使用该对象判断，`range` 应用时优先取缓存条目，未命中再回退到文件读取。
- `replySetResult` 优先使用缓存中的 `KeyValuePair`，省去一次 protostuff 反序列化；未命中时仍从日志字节反序列化，保持日志作为状态机输入的权威来源。
- 批量提交时一次构造 Log 列表并一次推进 applied，减少 `advanceLastApplied` 调用次数和逐条分配。
- 日志读取按连续区间一次复制到缓冲区再解析，替代每字段一次同步调用。

收益集中在每条写请求的 CPU、分配和锁次数；对单节点和 Leader 都有效。风险点是缓存必须随日志截断、快照安装、启动恢复失效，并保留已提交日志优先于待处理请求的语义。

### 5. 元数据 force 的 group commit

默认 `synLogFlush=false` 时日志内容写入异步块缓存，但日志元数据区域仍是 mmap + `force()`：

- `DataManager.appendDurably` 每次追加日志后执行 `logFileMetadataRegion.recordLastIndex` 与 `force()`。
- `advanceCommitIndex` 每次提交推进后执行 `recordCommitIndex` 与 `force()`。
- Follower `pendingLogs` 每个 AppendEntries 批次追加后 force 一次；若同时推进 commit，再 force 一次。
- 单节点 SET 在一次请求内完成追加与提交，因而每条 SET 触发两次 mmap force。

三节点 Leader 已通过 `logReplicationCoalescing` 把 10ms 窗口内的 SET 合并成一次复制，但每个 SET 到达时仍各自追加并 force 元数据。可引入 group commit：

- Leader 在合并窗口内收集待追加 SET，批量追加日志/索引后执行一次元数据 `force()`，再进入复制；客户端响应仍在对应日志提交并应用后返回。
- 单节点可把追加、提交的元数据更新合并为一次 force，再按 index 批量应用和回包。没有并发请求时保留当前单条直通路径，避免无谓等待。
- Follower 把批次内追加与提交的元数据更新合并到批次结束的一次 force。

这涉及持久化与响应边界：现有实现要求 force 完成后才认为追加/提交持久，group commit 应保持“调用方收到成功或提交推进之前元数据已 force”的顺序，只合并同一窗口内的多次 force。需要断电/崩溃恢复测试和既有 `integration` 用例验证。若未来允许异步元数据持久化，应作为明确的持久性配置项处理。

### 6. 异步块存储与刷盘器（持续写入的关键风险）

当前异步存储层的几个事实：

- 代码默认值为 `blockSize=4096` 字节、`blockCacheSize=65536` 个块、`blockFlushInterval` 在配置文件 A/B/C 中为 500ms；README 写的 4MB/50 与代码默认值不一致，需要同步修正。
- `PriorityFlushStrategy` 为每个异步文件创建一个单线程定时器，每个周期只 `pollFirst()` 一个块并调用 `block.flush()`；一次 tick 最多刷一个块。
- `Block.flush()` 先写整块，再执行 `fileChannel.force(true)`。
- `AsyncLogFile.append` / `AsyncLogIndexFile.append` 对每个 int/long 字段调用 `appendInt`/`appendLong`，每次写入都调用 `flushStrategy.flush(block)`（对 `TreeSet` 加锁并按 offset 排序去重）；`Block.put*` 与 `Block.get*` 都是 `synchronized`。
- 块缓存满时，`AsyncFileOperator.addBlock` 在核心线程上同步 `removed.flush()`，即写块加 `force(true)`。

现有每轮 10 万次 SET 的日志量仍在块缓存容量内，计时在服务端停止前结束，停止时 `close` 才执行 `synFlushAll` 刷出剩余脏块，因此当前基线没有覆盖缓存被填满后的淘汰风暴。持续写入超过缓存容量后，刷盘速率受每 tick 一块限制，LRU 淘汰会把写块和 force 同步带回处理请求的核心线程，形成吞吐骤降和长尾。

改法建议按收益和风险排序：

1. 每次追加或每批追加只将涉及的块入队一次，避免每字段反复进 `TreeSet`；块内字段写入尽量合并为一次缓冲区写入，减少 `synchronized` 次数。
2. 刷盘线程每个周期在时间预算内尽可能多刷脏块，把连续脏块合并为较大顺序写，并按批次做一次 force；避免每个小块执行 `force(true)`。
3. 淘汰块时把刷盘交给后台线程，缓存池用配额或信号量做背压；块在落盘前不得回收复用。
4. 评估增大块大小（例如 64KB 到 1MB）并匹配调整缓存块数，降低块管理、锁和元数据开销。

需要新增持续写入基准（例如 1 到 2 分钟纯写、工作集明显超过块缓存容量），同时观察吞吐随时间、direct memory、RSS 和 P99；这是与现有短期基线差异最大的一项。

## P2：线程模型、网络与客户端

### 7. Netty 线程与 TCP 选项

- 应用核心执行器固定单线程（`GlobalContext` 构造），所有 Raft 状态和处理器逻辑串行；Netty worker 默认 1 个线程，同时承担所有连接的解码、编码与写出。纯读路径需要先经 worker 解码，再交给核心线程处理并调用回包，最后由 worker 编码写出，两个单线程都可能是 110k req/s 附近的瓶颈。
- `tcpNoDelay` 默认 `false`。此时 `ServerDuplexChannelHandler` 为每个客户端连接创建 `LazyFlushStrategy`，每个连接都有一个 50ms 周期的定时 flush 检查。节点间 `Connector` 已强制 `TCP_NODELAY=true`。将客户端侧 `tcpNoDelay` 设为 `true` 可绕过 lazy flush 映射和定时器，并避免小响应等待 Nagle/定时刷出；代价是小包合并收益消失，需要实测。
- 可先用配置实验评估 `workerThreads=2/4` 与 `tcpNoDelay=true`，再用 JFR/async-profiler 确认 core 线程与 worker 线程的 CPU 占用、锁竞争和 syscall 分布，决定是否需要把只读确认后的回包工作从核心线程移出，或增加 worker 线程数。Raft 状态写入仍应保持单线程串行。

### 8. 序列化缓冲池与网络编解码

- `FixedSizeLinkedBufferPool` 默认 16 个 `LinkedBuffer`，`allocate` 空池时 `poll(100ms)`、`recycle` 满池时 `offer(100ms)`，并发解码/编码时存在最长 100ms 的阻塞等待和超时后分配。改为非阻塞的有界池、按线程归属或按消息大小复用；为 protostuff 序列化预分配合适容量，减少扩容复制。
- 请求 ID 使用 36 字符 UUID 文本，出现在请求、日志关联结构和响应中。若协议兼容性允许，可缩短 ID 或改为二进制 ID，同时降低序列化体积和字符串分配。
- 消息编解码位于 Netty pipeline，可在 worker 线程侧对 `ByteBuf` 复用和批量写出做 profile 后优化；当前 `DistributableCodec.decode` 会复制到 `ByteBuffer` 做反序列化，`AbstractDistributableSerializer.serialize` 经 `ByteBufOutputStream` 输出。这里的收益需要先确认其在火焰图中的占比。

### 9. Client SDK 开销

压测耗时覆盖客户端 SDK，因此客户端开销会限制吞吐读数：

- `DefaultRaftKVClient.newId()` 每个请求执行 `UUID.randomUUID().toString()`，包含安全随机数与字符串构造。可换成线程本地计数器加节点前缀的轻量 ID 生成器。
- `ResponseFuture.create` 对每个带超时的请求调用 `orTimeout`，在共享 Delayer 上注册定时任务；同步 API 随后又用 `get(timeout, unit)` 等待同一个超时，形成两套超时。同步调用可只保留 `get(timeout)`，异步调用保留 `orTimeout`。
- 客户端 `pendingRequests`、`pendingCommands` 每个请求做两次 ConcurrentHashMap 写入和删除，可考虑合并为一个待处理条目对象；阻塞模式为每个请求创建工作线程池和延迟样本记录，评估其对目标吞吐的占比。

## P3：低优先级或需要独立设计的方向

### 10. 快照与日志清理

快照在总日志大小超过默认 100MiB 后触发。`GenerateSnapshotTask` 在子任务线程序列化完整状态，期间状态机进入 generating，写入进入 `tempBuffer`，每次 GET 增加一次 `generating`/`tempBuffer.containsKey` 判断；快照完成后 `DataManager.completeBuildingSnapshot` 会关闭旧文件、创建新日志与索引、通过 `transferTo` 复制快照边界后的后缀，并调用 `rebuildIndexFile` 扫描复制后缀重建索引。大状态或写入突发时，这部分会带来额外 CPU、磁盘写和内存占用。

可评估：基于已有索引元数据保留后缀索引，避免从头扫描重建；增量或并行快照；统计快照生成耗时与期间写入延迟，确认是否在目标工作负载中值得投入。当前基线每轮仅数秒到十几秒，快照基本不触发，优先级低于前述写路径。

### 11. 集群元数据辅助计算

`Cluster.getNewCommitIndexFrom` 每次复制结果都新建 `ArrayList` 并 `Collections.sort` 全部跟随者；`getAllEndpointExceptSelf` 每次读探针、每次复制轮次都新建列表；`Cluster` 的全部查询方法都带 `synchronized`，而主要调用发生在单线程核心执行器。对于固定三节点收益有限，可在节点选举变化时缓存 endpoint 列表，并改为维护排序后的 matchIndex 数组或对 2 个跟随者直接取最大值。三节点以上或成员频繁变化时收益更明显。

## 建议的推进顺序与验证方法

1. 先做基线扩展：用 async-profiler 或 JFR 分别采集单节点/三节点在 64 并发纯写、混合、纯读下的 CPU 火焰图、分配与 syscall（write、fsync、fdatasync）；把客户端与服务端分开统计 CPU。补一组持续写入（工作集超过块缓存容量）的基线，当前报告结果只代表短期内未被淘汰路径。
2. 第一批改动：热路径 INFO 日志降级 → Follower 同任期同 Leader 快速路径。两项改动小、影响面清晰，先用 A/B 日志级别与角色状态测试确认。
3. 第二批：三节点读索引按轮合并和增量确认，配合 P0 的探针轻量处理；以集群纯读吞吐、P99、内部消息数与线程 CPU 验证。
4. 第三批：写路径快路径（缓存最近日志与 KVEntry、避免重复读盘/反序列化）和元数据 group commit；逐项测量单节点与集群纯写、混合负载，重点验证提交与响应顺序。
5. 第四批：块刷盘器与淘汰路径、缓冲池/线程/TCP 配置实验、客户端 ID 与超时开销。每一项都单独提交并保留前后数据。
6. 所有改动执行完整单元测试、集成测试与故障恢复场景；读索引和选举定时器改动需要覆盖 Leader 切换、网络分区、读线性一致性；group commit 与块刷盘改动需要覆盖崩溃恢复、日志截断、快照安装和 durable 边界。
