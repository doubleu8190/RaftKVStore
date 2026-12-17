# RaftKVStore 集成测试与故障注入测试设计

## 1. 目标

验证系统在真实分布式异常下仍然满足 Raft 的核心约束：

1. **选举安全性**：同一任期最多一个 Leader；重复投票不会发生。
2. **日志匹配与 Leader Completeness**：日志冲突时能安全回退；已提交日志不会丢失或被覆盖。
3. **复制可用性**：少数节点故障/分区不影响多数派写入；恢复后自动追平。
4. **持久性**：进程崩溃、重启、日志文件/元数据损坏后能恢复已提交状态。
5. **快照安装**：落后节点通过快照追平，不会重复应用已包含在快照里的日志。
6. **成员变更**：Joint Consensus 各阶段中断后可恢复，不会形成双多数派。
7. **客户端语义**：请求超时、重定向、重发不会导致客户端永久悬挂；线性一致写入不重复提交。

## 1.1 当前实施状态

已落地进程内三节点故障测试基础设施，并纳入 Maven Failsafe：

- `ClusterElectionIT`：冷启动选主、Leader 停止/恢复、同任期投票持久化、Pre-Vote 不覆盖已投票（EL-07），以及变长节点 ID 缩短后重启恢复正确投票记录。
- `ClusterReplicationIT`：正常复制、Follower 停止后追日志。
- `ClusterFaultInjectionIT`：AppendEntries 请求/响应丢失、延迟、Follower 路由、网络分区、未提交日志冲突截断、被替换后缀按日志内容应用状态机并回失败、隔离旧 Leader 的线性一致普通 GET 拒绝旧值，以及成员变更 SYNCING 阶段的重复请求和 Leader 停止。
- `ClusterSnapshotIT`：落后节点在 Leader 压缩日志后通过 InstallSnapshot 追平，快照覆盖的待处理 SET/GET 显式失败并释放限额，Follower 快照领先时通过追加日志而非重复快照收敛。
- `PersistenceRecoveryIT`：索引文件丢失重建、commitIndex 元数据超前时安全回退、日志尾部截断恢复、NodeState 元数据损坏拒绝启动。
- `ClusterMembershipIT`：新节点加入、联合配置未提交/已提交时 Leader 中断、Joint Consensus 双多数派分区恢复。
- `ProcessClusterIT`：真实多进程冷启动、Follower/Leader 终止与重启后的已提交写入恢复。
- `DistributableCodecTest`、`ConfigValidationTest`、`ServerDuplexChannelHandlerTest`、`ClusterConcurrencyTest`：入站帧长度校验、启动配置校验、`tcpNoDelay` flush 转发与成员表并发读取。
- `FaultyTransport`：消息和节点间命令均支持丢弃、延迟、重复、双向分区，以及按日志索引阻断 AppendEntries/响应。

当前验证命令：

```bash
mvn -am -pl server test-compile \
  org.apache.maven.plugins:maven-failsafe-plugin:3.5.4:integration-test \
  org.apache.maven.plugins:maven-failsafe-plugin:3.5.4:verify -DskipTests=false
mvn test -DskipTests=false
```

真实多进程 kill/restart 已由 `ProcessClusterIT` 覆盖；日志内容破坏和长稳混沌测试仍属于后续阶段。当前进程内 Node 的停止/重启、日志尾部损坏和成员变更故障路径也已经覆盖。

## 2. 分层策略

建议按三层建设，避免一开始就只做大型黑盒测试。

### 层级 0：进程内 3 节点集成测试

位置：`server/src/test/java/cn/ttplatform/wh/integration`

- 每个 `Node` 使用独立的临时 `basePath`、独立端口。
- 直接构造 `ServerProperties`，不要依赖 `src/main/resources/A/server.properties`。
- 使用循环端口或固定测试端口；测试前置检查端口占用。
- 可以直接检查 `Node.getRole()`、`DataManager.getCommitIndex()`、`StateMachine.get()`、`StateMachine.getApplied()`。

适用：Raft 语义测试、消息级故障注入、快速回归。

### 层级 1：带故障代理的进程内测试

不修改业务代码也可以先做“代理地址”式注入：让 A/B/C 的配置指向中间代理端口，代理决定转发、丢弃、延迟、断连。更彻底的方式是引入一个可替换的节点间发送接口。

适用：分区、丢包、延迟、消息重放、半开连接。

### 层级 2：进程级/容器级故障测试

使用本机多进程或 Docker Compose 启动真实 JVM 节点。

- 本机适合崩溃/重启/杀进程测试。
- Docker Compose 适合网络分区、容器崩溃、磁盘卷恢复。
- 客户端使用 `client` 模块的 `RaftKVClient` / `AsyncRaftKVClient`。

适用：真实进程崩溃、重启、网络层故障、长稳测试。

## 3. 需要的最小测试基建

### 3.1 测试节点构建器

避免手工准备三份配置文件。建议新增测试工具类：

```java
public final class TestCluster {
    public static List<Node> startThreeNodes(Path root, int baseClientPort, int baseConnectorPort) {
        String clusterInfo = String.format(
            "A,127.0.0.1,%d,%d B,127.0.0.1,%d,%d C,127.0.0.1,%d,%d",
            baseClientPort, baseConnectorPort,
            baseClientPort + 10, baseConnectorPort + 10,
            baseClientPort + 20, baseConnectorPort + 20
        );

        Node a = startNode(root, "A", baseClientPort, baseConnectorPort, clusterInfo);
        Node b = startNode(root, "B", baseClientPort + 10, baseConnectorPort + 10, clusterInfo);
        Node c = startNode(root, "C", baseClientPort + 20, baseConnectorPort + 20, clusterInfo);

        List<Node> nodes = List.of(a, b, c);
        nodes.forEach(Node::start);
        return nodes;
    }

    private static Node startNode(Path root, String id, int clientPort, int connectorPort, String clusterInfo) {
        ServerProperties properties = new ServerProperties();
        properties.setNodeId(id);
        properties.setMode(RunMode.CLUSTER);
        properties.setHost("127.0.0.1");
        properties.setPort(clientPort);
        properties.setConnectorHost("127.0.0.1");
        properties.setConnectorPort(connectorPort);
        properties.setClusterInfo(clusterInfo);
        properties.setBase(root.resolve(id).toFile());
        properties.setMinElectionTimeout(150);
        properties.setMaxElectionTimeout(300);
        properties.setLogReplicationDelay(20);
        properties.setLogReplicationInterval(20);
        properties.setLogReplicationCoalesceInterval(10);
        properties.setSynLogFlush(true);
        properties.setSnapshotGenerateThreshold(1024 * 1024);
        return new Node(properties);
    }
}
```

注意：

- `ServerProperties` 的字段有 Lombok setter，可以直接构造。
- 测试中建议 `synLogFlush=true`，持久化测试语义更明确；异步刷盘行为可以单独用边界测试覆盖。
- `basePath` 必须每个节点独立，并用 JUnit `@TempDir` 清理。
- 等待 Leader 时轮询所有节点状态，不要只依赖固定 `Thread.sleep()`。

### 3.2 测试等待器

```java
public final class ClusterConditions {

    public static void awaitLeader(List<Node> nodes, Duration timeout) { ... }

    public static Optional<Node> leader(List<Node> nodes) {
        return nodes.stream().filter(Node::isLeader).findFirst();
    }

    public static void awaitCommitIndex(DataManager manager, int expected, Duration timeout) { ... }

    public static void awaitStateValue(StateMachine machine, String key, String expected, Duration timeout) { ... }

    public static void awaitNoLeader(List<Node> nodes, Duration timeout) { ... }
}
```

失败时输出所有节点的 role/term/commitIndex/lastLogIndex，便于定位。

### 3.3 节点级故障控制

进程内测试可以直接封装：

```java
public final class NodeFaults {
    public static void kill(List<Node> nodes, String id) { ... }
    public static Node restart(List<Node> nodes, String id, ServerProperties properties) { ... }
    public static void isolate(List<Node> nodes, String id) { ... } // 可先基于网络代理
    public static void heal(List<Node> nodes) { ... }
}
```

`GlobalContext.connector` 已抽象为可替换的 `NodeTransport`，生产环境继续使用 `Connector`，集成测试使用 `FaultyTransport`：

```java
public interface NodeTransport {
    void send(Message message, EndpointMetaData metaData);
    void send(Command command, EndpointMetaData metaData);
}
```

`FaultyTransport` 当前支持规则：

- `drop(nodeId, messageType)`
- `delay(nodeId, messageType, millis)`
- `duplicate(nodeId, messageType)`
- `partition(Set<String> left, Set<String> right)`
- `dropAppendEntriesAtOrAfter(...)` / `dropAppendEntriesResultsAtOrAfter(...)`

这些规则用于把故障精确定位到某个日志后缀，避免用永久延迟模拟故障时意外触发无关选举。

### 3.4 外部协议驱动

优先使用 `client` 模块测试：

```java
RaftKVClient client = new DefaultRaftKVClient();
client.connect("127.0.0.1", clientPort);
client.set("k", "v", 5_000);
String value = client.get("k", 5_000);
```

需要覆盖：

- 请求发送到 Follower 后的重定向。
- Leader 切换过程中的超时与重试。
- 重发请求的最终结果。
- 成员变更命令。

## 4. 核心测试矩阵

优先级：P0 是必须先补的回归测试；P1 是稳定后加入；P2 是长稳/压力类。

### 4.1 Leader 选举

| 编号 | 场景 | 层级 | 优先级 | 断言 |
|---|---|---|---|---|
| EL-01 | 3 节点冷启动 | 0 | P0 | 恰好一个 Leader；Leader 日志不为空后写入可用 |
| EL-02 | Leader 崩溃后重选 | 0/2 | P0 | 新 Leader 产生；旧 Leader 恢复后成为 Follower |
| EL-03 | 选举期间网络分区 | 1/2 | P0 | 少数派不产生 Leader；分区恢复后多数派 Leader 保留或安全切主 |
| EL-04 | 两个节点同时发起选举 | 1 | P1 | 同一任期最多一个 Leader；失败候选人在更高任期重试 |
| EL-05 | Candidate 收到更高任期消息 | 0 | P0 | 立即退回 Follower；term 持久化 |
| EL-06 | Leader 收到更高任期消息 | 0 | P0 | 退回 Follower；不能继续提交新日志 |
| EL-07 | 持久化 voteTo/term 后重启 | 0/2 | P0 | 不允许同 term 二次投票给不同候选人 |
| EL-08 | Pre-Vote 防止频繁打断 | 1 | P1 | 网络抖动不会无意义推高 term；恢复后 term 稳定 |

关键检查点：

- `Node.getTerm()`。
- `NodeState` 持久化后的 currentTerm/voteTo。
- 日志中的 `RequestVoteMessage.term/lastLogIndex/lastLogTerm`。
- `RequestVoteMessageHandler` 中 heartbeat 保护逻辑。

### 4.2 日志复制与冲突

| 编号 | 场景 | 层级 | 优先级 | 断言 |
|---|---|---|---|---|
| RC-01 | 正常复制多个 SET | 0 | P0 | 所有节点 commitIndex/applied/状态机值一致 |
| RC-02 | 丢弃第一次 AppendEntries | 1 | P0 | Leader 重发后追平 |
| RC-03 | Follower 缺失一段日志 | 1 | P0 | 通过快速匹配/回退定位正确 nextIndex，最终一致 |
| RC-04 | Follower 存在冲突未提交日志 | 1 | P0 | 冲突尾部被删除；已提交前缀不变 |
| RC-05 | 旧 Leader 分区期间写未提交日志 | 1 | P0 | 恢复后这些日志被正确截断或由多数派提交语义约束 |
| RC-06 | 延迟的旧任期 AppendEntries | 1 | P0 | Follower 拒绝旧 term；不会错误变更 leader |
| RC-07 | 延迟的旧任期投票结果 | 0/1 | P1 | Candidate/Leader 状态不被旧消息污染 |
| RC-08 | 日志批量传输边界 | 1 | P1 | `maxTransferLogs=1`、多条日志、消息分批都能收敛 |
| RC-09 | Leader 复制协程与心跳并发 | 1 | P2 | 不重复复制、不漏复制、matchIndex 单调推进 |

重点场景 RC-04 的构造方式：

1. 3 节点启动，A 成为 Leader。
2. 隔离 C。
3. A 写入若干条 SET，但只让 B 确认且暂时不让 A 提交，或直接控制发送规则延迟响应。
4. 隔离 A，让 B、C 组成新多数派并产生不同日志。
5. 恢复 A，最终检查：
   - A 上未提交冲突日志被移除。
   - B/C 上的已提交值全部存在。
   - 所有节点最终 lastLogIndex/commitIndex/applied 一致。

### 4.3 提交语义与状态机

| 编号 | 场景 | 层级 | 优先级 | 断言 |
|---|---|---|---|---|
| CS-01 | 当前任期多数派提交 | 0 | P0 | Leader/Follower commitIndex 与 applied 前进 |
| CS-02 | 旧任期日志被当前任期 No-Op 顺带提交 | 1 | P0 | 旧日志值出现在状态机 |
| CS-03 | 新 Leader 不直接提交旧任期日志 | 1 | P0 | 不能只靠旧任期 matchIndex 推进 commitIndex |
| CS-04 | applied 与 commitIndex 一致 | 0 | P0 | `applied == commitIndex`（无快照前缀差异时） |
| CS-05 | 状态机读写结果 | 0 | P0 | `get()` 返回多数派提交后的值 |
| CS-06 | Get 在追赶节点上的行为 | 1 | P1 | 追赶节点不能返回未提交/旧值导致客户端误读 |

当前 `GlobalContext.canAdvanceCommitIndex()` 已有当前任期日志保护，CS-03 必须覆盖。

### 4.4 节点宕机与重启

| 编号 | 场景 | 层级 | 优先级 | 断言 |
|---|---|---|---|---|
| CR-01 | Follower 崩溃后恢复 | 0/2 | P0 | 自动追平缺失日志，状态机一致 |
| CR-02 | Leader 崩溃后新 Leader 写入，旧 Leader 恢复 | 0/2 | P0 | 集群收敛，无提交日志丢失 |
| CR-03 | 写入返回成功前 Leader 崩溃 | 1/2 | P0 | 客户端重试最终成功；成功返回的写不能丢 |
| CR-04 | 收到日志响应后、提交前崩溃 | 1 | P0 | 重启后正确恢复 commitIndex/applied |
| CR-05 | 已提交但未 applied 时崩溃 | 0/2 | P0 | 重启后 `recoverCommittedLogs()` 回放成功 |
| CR-06 | 连续多次随机 kill/restart | 2 | P1 | 多轮后所有节点状态一致 |

### 4.5 持久化与文件异常

项目已有 mmap 的 `NodeState`、日志/索引/快照元数据，这部分很容易出隐蔽问题。

| 编号 | 场景 | 层级 | 优先级 | 断言 |
|---|---|---|---|---|
| FS-01 | 日志文件截断到合法边界 | 0 | P1 | 已覆盖：重启后从 surviving 完整记录重建索引并继续复制 |
| FS-02 | 日志文件截断到非法边界 | 0 | P1 | 启动失败或安全修复，不能静默吞掉已提交日志 |
| FS-03 | 日志索引文件丢失/损坏 | 0 | P1 | 覆盖 `DataManager.rebuildIndexFile()` |
| FS-04 | commitIndex 元数据落后于实际日志 | 0 | P0 | 重启后 commitIndex 不超过实际日志，状态机不重复应用 |
| FS-05 | commitIndex 元数据超前于实际日志 | 0 | P0 | 重启后 commitIndex 回退到安全位置，状态机不读未提交数据 |
| FS-06 | NodeState 损坏 | 0 | P1 | 已覆盖：非法空间大小拒绝启动；不允许静默接受损坏状态 |
| FS-07 | 快照文件损坏 | 0 | P1 | 安装/加载路径给出明确错误，不污染状态机 |
| FS-08 | 日志目录只读/磁盘满 | 0/2 | P2 | 明确失败或停写，不能继续声称写入成功 |

注意：不要在测试里只断言“不抛异常”，还要断言恢复后的 term、lastLogIndex、commitIndex、状态机值。

### 4.6 快照与追赶

当前快照支持生成、分块安装、增量 offset 恢复，应重点测试落后节点快照路径。

| 编号 | 场景 | 层级 | 优先级 | 断言 |
|---|---|---|---|---|
| SN-01 | Follower 日志已被 Leader 压缩 | 1 | P0 | Leader 发送快照；Follower 安装后继续复制后续日志 |
| SN-02 | 快照分块传输中断 | 1 | P0 | 首个快照分块丢失后，Leader 重传且 Follower 最终安装 |
| SN-03 | 快照 offset 响应丢失/延迟 | 1 | P1 | 已覆盖：丢失首个分块响应后 Leader 从最后确认的 offset 重传，Follower 最终仅安装有效快照 |
| SN-04 | 过期快照消息 | 1 | P1 | Follower 忽略或安全拒绝，不变更 commitIndex |
| SN-05 | 快照期间新日志继续写入 | 1 | P2 | 压缩后日志索引仍然一致 |
| SN-06 | 重启后从快照恢复状态机 | 0/2 | P0 | 状态机值来自快照 + 后续日志回放 |

建议测试中将 `snapshotGenerateThreshold` 调小，但不要小到与正常写入路径互相干扰。

### 4.7 成员变更

项目实现了 `SYNCING -> OLD_NEW -> NEW -> STABLE`，至少需要以下测试。

| 编号 | 场景 | 层级 | 优先级 | 断言 |
|---|---|---|---|---|
| MB-01 | 新节点加入并追平 | 0/2 | P0 | `SYNCING` 完成，进入 `OLD_NEW`，最终 `STABLE` |
| MB-02 | SYNCING 阶段 Leader 崩溃 | 1/2 | P0 | 已覆盖：旧配置多数派重新选举 Leader |
| MB-03 | OLD_NEW 配置日志未提交时 Leader 崩溃 | 1 | P0 | 已覆盖：旧配置安全收敛，不产生重复配置日志 |
| MB-04 | OLD_NEW 日志提交但 NEW 日志未提交时 Leader 崩溃 | 1 | P0 | 已覆盖：恢复后继续完成变更，不重复追加 OLD_NEW |
| MB-05 | NEW 阶段 Leader 崩溃 | 1 | P0 | 新配置多数派可选主 |
| MB-06 | 新节点第一次启动即加入 | 0/2 | P1 | 通过 SyncingCommand 进入集群，无空数据旧状态污染 |
| MB-07 | 成员变更期间重复 ClusterChange | 0 | P0 | 已覆盖：SYNCING 期间第二个请求失败，不破坏当前流程 |
| MB-08 | 下线节点收到旧流量 | 1 | P1 | 安全退出或拒绝，不再参与提交 |
| MB-09 | OLD_NEW 阶段分区 | 1/2 | P1 | 已覆盖：只有同时满足旧/新多数派时提交；分区恢复后旧成员完成变更 |
| MB-10 | 新节点追平前只接收心跳 | 1 | P1 | `matchComplete=false` 路径正确 |

### 4.8 网络故障矩阵

| 编号 | 故障 | 优先级 | 目标 |
|---|---|---|---|
| NW-01 | 心跳丢失 | P0 | Follower 超时后安全发起 Pre-Vote/选举 |
| NW-02 | AppendEntries 请求丢失 | P0 | Leader 重发 |
| NW-03 | AppendEntries 响应丢失 | P0 | Leader 重发，matchIndex 不回退错误 |
| NW-04 | RequestVote 请求/响应丢失 | P0 | 可重试且不重复投票 |
| NW-05 | InstallSnapshot 分块丢失 | P0 | 可重传并完成安装 |
| NW-06 | 消息乱序 | P1 | 旧 term/旧 index 消息被忽略 |
| NW-07 | 消息重复 | P0 | 幂等或安全忽略 |
| NW-08 | TCP 半开连接 | P1 | Channel 关闭后重连，不永久依赖坏连接 |
| NW-09 | 慢节点背压 | P2 | Leader 不会内存膨胀；pending 命令有上限 |

### 4.9 客户端与线性一致性

| 编号 | 场景 | 优先级 | 断言 |
|---|---|---|---|
| CL-01 | 请求发到 Follower | P0 | 重定向到 Leader 后成功 |
| CL-02 | Leader 切换期间超时 | P0 | 客户端失败或重试成功，不悬挂 |
| CL-03 | 重发已完成写 | P0 | 结果正确；如协议未提供去重 ID，至少明确允许重试语义并测试副作用 |
| CL-04 | 多客户端并发写同一 key | P1 | 最终顺序与日志顺序一致 |
| CL-05 | 客户端连接池/Leader 元数据过期 | P1 | 可重连 |
| CL-06 | addNode 超时后重试 | P1 | 不重复进入变更流程 |

## 5. 进程内核心测试示例

### 5.1 三节点基本复制

```java
public class ClusterReplicationIT {

    @TempDir
    Path root;

    List<Node> nodes;
    RaftKVClient client;

    @AfterEach
    void stop() {
        nodes.forEach(Node::stop);
    }

    @Test
    void shouldReplicateSetAndGetAcrossAllNodes() throws Exception {
        nodes = TestCluster.startThreeNodes(root, 18000, 18100);
        ClusterConditions.awaitLeader(nodes, Duration.ofSeconds(10));

        Node leader = ClusterConditions.leader(nodes).orElseThrow();
        client = new DefaultRaftKVClient();
        client.connect("127.0.0.1", leader.getProperties().getPort());

        assertTrue(client.set("user:1", "alice", 5_000));
        ClusterConditions.awaitStateValue(
            nodes.get(0).getContext().getStateMachine(), "user:1", "alice", Duration.ofSeconds(5));
        ClusterConditions.awaitStateValue(
            nodes.get(1).getContext().getStateMachine(), "user:1", "alice", Duration.ofSeconds(5));
        ClusterConditions.awaitStateValue(
            nodes.get(2).getContext().getStateMachine(), "user:1", "alice", Duration.ofSeconds(5));
    }
}
```

### 5.2 Leader 崩溃恢复

```java
@Test
void shouldElectNewLeaderAfterLeaderCrashAndCatchUpOldLeader() throws Exception {
    nodes = TestCluster.startThreeNodes(root, 18000, 18100);
    ClusterConditions.awaitLeader(nodes, Duration.ofSeconds(10));

    Node oldLeader = ClusterConditions.leader(nodes).orElseThrow();
    oldLeader.stop();

    ClusterConditions.awaitLeader(nodes, Duration.ofSeconds(10));
    Node newLeader = ClusterConditions.leader(nodes).orElseThrow();
    assertNotEquals(oldLeader.getSelfId(), newLeader.getSelfId());

    RaftKVClient client = new DefaultRaftKVClient();
    client.connect("127.0.0.1", newLeader.getProperties().getPort());
    assertTrue(client.set("restart", "ok", 5_000));

    // 根据保存的原始 properties 重新启动旧 Leader
    Node recovered = TestCluster.restartNode(oldLeader);
    ClusterConditions.awaitStateValue(
        recovered.getContext().getStateMachine(), "restart", "ok", Duration.ofSeconds(10));
}
```

### 5.3 日志冲突回归

```java
@Test
void shouldRemoveConflictingUncommittedLogsWhenOldLeaderRecovers() throws Exception {
    // 1. A 成为 Leader
    // 2. 隔离 C，A 写入 x=old，控制 A/B 确认但不立即推进提交
    // 3. 隔离 A，B/C 组成新多数派写 x=new
    // 4. 恢复 A/C
    // 5. 等待收敛
    //
    // 断言：
    // - 最终 A/B/C 状态机都有 x=new
    // - A 的未提交冲突日志被移除
    // - A/B/C lastLogIndex/commitIndex/applied 一致
}
```

具体编排取决于 `FaultyTransport` 支持的规则。第一阶段可以用网络代理端口实现；第二阶段建议重构 transport 接口。

## 6. 进程级/Docker 测试方案

### 6.1 本机多进程 harness

新增 `server/src/test/java/.../integration/process/ProcessClusterIT.java`：

1. 构建测试专用配置文件。
2. `ProcessBuilder` 启动 3 个 `server-1.0-jar-with-dependencies.jar`。
3. 标准输出写入 `target/failtest/<node>/stdout.log`。
4. 提供：
   - `start(nodeId)`
   - `kill9(nodeId)`
   - `gracefulStop(nodeId)`
   - `restart(nodeId)`
   - `deleteData(nodeId)`
   - `corruptTailOfLog(nodeId, bytes)`
5. 测试结束后无论成败都停止进程。

适合 CR/FS 场景。

### 6.2 Docker Compose 故障 harness

在现有 `docker-compose.cluster.yml` 基础上增加测试 profile：

```yaml
profiles: ["failtest"]
```

或新增 `docker-compose.failtest.yml`。

用例：

- `docker compose stop raftkv-a`：模拟优雅宕机。
- `docker kill -s KILL raftkv-a`：模拟 JVM 崩溃。
- `docker compose up -d --no-deps raftkv-a`：恢复节点。
- 使用 `tc`/`iptables`/`pumba` 注入丢包和分区。
- 挂载宿主机目录代替 named volume，便于测试后检查和破坏文件。

### 6.3 分区规则建议

- A 单独一区，B/C 一区：验证多数派可用、A 不可写。
- A/B 一区，C 一区：验证多数派可用。
- A/B/C 两两隔离：验证无 Leader，写入快速失败。
- 分区期间写请求不能返回成功。
- 分区恢复后系统必须收敛。

## 7. 混沌/长稳测试

### 7.1 随机故障脚本

维护一个确定性 seed，可复现失败。

操作集：

- 随机 kill/restart 一个节点。
- 随机分区 1-3 秒。
- 随机延迟 10-200ms。
- 随机丢包 5%-30%。
- 随机断开客户端连接。
- 随机触发成员变更。

不变量检查器在故障循环中持续采样：

- term 只增不减。
- 每个 term 的 Leader 唯一。
- 已提交日志索引单调递增。
- 任一节点 commitIndex 不小于之前观察到的多数派提交值。
- 状态机 applied 不回退。
- 客户端收到成功响应的写必须出现在最终状态。

### 7.2 压力+故障组合

1. 启动 3 节点，配置较小选举/复制间隔。
2. 客户端持续写入 key `stress:<id>`。
3. 每 N 秒注入一次故障。
4. 停止故障后要求集群在时限内收敛。
5. 对比所有节点的状态机快照。

## 8. 观测与失败输出

测试失败时必须自动 dump：

- 每个节点：`nodeId`、role、term、leaderId。
- `DataManager.getCommitIndex()`。
- `DataManager.getNextIndex()`。
- `DataManager.getIndexOfLastLog()`。
- `StateMachine.getApplied()`。
- 关键 key 的状态机值。
- 最近 200 行节点日志。
- 若是进程集群，保留 JVM dump/stdout。

建议实现 `ClusterDumper.dump(String title)`，在所有失败等待器超时时调用。

## 9. 推荐落地顺序

1. **第一批：进程内 P0**
   - `TestCluster`
   - `ClusterConditions`
   - 基本三节点复制
   - Leader/Follower 崩溃恢复
   - 基本投票安全
2. **第二批：故障代理/Transport 重构**
   - 丢包、延迟、重复、旧消息、分区
   - 覆盖 RC/NW/CS 矩阵
3. **第三批：持久化与快照**
   - 文件边界破坏
   - 重启恢复
   - 快照安装与分块失败
4. **第四批：成员变更**
   - SYNCING/OLD_NEW/NEW/STABLE 中断
5. **第五批：进程级/Docker**
   - 真实 kill、重启、文件破坏、网络分区
6. **第六批：混沌长稳**
   - 固定 seed 随机故障
   - 不变量监控

## 10. 可直接创建的任务清单

- [x] 添加 `server/src/test/java/cn/ttplatform/wh/integration/support/TestCluster`
- [x] 添加 `ClusterConditions` 等待器
- [x] 添加 `ClusterDumper`
- [x] 添加三节点复制 IT
- [x] 添加 Leader 崩溃/恢复 IT
- [x] 添加 Follower 崩溃追平 IT
- [ ] 添加同 term 唯一 Leader 与重启后不可重复投票 IT
- [ ] 添加旧任期 AppendEntries/投票结果 IT
- [x] 引入可替换 NodeTransport，实现 FaultyTransport
- [x] 添加分区、丢包、延迟、重复消息 IT
- [x] 添加日志冲突截断 IT
- [x] 添加快照分块安装/失败重试 IT
- [x] 添加日志/索引/commitIndex/NodeState 异常恢复 IT（当前覆盖索引丢失、commitIndex 超前）
- [x] 添加成员变更 SYNCING/OLD_NEW/NEW 中断 IT
- [x] 添加客户端重定向/超时/重试 IT
- [x] 添加本机多进程故障 harness
- [ ] 添加 Docker Compose fail-test profile
- [ ] 添加固定 seed 混沌测试与不变量检查器
- [ ] 在 CI 中拆分 `fast-integration` 与 `long-chaos` 两个 profile

## 11. 常见风险提示

1. 当前 `server/pom.xml` 只显式依赖 `core`，JUnit 可能来自父级或隐式传递，新增 IT 前先确认测试依赖。
2. `ServerProperties.afterConfigure()` 从字符串解析所有字段，动态 setter 构造可以绕过部分 properties 流程，但要保证测试对象字段完整。
3. 当前集群配置默认 localhost 端口，CI 里并行测试必须使用互不重叠的端口。
4. `synLogFlush=false` 时崩溃语义不等价于磁盘丢数据，持久化测试应默认同步刷盘。
5. 成员变更测试比普通复制测试更容易暴露配置转换边界，建议放在稳定网络故障测试之后。
6. 如果客户端没有写命令去重 ID，重发测试应明确区分“失败后可重试”与“成功响应后重发”的语义。
