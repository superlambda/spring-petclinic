# Week 2 验收记录

日期：2026-11-30  
环境：Docker Desktop Kubernetes v1.36.4，namespace `petclinic`；应用 `petclinic:v13`，下游 `petclinic:v3`。  
实验依据：`docs/setup.md` 4.6–4.19。

## 验证结果

| 能力 | 证据 | 结论 |
|---|---|---|
| Resources requests/limits | 4.6 | requests 250m/512Mi，limits 2/1Gi；轻负载无 throttling |
| HPA | 4.9 | 1 → 5 → 1；CPU 630%/70%；maxReplicas 5 是上限 |
| RollingUpdate / rollback | 4.10 | revision 5 → 6 → 7；镜像 dev → v2 → dev；回滚恢复旧 ReplicaSet |
| Circuit Breaker | 4.11 | CLOSED → OPEN → HALF_OPEN → CLOSED |
| Timeout | 4.12 | 2s slow → 1s read timeout → OPEN |
| Slow-call | 4.13 | 5 次 2s 成功慢调用 → slowCallRate 100% → OPEN |
| Retry + jitter | 4.14 | 3 次尝试，500ms 指数退避 ×2，jitter A/B |
| Retry + CB 叠加 | 4.15 | 每次重试计入窗口；CallNotPermitted 截断 |
| Bulkhead | 4.16 | 2 并发，快速拒绝，CB 忽略 BulkheadFullException |
| RateLimiter | 4.17 | 2 次/秒，事件订阅开关 |
| Graceful Degradation | 4.18 | cache/default 两级兜底，source/degraded 字段 |
| 级联故障 | 4.19 | 1200+ 请求，canary `/owners/1` 13–15ms，无级联；修复 fallback 并发 500 |

## 六个验收问题

### 1. Kubernetes 如何应对流量突增？

**一句话**：K8s 本身不“感知流量”；它靠 Deployment 的期望副本数 + HPA 按指标调整副本，再由 Service 把流量分到多个 Pod。

**机制**：

- HPA 是一个控制循环，默认每 15 秒从 metrics-server 读取指标。
- 对 CPU 利用率，先算 `当前 CPU / request`，再和目标（70%）比较：
  `desiredReplicas = ceil(currentReplicas × currentUtilization / targetUtilization)`。
- HPA 更新 Deployment 的 `spec.replicas`；Deployment 创建新 ReplicaSet/Pod；新 Pod 通过 readinessProbe 后才加入 Service Endpoints。
- Service 用 kube-proxy/iptables 或 IPVS 做四层负载均衡。
- 缩容有稳定窗口（默认 300 秒），避免指标抖动导致频繁扩缩。

**本项目证据**（4.9）：

- 50 个 worker 打 `/owners?lastName=`，1 → 4 → 5 副本。
- 5 副本时 CPU 约 630%/70%，`ScalingLimited TooManyReplicas`，说明 maxReplicas=5 是上限。
- 负载结束后 CPU 回落，5 副本保持约 5 分钟，随后缩回 1。

**边界**：

- HPA 看指标，不看队列长度/延迟；CPU 型 HPA 对 I/O-bound 服务不一定合适。
- 扩容有延迟：metrics 15s + Pod 启动 + readiness；突发流量需要缓冲/限流/降级兜底。
- `maxReplicas` 和节点容量是硬上限；request 设置决定利用率分母，request 太小会导致 HPA 过早打满。
- 单节点实验无法验证多节点调度和节点故障。

### 2. HPA 如何决定是否扩容？

**一句话**：比较“当前指标 / 目标指标”，按比例算期望副本数，再受 min/max、容差和稳定窗口约束。

**机制**：

- 默认 15 秒一个周期；metrics-server 提供当前指标。
- CPU 目标 70%，相对 request 250m，即 175m。
- 例：1 副本、当前 630%，`ceil(1 × 630 / 70) = 9`，被 `maxReplicas=5` 截到 5。
- 多个指标时取“需要副本数最多”的那个。
- 默认 10% 容差：在目标附近不扩缩；缩容还有 300 秒稳定窗口。
- HPA 只改 `spec.replicas`；真正创建 Pod 的是 Deployment/ReplicaSet。

**本项目证据**（4.9）：

- 1 → 4 → 5；CPU 630%；`ScalingLimited TooManyReplicas`；缩容回 1。

**边界**：

- 没有 metrics-server，HPA 显示 `<unknown>`，不会扩。
- HPA 不感知下游延迟/错误率；这些要用 custom/external metrics 或 KEDA。
- 扩容不是瞬间的；对秒级突发，限流/降级比 HPA 更快。
- HPA 接管 replicas 后，不要再 apply 带 `replicas: 1` 的 Deployment manifest。

### 3. Readiness Probe 和 Liveness Probe 有什么区别？

**一句话**：Readiness 决定“现在能不能接流量”，失败只摘流量不重启；Liveness 决定“进程是不是还活着”，失败会重启容器。

**机制**：

- startupProbe：启动阶段先跑，成功后 liveness/readiness 才开始；避免慢启动被 liveness 误杀。
- readinessProbe：失败 → Pod 从 Service Endpoints 移除，不重启；恢复后重新加入。
- livenessProbe：失败 → kubelet 重启容器（按 restartPolicy）；适合死锁/卡死。
- 本应用：startup/liveness 用 `/livez`；readiness 用 `/readyz`，包含 `db`；liveness 不包含数据库。
- 优雅关闭：`terminationGracePeriodSeconds=40`，应用 `server.shutdown=graceful`，30 秒超时。

**本项目证据**：

- 4.3 Phase 2：`/readyz` 包含 db；4.4 自愈：删 Pod 由 ReplicaSet 补齐，`kill 1` 原地重启。
- 4.10 RollingUpdate：新 Pod ready 后才替换旧 Pod。

**边界/易错点**：

- 不要把“下游/DB 故障”放进 liveness；否则依赖故障会导致所有 Pod 一起重启，放大故障。
- readiness 依赖太多会让服务在依赖故障时全部摘流量；要区分“自己坏了”和“依赖坏了”。
- liveness 要轻量、无外部依赖；readiness 可以检查关键依赖。
- 探针的 `initialDelaySeconds`/`periodSeconds`/`failureThreshold` 要和应用启动时间匹配。

### 4. Circuit Breaker 和 Bulkhead 如何防止级联故障？

**一句话**：Circuit Breaker 在下游持续失败/变慢时“快速失败”，不再把请求送过去；Bulkhead 限制“同时最多几个请求”占用调用方资源；一个管时间维度，一个管并发维度。

**级联是怎么发生的**：

```text
下游变慢
  → 调用方线程被占住
    → 调用方线程池/连接池耗尽
      → 调用方其他接口也变慢/失败
        → 上游继续重试/堆积
          → 故障扩散
```

**Circuit Breaker**：

- CLOSED：正常调用，统计失败率和慢调用率。
- 失败率 ≥50%（最少 5 次）或慢调用率 ≥50%（慢阈值 1s）→ OPEN。
- OPEN：直接抛 `CallNotPermittedException`，不再打下游；等 10 秒。
- HALF_OPEN：放行 3 个探针；成功且快 → CLOSED；慢/失败 → OPEN。
- 效果：把“等 2 秒再失败”变成“10ms 快速失败”，保护调用方线程。

**Bulkhead**：

- 信号量最多 2 个并发许可，`max-wait-duration=0`。
- 第 3 个并发请求立刻 `BulkheadFullException`，调用方线程马上释放。
- CircuitBreaker 忽略这个异常，因为它是“我们主动限流”，不是下游故障。
- 效果：不管下游多慢，同时只有 2 个线程被占住；其他接口仍有线程可用。

**协同**：

- Timeout：给每次调用设上限（read 3s）。
- Retry：只重试瞬时 5xx，且最多 3 次；不重试超时/限流/舱壁拒绝。
- RateLimiter：限制每秒总调用数（2/s）。
- Degradation：CB 打开后返回缓存/默认值，用户仍拿到数据。

**本项目证据**：

- 4.11：CLOSED → OPEN → HALF_OPEN → CLOSED。
- 4.16：4 个并发 `slow`，2 个约 0.98s 成功，2 个约 26ms 被舱壁拒绝；CB `failedCalls=0`。
- 4.19：1200+ 请求只有 7–8 次真正打到 2s 下游；canary `/owners/1` 保持 13–15ms；CPU 116m、线程 33。

**边界**：

- CB/Bulkhead 是进程内的，每个 Pod 一套；多副本时状态不共享。
- CB 打开不修复下游，只保护调用方；下游恢复后需要 HALF_OPEN 探针。
- Bulkhead 太小会误拒正常流量；要结合下游容量和 SLO 调。
- CB 的失败率/慢调用率阈值要按业务容忍度调，不能照搬 demo。

### 5. Graceful Degradation 和 Circuit Breaker 分别解决什么问题？

**一句话**：Circuit Breaker 决定“要不要继续调用下游”，Graceful Degradation 决定“不能调用下游时返回什么给用户”。

**Circuit Breaker**：

- 解决“调用方被下游拖死”的问题。
- 输出是“快速失败”，本身没有业务数据。
- 状态机：CLOSED / OPEN / HALF_OPEN。

**Graceful Degradation**：

- 解决“下游不可用时，用户还能不能用”的问题。
- 输出是“可用数据 + 降级标记”：
  - 同 mode 的最近成功缓存（≤5 分钟）；
  - 没有缓存/过期 → 安全默认值；
  - 始终带 `degraded=true`、`source`、`error`、`cause`、`circuit`。
- 效果：`mode=slow` 平时 2s，降级时 10ms 返回缓存；`mode=error` 没有缓存，返回默认值。

**两者怎么配合**：

```text
CB OPEN
  → 请求不再打下游
    → fallback 读缓存/默认值
      → 用户拿到 200 + degraded=true
```

没有 CB，降级仍然工作，但每个请求都要等 timeout/重试，浪费线程；没有降级，CB 只能返回一个没有业务数据的错误。

**本项目证据**：

- 4.18：旧 fallback 只有 `status=degraded` + 错误元数据，没有 `data`；新 fallback 返回 `source=cache` / `source=default`，`ageMs` 3426/1416，`slow` 从 2s 变 10ms。
- 4.19：CB OPEN + 降级缓存，1200+ 请求全部 200；canary 不受影响。

**边界/取舍**：

- HTTP 200 + `degraded=true` 让调用方能继续，但会掩盖故障；SLI 必须单独统计 `degraded=true` / `source=cache|default`。
- 缓存必须有 `max-stale`；没有上限的缓存会变成永久真相。
- 默认值必须业务安全（空列表/关闭状态），不能编造数据。
- 缓存是 per-Pod 的；HPA 新 Pod 冷启动，降级可能先走 default。
- fallback 必须是 public（4.19 的 500 就是包级私有 fallback 的反射竞态）。

### 6. 如何在尽量不影响服务的情况下发布新版本？

**一句话**：用 RollingUpdate 逐步替换 Pod，配合 readinessProbe、maxUnavailable/maxSurge、优雅关闭和回滚；更高要求用蓝绿或金丝雀。

**RollingUpdate**：

- Deployment 创建新 ReplicaSet，逐步扩新 Pod、缩旧 Pod。
- `maxUnavailable` 控制最多几个旧 Pod 不可用；`maxSurge` 控制最多多建几个新 Pod。
- 新 Pod 通过 readinessProbe 后才接流量；旧 Pod 收到 SIGTERM 后优雅关闭，等在途请求完成。
- 出问题用 `kubectl rollout undo` 回滚到上一个 ReplicaSet。

**本项目证据**（4.10）：

- revision 5 → 6 → 7；镜像 dev → v2 → dev；新 Pod ready 后才替换旧 Pod；回滚恢复旧 ReplicaSet。
- 4.19 实验期间 HPA 暂停；恢复 HPA 后，发布时要避免 apply 带 `replicas: 1` 的 manifest，否则会和 HPA 竞争。

**蓝绿**：

- 两套完整环境；切换 Service selector/Ingress 流量；回滚快；成本翻倍。

**金丝雀**：

- 先给新版本 1%/5% 流量；观察错误率、延迟、降级比例；逐步放量；异常就回滚。
- 需要流量拆分（Ingress/Service Mesh）和可靠指标。

**数据库变更**：

- 滚动发布期间新旧 Pod 同时存在；schema 变更要向后兼容（expand/contract），不能先删列/改类型。

**边界**：

- 单节点实验无法验证多可用区/节点故障。
- RollingUpdate 不能防坏数据迁移；蓝绿/金丝雀需要额外基础设施。
- 优雅关闭要配合 `terminationGracePeriodSeconds` 和 readiness，否则仍可能丢请求。

## 自评

- 能独立解释并复现 Week 2 的 12 项动手内容。
- 最需要补的是：多副本下的熔断/缓存一致性、生产级金丝雀/蓝绿、基于 SLO 的发布门禁。
- 单节点、单副本是主要局限；HPA 恢复后要重新观察。

## 下一步

Week 3：Prometheus/Grafana/OpenTelemetry/SLO。  
优先把 4.18/4.19 的 `degraded=true`、`source=cache|default`、CB 状态、p99 延迟接成指标，避免“降级 200”被 SLI 算成成功。
