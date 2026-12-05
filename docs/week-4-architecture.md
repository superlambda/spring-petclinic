# Week 4 架构与可靠性：运行时架构与单点故障分析

日期：2026-12-03（基线）；2026-12-05 补充 4.28  
环境：Docker Desktop Kubernetes v1.36.4，单节点 `desktop-control-plane`；namespace `petclinic` / `monitoring`；应用与 downstream 均为 `petclinic:v17`；HPA `cpu: 1%/70%`，1–5 副本；监控栈 Prometheus v3.16.0、Grafana 13.3.2、Jaeger v1、OTel Collector 0.166.0。  
依据：`docs/setup.md` 4.1–4.26、`docs/week-3-incident.md`、`k8s/` 下的 manifest，以及 2026-12-03 的只读运行状态。

> 本文完成 Week 4 的第 1–4 章：架构图、SPOF 清单、故障传播与检测盲区、故障场景与恢复策略。第 5–9 章（容量与扩缩容、监控与告警要求、部署与回滚、PRR、ADR）在 4.29–4.33 逐段补充。

## 一句话总结

这套实验环境几乎每一层都是单点；4.27 的目的不是“消灭所有单点”，而是按影响面、数据丢失和检测可见性排序，分清哪些是单节点实验可接受的，哪些是上生产前必须补的。

一个类比：这栋楼只有一部电梯、一台发电机、一个门禁。先画出“哪根线一断全楼黑”，再决定先装哪台备用发电机，而不是给每个灯泡都配 UPS。

---

## 1. 范围、基线与方法

### 1.1 目标与非目标

**目标**

- 从 manifest 和运行状态还原完整运行时拓扑，形成一张可讨论的架构图。
- 识别单点故障（SPOF），给出影响、检测信号、恢复手段和 RTO/RPO 初估。
- 区分“单节点实验可接受”和“生产前必须修”，为后续故障场景、PRR 和 ADR 提供输入。

**非目标**

- 不在本文修任何问题；改进项进入 4.28–4.33。
- 不验证多节点、多可用区、真正的高可用；单节点环境做不到。
- 不引入新组件或改代码；本文只做只读分析。

**边界**

- 单节点 Docker Desktop；NodePort 未发布到 macOS 宿主；UI 全部靠 `kubectl port-forward`。
- 熔断器、限流器、舱壁、降级缓存都在进程内，按 Pod 隔离。
- Prometheus/Grafana 用 local-path RWO PVC；Jaeger 用内存存储。
- 没有 Alertmanager、没有 Service Mesh、没有外部合成探针。

### 1.2 运行基线

| 项 | 值 | 说明 |
|---|---|---|
| Git | `cloude-native-sre-v3`，HEAD `87dbe6a`，工作区干净 | 2026-12-03 只读确认 |
| 集群 | Docker Desktop v1.36.4，1 节点 `desktop-control-plane` | 控制面、应用、监控同机 |
| 应用 | `petclinic:v17`，1 副本 | requests 250m/512Mi，limits 2 CPU/1Gi |
| downstream | `petclinic:v17`，1 副本 | 与应用同镜像，`SPRING_APPLICATION_NAME` 覆盖服务名 |
| 数据库 | `demo-db`，Postgres 18.4，1 副本 | 无 PVC、无 requests/limits、无备份 |
| HPA | `cpu: 1%/70%`，1–5 副本，当前 1 | 只有 CPU 指标，没有 behavior 策略 |
| Prometheus | v3.16.0，1 副本，`strategy: Recreate` | PVC 2Gi RWO，保留 2 天 |
| Grafana | 13.3.2，1 副本，`strategy: Recreate` | PVC 1Gi RWO；dashboard 由 ConfigMap 供给 |
| Jaeger | v1 all-in-one，1 副本，`strategy: Recreate` | 内存存储，无 PVC |
| OTel Collector | 0.166.0，1 副本 | OTLP 4317/4318，batch 后导出 Jaeger |
| 入口 | 应用 NodePort 32260；监控全部 ClusterIP | NodePort 在 macOS 宿主不可达；UI 用 port-forward |
| 运行时 | 无 firing 告警；熔断 `closed`；`/demo/call` 速率 0 | 8080/9090/3000/16686 均在监听 |

Prometheus 当前 Pod 有 6 次重启，集中在 2026-12-01 15:54–15:57，Last State 为 `Terminated / Error / exit code 1`；与 4.23 记录的 TSDB 文件锁和 `Recreate` 切换吻合。当前已稳定 2d5h。

### 1.3 方法与判定标准

本文把满足以下任一条件的组件视为 SPOF：

1. **无冗余**：单副本、单节点、单实例。
2. **无自动恢复**：故障后需要人工介入，控制器无法自行拉起。
3. **无持久化/备份**：数据随进程、容器或节点消失，且无法恢复。
4. **检测不可见**：故障时监控 target 消失、现有告警不响，或只能靠人发现。

严重级别：

| 级别 | 定义 | 例子 |
|---|---|---|
| S1 | 整站不可用，或业务数据不可恢复 | 节点故障、DB 无持久化、告警链完全失效 |
| S2 | 核心功能降级、可观测性整体失效，或恢复需人工 | downstream 单副本、Prometheus 单副本 |
| S3 | 访问或运维不便，不影响业务 | Grafana/Jaeger 单副本、port-forward 断开 |

RTO/RPO 口径：

- **RTO**：从故障注入到用户可见恢复的时间。
- **RPO**：可接受的数据丢失窗口；本文按当前实验环境的能力给初估，不是承诺值。

一个重要的判断原则：**“单副本”不等于 S1**。downstream 虽然只有 1 副本，但应用侧有熔断和降级，影响被限制在 `/demo/call`，所以是 S2；DB 只有 1 副本，但它在所有业务请求的关键路径上，且没有持久化，所以是 S1。

---

## 2. 架构图

### 2.1 运行时拓扑

实线 = 请求/数据路径；虚线 = 遥测/控制；⚠ = 单副本或无冗余；红色 = 数据丢失 + 整站影响。

```mermaid
flowchart TB
  subgraph HOST["macOS 宿主机"]
    U["浏览器 / curl / kubectl"]
    PF["kubectl port-forward<br/>8080 / 9090 / 3000 / 16686"]
  end

  subgraph NODE["Kubernetes 单节点 desktop-control-plane（最大故障域）"]
    subgraph APPNS["namespace petclinic"]
      SVC_APP["Service petclinic<br/>NodePort 32260（宿主不可达）"]
      APP["⚠ Deployment petclinic<br/>1 副本 / HPA 1–5<br/>250m–2 CPU / 512Mi–1Gi"]
      SVC_DS["Service petclinic-downstream<br/>ClusterIP :80"]
      DS["⚠ Deployment petclinic-downstream<br/>1 副本"]
      SVC_DB["Service demo-db<br/>ClusterIP :5432"]
      DB["⚠ Deployment demo-db<br/>Postgres 18.4 / 1 副本<br/>无 PVC / 无 requests"]
      HPA["HPA petclinic<br/>CPU 70%"]
      SEC["Secret demo-db"]
    end

    subgraph MONNS["namespace monitoring"]
      PROM["⚠ Prometheus v3.16.0<br/>1 副本 / Recreate<br/>PVC 2Gi RWO / 保留 2d"]
      GRAF["⚠ Grafana 13.3.2<br/>1 副本 / Recreate<br/>PVC 1Gi RWO"]
      OTEL["⚠ OTel Collector 0.166.0<br/>1 副本"]
      JAEG["⚠ Jaeger v1<br/>1 副本 / 内存存储"]
    end

    subgraph SYSNS["namespace kube-system"]
      MS["⚠ metrics-server<br/>1 副本"]
    end
  end

  U --> PF
  PF -->|"8080"| SVC_APP
  PF -->|"9090"| PROM
  PF -->|"3000"| GRAF
  PF -->|"16686"| JAEG
  SVC_APP --> APP
  APP -->|"HTTP /demo/downstream<br/>Retry → CB → RateLimiter → Bulkhead"| SVC_DS
  SVC_DS --> DS
  APP -->|"JDBC"| SVC_DB
  DS -->|"JDBC / readiness"| SVC_DB
  SVC_DB --> DB
  SEC -.->|"凭据"| DB
  HPA -.->|"scale"| APP
  MS -.->|"metrics API"| HPA
  APP -.->|"OTLP 4318"| OTEL
  DS -.->|"OTLP 4318"| OTEL
  OTEL -->|"OTLP gRPC 4317"| JAEG
  PROM -->|"scrape /actuator/prometheus<br/>仅 ready + app=petclinic"| APP
  GRAF -->|"PromQL"| PROM

  classDef spof fill:#fde2e2,stroke:#c0392b,stroke-width:2px,color:#000;
  classDef single fill:#fff4d6,stroke:#d68910,stroke-width:1px,color:#000;
  class DB spof;
  class APP,DS,PROM,GRAF,OTEL,JAEG,MS single;
```

**读图要点**

1. **三个命名空间都在同一个节点上**：`petclinic`、`monitoring`、`kube-system` 共享同一个故障域。节点一停，应用、数据库、Prometheus、Grafana 一起停。
2. **有两条同步调用链**：应用 → downstream（`/demo/call`）；应用和 downstream → Postgres。应用查 DB 是为了业务，downstream 只是因为 readiness 包含 `db`；前者有降级，后者没有。
3. **可观测性链是单向的**：应用/downstream → Collector → Jaeger；Prometheus → 应用；Grafana → Prometheus。没有反向探针，也没有外部观察者。

### 2.2 关键请求与数据流

| 路径 | 源 → 目标 | 协议/端口 | 同步/异步 | 作用 | 失败表现 |
|---|---|---|---|---|---|
| `/demo/call` | 应用 → `petclinic-downstream` Service → downstream Pod | HTTP，Service 80 → Pod 8080 | 同步 | 演示韧性链路 | 降级为 HTTP 200，`degraded=true` |
| 业务页面 | 应用 → `demo-db` Service → Postgres | JDBC，5432 | 同步 | 读写业务数据 | 业务查询 500 |
| `/readyz` | 应用/downstream → `demo-db` | JDBC，5432 | 同步 | readiness 包含 `readinessState,db` | NotReady，Service 摘除 endpoint |
| 指标抓取 | Prometheus → 应用 Pod | HTTP，8080 `/actuator/prometheus` | 异步拉取 | RED/SLO/熔断指标 | target 消失，序列 absent |
| 链路导出 | 应用/downstream → Collector → Jaeger | OTLP HTTP 4318 / gRPC 4317 | 异步 | 分布式追踪 | trace 断流，应用不受影响 |
| Dashboard | Grafana → Prometheus | PromQL，9090 | 同步查询 | 可视化 | 面板 No data |
| 自动扩缩 | HPA → metrics-server | metrics API | 控制 | CPU 扩缩容 | 不扩缩，现有副本继续跑 |
| 人工访问 | 宿主机 → port-forward → Service/Pod | kubectl 隧道 | 同步 | UI/API 调试 | 隧道断开，需重开 |

**韧性链路与降级**

`DownstreamClient.call()` 的注解顺序是 `@Retry` → `@CircuitBreaker` → `@RateLimiter` → `@Bulkhead`（从外到内）。一次调用会先经过重试，再经过熔断判定，再经过限流和舱壁。fallback 只在 Retry 层声明，所以：

- 下游 503 会触发 3 次尝试（500ms + 1s 指数退避 + jitter），每次尝试都计入熔断窗口。
- 连接失败不在 `retry-exceptions` 里，只尝试 1 次。
- 熔断 OPEN 后，调用直接被 `CallNotPermittedException` 截断，不再发起网络请求。
- 限流/舱壁拒绝被熔断器忽略，不计入失败率。

fallback 的降级缓存是 **per-Pod、per-mode** 的 `lastKnownGood`，`max-stale-ms=300000`（5 分钟）。超过 5 分钟后，`source` 从 `cache` 退化为 `default`，内容变成静态兜底。HPA 扩到多副本时，每个 Pod 的缓存和熔断状态不同，响应可能不一致；Pod 重启后缓存清零，恢复瞬间可能把流量集中打到下游。

**readiness 的连锁反应**

- liveness/startup 只探 `/livez`，不包含 DB；DB 故障不会重启 Pod。
- readiness 探 `/readyz`，包含 `readinessState,db`；DB 不可连接时，应用和 downstream 都会变成 NotReady。
- downstream 的业务端点 `/demo/downstream` 本身不查 DB，但 readiness 仍然包含 `db`；所以 DB 故障会把一个本来可以独立工作的服务也摘掉，这是配置造成的共享故障域。
- 应用只有 1 副本，NotReady 就意味着 Service 没有 endpoint，所有用户请求直接连接失败。
- DB 空库但可连接时，`DataSourceHealthIndicator` 默认只做连接校验（`Connection.isValid()` 或 validation query），`/readyz` **很可能仍然 UP**；但业务表不存在，查询会 500。这一点建议在 4.28 实测确认，不把它当成已证实结论。

**Prometheus 的抓取边界**

`k8s/prometheus.yml` 的 Pod SD 只保留两个条件：`app=petclinic` 且 `__meta_kubernetes_pod_ready=true`，然后把地址改成 `PodIP:8080`。因此：

- 只抓应用，不抓 downstream、DB、metrics-server、Prometheus 自己。
- Pod 不 Ready 或被删除时，target 直接从服务发现里消失；`up` 序列在 staleness 窗口后变成 **absent，不是 0**。
- 现有 4 条告警全部基于 `rate(...)` 或熔断状态；没有样本时不会触发，所以“整站挂掉”可能比“部分降级”更安静。

**OTLP 链路**

应用和 downstream 都通过 `OTLP_HOST=otel-collector.monitoring.svc.cluster.local`、`OTLP_PORT=4318` 上报；Collector 用 `batch` 攒批后，通过 `otlp_grpc/jaeger` 发到 `jaeger.monitoring.svc.cluster.local:4317`。应用只认识 Collector，换后端不用重新构建应用。当前 100% 采样，Jaeger 里有大量 `/livez`、`/readyz`、`/actuator/prometheus` 噪声；排障按 operation 过滤。

### 2.3 状态地图

| 组件 | 状态 | 存放位置 | Pod 重启后 | 节点/VM 重建后 | 备份 |
|---|---|---|---|---|---|
| 应用 | 业务数据；进程内降级缓存、熔断/限流/舱壁状态 | 业务数据在 Postgres；其余在 JVM 堆 | 缓存和熔断状态丢失，业务数据不受影响 | 同上 | 业务数据依赖 DB 备份；进程内状态无需备份 |
| downstream | 无状态 | — | 无影响 | 无影响 | 不需要 |
| Postgres | 业务数据 | 容器可写层 `/var/lib/postgresql/18/docker` | **空库** | **空库** | **无** |
| Prometheus | TSDB 指标 | PVC `prometheus-data`，2Gi RWO，local-path | 保留（同节点） | 节点/磁盘丢失则丢 | 无快照 |
| Grafana | SQLite、dashboard/datasource 配置 | PVC `grafana-data`，1Gi RWO；配置由 ConfigMap 供给 | 保留（同节点） | 节点/磁盘丢失则丢 | 无快照；仓库里的 dashboard 可重建 |
| Jaeger | trace | 内存 | 全部丢失 | 全部丢失 | 无 |
| Collector | 待导出队列 | 内存 | 全部丢失 | 全部丢失 | 无 |
| 配置 | manifest、Secret、渲染后的 URL | Git；`demo-db` Secret 在 manifest；`grafana-admin` Secret 手工创建 | 不受影响 | 不受影响 | Git；Secret 不在 Git |

一句话概括这张表：**有持久化的地方没有备份，有备份价值的地方没有持久化**。DB 是最需要持久化和备份的，却放在容器可写层；Prometheus/Grafana 有 PVC，但没有快照；Jaeger 既没有持久化，也没有备份。

---

## 3. SPOF 与故障传播

### 3.1 SPOF 清单

按故障域分组：平台、数据面、可观测性、访问。级别定义见 1.3。

#### 平台与数据面

| # | 组件（级别） | 依赖 / 单点原因 | 单点影响 | 检测信号（现状） | 恢复手段 | RTO / RPO |
|---|---|---|---|---|---|---|
| 1 | 节点 `desktop-control-plane`（S1） | 单节点；控制面、应用、监控同机；没有第二节点可调度 | 全栈不可用；Prometheus 同机，无法自报警；DB/trace 有丢失风险 | 节点 NotReady；所有 port-forward 断；`up` 全消失；但没有外部探针 | 重启 Docker Desktop；Pod 同节点重建；需人工验证数据 | 5–15 min / DB 写入全丢；trace 全丢；PV 取决于 VM 磁盘 |
| 2 | Postgres `demo-db`（S1） | 1 副本；无 PVC；无 requests/limits；无备份；Deployment 默认 RollingUpdate；readiness 只探 TCP | Pod 重建/滚动更新即空库；app/downstream 的 readiness 都含 db → 两个 Service 同时无 endpoint；空库可能仍 Ready，但业务 500 | `/readyz` 可能仍 UP；Prometheus target 消失；无 DB 指标；5xx 告警只在“空库 + 有流量”时可见 | 重建 Pod；人工建 schema/灌数；当前 `SPRING_SQL_INIT_MODE=never`；建议改成独立 SQL Job | 10–30 min（有脚本）；用户数据不可恢复 / 当前容器生命周期内全部写入（现有 11 owners） |
| 3 | 应用 `petclinic`（S1） | 1 副本；HPA min=1、仅 CPU；无 PDB；readiness 依赖 DB | 重启/驱逐/发布窗口无副本；整站不可用；DB 故障时先变 NotReady | `up` 消失；port-forward 断；Service endpoint 为空；无外部探针 | ReplicaSet 重建；HPA 仅高 CPU 时扩容；无 PDB 时节点维护可直接驱逐 | 30–90 s / 0 业务数据；进程内缓存和熔断状态丢失 |
| 4 | downstream（S2） | 1 副本；无 PDB；Prometheus 不抓；readiness 依赖 DB | `/demo/call` 降级；其他页面不受影响；DB 故障时也会变 NotReady | 降级计数器、熔断指标、Jaeger client Span | ReplicaSet 重建；CB HALF_OPEN 探针自愈 | 30–60 s / 0（无状态） |
| 5 | HPA + metrics-server（S2） | metrics-server 1 副本；HPA 仅 CPU、min1、无 behavior | metrics-server 挂 → 不扩缩；CPU 不反映延迟/队列；突发先打满单副本 | `kubectl get hpa` TARGETS unknown；`kubectl top` 失败；HPA events | 重启 metrics-server；手动 scale | 1–5 min / 不适用 |

#### 可观测性与访问

| # | 组件（级别） | 依赖 / 单点原因 | 单点影响 | 检测信号（现状） | 恢复手段 | RTO / RPO |
|---|---|---|---|---|---|---|
| 6 | Prometheus（S2） | 1 副本；RWO local-path；`Recreate`；无 Alertmanager | 指标/告警/SLO 停；数据面不受影响；`Recreate` 有抓取空窗 | Grafana No data；`/-/ready`；无外部 watchdog | `Recreate` 重挂 PVC；WAL 回放；TSDB 文件锁已通过 `Recreate` 规避 | 30–60 s / 同节点≈秒级；节点/盘丢 = 2 天保留全丢 |
| 7 | Grafana（S3） | 1 副本；RWO；`Recreate` | 仅可视化；Prometheus 仍求值告警 | `/api/health`；Pod 状态 | `Recreate`；ConfigMap 重新供给 dashboard/datasource | ~1 min / UI 手工改动；仓库 dashboard 为 0 |
| 8 | OTel Collector（S3） | 1 副本；内存队列 | trace 断流；应用不受影响 | Jaeger 无新 trace；无 collector 指标 | ReplicaSet 重建 | 10–30 s / 中断期间 trace |
| 9 | Jaeger（S3） | 1 副本；内存；`Recreate` | 仅链路查询；重启全丢 | UI 无数据；Pod 重启 | 重建；无持久化 | 30–60 s / 全部历史 trace |
| 10 | 告警链 + 抓取盲区（S1，检测风险） | 无 Alertmanager；无外部探针；只抓 ready Pod；4 条告警都依赖 target 样本（3 条 rate + 1 条状态） | 告警无人通知；整站/DB/节点故障时 target 消失，4 条告警都可能不响 | 无法自检“没人看告警”；`absent(up)` 未覆盖；无备份成功指标 | Alertmanager / Grafana Alerting + 集群外合成探针 + `absent_over_time` | 取决于人工 / 不适用 |
| 11 | 访问入口（S3） | NodePort 宿主不可达；port-forward 绑 Pod | UI/API 依赖人工隧道；滚动即断 | `lsof` / curl 失败 | 重开 port-forward；生产上 Ingress/LB | 10–30 s 人工 / 不适用 |
| 12 | 存储与备份（S1 数据 / S2 监控） | local-path RWO、`Delete`、无快照/备份；DB 无 PVC | Prometheus/Grafana 数据随节点或 PVC 删除丢失；DB 数据随 Pod 重建丢失 | 无备份成功指标；无恢复演练 | 只能重建；不可恢复 | — / 全量 |

### 3.2 故障传播链

#### 链 A：DB 故障（最严重，且有两种不同形态）

**A1：DB Pod 被删除/重建，空库但可连接。**

`demo-db` 是 Deployment，没有 PVC，`PGDATA` 在容器可写层。任何修改 Pod template 的操作（换镜像、改环境变量、`kubectl rollout restart`）都会触发滚动更新：

1. 新 Postgres Pod 用空数据目录启动，TCP readiness 立刻通过。
2. 旧 Pod 被终止，**旧数据随容器一起消失**。
3. 应用和 downstream 连接新库；`DataSourceHealthIndicator` 的连接校验很可能通过，`/readyz` 仍可能是 UP。
4. 业务查询找不到表，返回 500；如果流量足够，`PetClinicHigh5xxRatio` 会在 2 分钟后触发。
5. 当前 `SPRING_SQL_INIT_MODE=never`，应用不会自动建表；需要人工跑 schema/data 脚本。

**关键点**：这是一种“健康检查看起来正常、业务实际上全坏”的故障。readiness 只验证连接，不验证 schema；Prometheus 也还在抓，但看到的是 500。

**A2：DB 不可连接（Pod 挂了、网络断了、进程崩了）。**

1. 应用和 downstream 的 `/readyz` 返回 503。
2. 两个 Service 同时没有 endpoint；用户请求直接连接失败，不是应用返回 5xx。
3. Prometheus 的 target 变成 NotReady，被 Pod SD 过滤掉；`up` 序列消失。
4. 现有 4 条告警全部没有样本，可能一条都不响；port-forward 到 Service 也失败。
5. 如果 Pod 被控制器重新拉起，仍然是空库，回到 A1。

**关键点**：故障越彻底，监控越安静。这是当前监控体系最需要补的地方。

**A3：DB 变慢。**

1. 应用侧 HikariCP 连接池（max 10）逐渐被占满，`hikaricp_connections_pending` 上升，`hikaricp_connections_acquire_seconds` 变长。
2. 请求线程排队，p99 上升；`PetClinicP99LatencyHigh` 可能触发。
3. readiness 探针也要拿连接；池耗尽时探针在 1 秒超时内拿不到连接，Pod 变 NotReady，Service 摘除 endpoint。
4. 用户从“慢”变成“连接失败”；Prometheus target 消失，后续指标也看不到。
5. 应用侧有 HikariCP 指标可以间接定位；但 DB 自身的 CPU、IO、锁、慢查询没有 exporter，区分“DB 慢”和“连接池配置问题”仍然困难。

#### 链 B：downstream 故障（已验证的“好故障”）

这条链在 Week 3 4.26 已完整演练：

1. downstream 缩到 0，应用连接失败。
2. 熔断 CLOSED → OPEN；fallback 返回 HTTP 200，`degraded=true`、`source=cache`。
3. `PetClinicDownstreamCircuitBreakerOpen` 41 秒内 firing；`PetClinicHighDegradedRatio` 在 5 分钟窗口 + `for: 2m` 后 firing。
4. 5 分钟后缓存过期，`source` 从 `cache` 变成 `default`。
5. downstream 恢复；HALF_OPEN 探针成功 3 次后 CLOSED。

**关键点**：影响被限制在 `/demo/call`，应用其他页面和 readiness 不受影响；故障有明确的用户可见信号（`degraded`、`source`、`circuit`），也有明确的恢复路径。这是“有界降级”的正面例子。

#### 链 C：节点故障

1. 节点上的所有 Pod 同时不可用；Prometheus 也在同一节点，无法自报警。
2. 所有 port-forward 断开；宿主机无法访问 UI/API。
3. DB 数据在容器可写层，随节点/容器重建丢失；Jaeger trace 全丢；Prometheus/Grafana 的 local-path PVC 是否保留，取决于 Docker Desktop 的 VM 磁盘是否还在。
4. 单节点没有“重新调度到另一节点”这一步；恢复只能靠重启 Docker Desktop，Pod 在原节点重建。
5. 如果 Docker Desktop 重置或 VM 磁盘损坏，PVC 数据也会丢。

**关键点**：这是最大的架构限制。单节点环境可以验证 Pod 级自愈，但不能验证节点级重调度和多节点高可用。

#### 链 D：监控栈自身故障

- **Prometheus 挂**：指标、告警、SLO 全部停止；应用不受影响；Grafana 面板 No data；没有组件能告警“Prometheus 挂了”。
- **Grafana 挂**：只影响可视化；Prometheus 仍在求值告警。
- **Collector/Jaeger 挂**：trace 断流；应用不受影响；没有 collector/jaeger 指标，只能靠“Jaeger 里没有新 trace”发现。
- **没有 Alertmanager**：告警只存在于 Prometheus 的 `/alerts` 和 API；路由、去重、静默、通知都没有。MTTD 取决于是否有人正好在看屏幕。

#### 链 E：应用/下游单副本

- 应用 Pod 重启：ReplicaSet 创建新 Pod；readiness 通过后 Service 恢复 endpoint；窗口约 30–90 秒。HPA min=1，不会为了“冗余”多留一个副本。
- 应用 Pod 被驱逐：没有 PDB，节点维护或自愿中断可以一次带走唯一副本。
- downstream Pod 重启：`/demo/call` 降级 30–60 秒；应用其他页面不受影响。
- HPA 扩容：只根据 CPU，1–5 副本；突发流量先打满第一个 Pod，metrics-server 和 HPA 的反应有延迟；没有 behavior 策略，扩容/缩容都比较粗。

### 3.3 检测盲区

当前告警能看见什么、看不见什么：

| 盲区 | 现状 | 后果 | 建议（进入 4.30） |
|---|---|---|---|
| target 消失 | Pod SD 只保留 `ready=true`；`up` 在 staleness 后 absent | 整站/DB/节点故障时没有样本，4 条 rate 告警可能全不响 | 已补 `PetClinicTargetDown`（`absent_over_time`，4.28.2）；仍需外部合成探针 |
| DB 无自身指标 | Prometheus 只抓应用；DB 没有 exporter | 无法区分 DB 慢、挂了、空库；只能看应用侧 HikariCP | postgres_exporter，或应用侧 SQL 探针；readiness 加 schema 校验 |
| downstream 无指标 | Prometheus 只抓应用 | downstream 自己的 5xx/延迟不可见，只能间接看降级 | 抓 downstream `/actuator/prometheus`，或加合成探针 |
| 无外部探针 | 所有监控都在集群内、同一节点 | 节点/集群故障时没人知道 | 集群外 black-box 探针，独立于 Kubernetes |
| 无 Alertmanager | 告警只在 Prometheus UI/API | 无人看屏 = 未检测；没有路由/去重/静默/通知 | Alertmanager 或 Grafana Alerting + 通知渠道 |
| 无 node-exporter / kube-state-metrics | 没有节点、PV、Deployment、Pod 重启指标 | 磁盘满、OOM、PVC 满、Pod 重启不可见 | 部署 node-exporter + kube-state-metrics |
| 无备份成功指标 | 没有备份任务 | 不知道能否恢复；DB 重建即空库 | 备份 Job + 成功指标 + 定期恢复演练 |
| 无合成业务探针 | 只有真实流量 | 低流量时比率告警不触发；整站挂掉也没流量 | 合成 `/demo/call` 和 `/owners` 探针 |
| 探针噪声 | 100% 采样 | Jaeger 里大量 `/livez`、`/readyz`、`/actuator/prometheus` | 降低采样率或过滤探针 |
| 无 burn-rate 告警 | 只有静态阈值 | 慢速燃烧不会触发；预算耗尽才发现 | 多窗口多燃烧率告警 |

**已有但容易被忽略的信号**：应用侧的 HikariCP 指标（`hikaricp_connections_active`、`pending`、`acquire_seconds`、`timeout_total`）可以间接反映 DB 慢或连接池耗尽；这是当前“DB 没有 exporter”情况下最有用的替代信号。但它解决不了“DB 挂了 → target 消失”的问题，因为 target 消失后这些指标也抓不到。

**检测反转**：当前监控在“部分降级、应用仍 Ready”时最有效（5xx、p99、降级比例、熔断状态都能看到）；在“整站不可用、target 消失”时最无效。这正好与期望相反——越严重越应该确定地告警。

### 3.4 结论：实验可接受 vs 生产前必须修

| 类别 | 项 | 判断 | 说明 |
|---|---|---|---|
| 实验可接受 | 单节点、NodePort 宿主不可达、port-forward | 接受 | 单节点无法验证节点级重调度；UI 用 port-forward 足够 |
| 实验可接受 | Jaeger 内存、Collector 内存队列 | 接受 | trace 只用于实验排障，重启可丢 |
| 实验可接受 | Prometheus/Grafana 单副本 + local-path | 接受 | 数据面不受影响；2 天保留够实验 |
| 实验可接受 | HPA 仅 CPU、min1、max5 | 接受 | 实验流量以 CPU 为主；生产需多指标和 behavior |
| 实验可接受 | 进程内熔断/限流/舱壁/缓存 | 接受 | 单副本实验可观察；多副本需重新设计状态共享 |
| 实验可接受 | 无 PDB/NetworkPolicy | 仅实验接受 | 单节点本来就没有节点级 HA；生产必须补 |
| 生产前必须修 | DB 无 PVC/无备份/无 resources | 阻塞 | 数据丢失不可接受；补 PVC、备份、迁移 Job、资源限制 |
| 生产前必须修 | 只抓 ready Pod + 4 条 rate 告警 | 阻塞 | 整站/DB/节点故障时监控静默；补 `absent` 和外部探针 |
| 生产前必须修 | 无 Alertmanager/通知 | 阻塞 | 告警无人看 = 未检测 |
| 生产前必须修 | app/downstream 1 副本、无 PDB | 阻塞 | 生产至少 2 副本 + PDB + 拓扑分布 |
| 生产前必须修 | Secret 明文、Actuator 全开、无 NetworkPolicy | 阻塞 | 安全基线不达标 |
| 生产前必须修 | 可变镜像 tag | 阻塞 | 回滚/审计不可追溯；用 digest |
| 生产前必须修 | 无数据库 HA | 阻塞 | 单实例 DB 是业务 SPOF；用托管/主备 |

**改进优先级（进入 4.28–4.33）**

- **P0**：DB 持久化 + 备份/恢复 + resources + 独立 schema 迁移 Job；外部合成探针 + Alertmanager（`absent_over_time` 告警已补，见 4.28.2）；app/downstream 至少 2 副本 + PDB。
- **P1**：抓取 downstream/DB/node/kube-state-metrics；HPA behavior 和非 CPU 指标；Prometheus/Grafana 备份或远端存储；Jaeger 持久化后端。
- **P2**：NetworkPolicy、Secret 管理、Ingress/TLS/认证；镜像 digest；burn-rate 告警；Dashboard 补 target 健康面板。

---

## 4. 故障场景与恢复策略

一句话：故障场景的价值不在“列了多少种”，而在每个场景都能回答五个问题——怎么注入、看什么信号、先做什么、恢复到什么程度、会丢多少数据。回答不了这五个问题的场景，只是风险清单，不是 runbook。

> 本章是 4.28 的产出。矩阵里的“已有证据”指向 `docs/setup.md` 和 `docs/week-3-incident.md`；“缺口”是后续演练或生产前要补的。单节点能验证的和不能验证的分开标注，不用单节点结果冒充高可用。

### 4.1 场景矩阵

#### 4.1.1 计划内的 8 个场景

| # | 场景 | 注入方式（lab） | 预期检测信号 | 恢复动作 | RTO / RPO | 单节点可验证 | 已有证据 / 缺口 |
|---|---|---|---|---|---|---|---|
| 1 | Pod 崩溃 | `kubectl delete pod -n petclinic -l app=petclinic`；downstream 同理。不要删 `demo-db`。 | `up{job="petclinic"}` 短暂 absent；K8s events；port-forward 断开；新 Pod readiness；日志。 | ReplicaSet 自动重建；readiness 通过后 Service endpoint 恢复；重开 port-forward。 | 30–90 秒 / 0 业务数据；进程内缓存和熔断状态丢失。 | 是。 | 4.4 自愈；4.26 downstream 恢复。缺口：应用 1 副本，重建窗口内整站不可用；无 PDB。 |
| 2 | 节点不可用 | 停止/重启 Docker Desktop；单节点 `kubectl drain` 会驱逐全部 Pod；真正的节点故障无法在单节点模拟。 | 节点 NotReady；所有 port-forward 断；Prometheus 同机也停，无法自报警；需要集群外探针。 | 重启 Docker Desktop；Pod 在同节点重建；检查 DB 数据/PVC；重开 port-forward。 | 5–15 分钟 / DB 写入可能全丢；Jaeger trace 全丢；PV 取决于 VM 磁盘。 | 否（没有第二节点可重调度）；drain 只验证“全部重建”。 | 无实测；架构推演。需要多节点 kind/k3d 或云上多 AZ。 |
| 3 | 流量突增 | 在集群内起负载 Pod，对 Service 发请求；逐步提高 RPS；不要用 port-forward 做压测。 | HPA CPU 利用率、副本数；p99；CPU throttling；`kubectl get hpa`。 | HPA 1→5；到 max 后延迟上升，需要手动扩容/限流/降级；负载停止后缩回。 | 秒级到分钟级（扩容反应）/ 0 数据丢失。 | 是。 | 4.9（1→5→1）、4.19 级联压测。缺口：HPA 仅 CPU、无 behavior、min1；单节点扩容上限受节点资源限制。 |
| 4 | DB 响应缓慢 | 在 DB 里用另一个会话 `BEGIN; LOCK TABLE owners IN ACCESS EXCLUSIVE MODE;`，向 `/owners` 发请求；不修改数据，`ROLLBACK` 释放。不要用 CPU hog 打满节点。 | `hikaricp_connections_pending` 上升、`hikaricp_connections_acquire_seconds` 变长、p99 上升；readiness 探针可能超时；target 可能消失。 | `ROLLBACK` 释放锁；连接池恢复；确认 readiness 和 SLI。 | 秒级到分钟级 / 0（只加锁，不改数据）。 | 是。 | 未实测；应用侧 HikariCP 指标已确认存在。缺口：没有 DB exporter，看不到 DB 自身 CPU/IO/锁等待；readiness 可能把“慢”升级成“摘除”。 |
| 5 | Kafka 不可用 | N/A；本项目没有 Kafka。 | N/A。 | 用 downstream 场景代替；异步依赖需要 Retry/Buffering/Failure Isolation，本项目是同步调用，用 CB/Graceful Degradation。 | N/A。 | N/A。 | 4.11–4.18、4.26 覆盖同步依赖；异步消息积压、消费者 lag、outbox 未覆盖。 |
| 6 | 下游服务故障 | `kubectl scale deploy/petclinic-downstream -n petclinic --replicas=0`；或 `mode=error`、`mode=slow`。 | `petclinic_downstream_degraded_total`、熔断状态、两条告警、Jaeger client Span。 | 扩回 1；CB HALF_OPEN 探针；3 次成功后 CLOSED；缓存 5 分钟过期。 | 30–60 秒（下游恢复）/ 0 数据；用户看到 200 降级。 | 是。 | 4.26、`docs/week-3-incident.md`；MTTD 41 秒、MTTR 7 分 30 秒。缺口：熔断状态 per-Pod；多副本时恢复判断要看所有 Pod。 |
| 7 | 新版本发布引入 Bug | 用坏配置做一次 rollout，例如把 `POSTGRES_URL` 指到不存在的库，或把 `DEMO_DOWNSTREAM_HOST` 指到不存在的服务；观察后 `kubectl rollout undo`。 | `kubectl rollout status` 卡住/失败；新 Pod 不 Ready；5xx/p99；日志；旧 ReplicaSet 仍在。 | `kubectl rollout undo deployment/petclinic -n petclinic`；确认 revision；readiness；SLI。 | 1–2 分钟 / 0 数据（本次不涉及 schema 变更）。 | 是。 | 4.10 revision 5→6→7。缺口：没有 canary/blue-green；数据库 schema 变更的回滚没有覆盖；HPA 拥有 replicas，发布用 `set image`/`set env` 而不是 apply manifest。 |
| 8 | 服务可用性下降 | 组合 `mode=error`/`mode=slow`，或把应用缩到 0（整站不可用）；用 SLO 观察。 | `slo:availability:ratio5m`、`slo:latency:ratio5m`、burn rate、告警、Dashboard。 | 按 RED/SLO/Jaeger 定位；止血（回滚/扩容/恢复下游）；验证 SLI 和 error budget。 | 取决于根因 / 0 数据（除非 DB 故障）。 | 是。 | 4.23/4.24/4.26。缺口：没有 burn-rate 告警、没有 Alertmanager、没有外部探针；低流量时比率告警不触发。 |

#### 4.1.2 4.27 新增的两个缺口

| # | 场景 | 注入方式（lab） | 预期检测信号 | 恢复动作 | RTO / RPO | 单节点可验证 | 已有证据 / 缺口 |
|---|---|---|---|---|---|---|---|
| 9 | DB 空库/故障 | 删除 `demo-db` Pod 或触发 Deployment 滚动更新；**会丢数据**。前置条件：先导出数据/建 PVC/备份；否则只做架构推演。 | 空库可能仍 Ready；业务 500；`/readyz` 可能仍 UP；target 可能还在；无 DB 指标；5xx 告警只在有流量时触发。 | 重建 Pod；用 SQL 脚本重建 schema/种子数据；从备份恢复用户数据；确认 `SQL_INIT_MODE` 策略；验证 owner 数。 | 10–30 分钟（有脚本）/ 当前容器生命周期内全部写入；无备份则用户数据不可恢复。 | 是，但破坏性；需要先有备份。当前不做。 | 4.27 分析；未实测。缺口：无 PVC、无备份、无迁移 Job；readiness 不校验 schema。 |
| 10 | 监控 target 消失 | 删除 HPA → `kubectl scale deploy/petclinic -n petclinic --replicas=0` → 观察 5–6 分钟 → 扩回 1 → 重建 HPA。 | `up{job="petclinic"}` 从 1 变成 absent；`PetClinicTargetDown` 在 2 分钟后 firing（4.28.2 后）；其余 4 条仍静默；Grafana 面板 No data；port-forward 断。 | 应用扩回 1；HPA 重建；重开 port-forward；确认 `up=1`、SLI 恢复。 | 30–90 秒（应用恢复）/ 0 数据；监控空窗期间没有告警。 | 是，安全、可逆。 | 4.28.1 复现静默；4.28.2 已补 `PetClinicTargetDown`（MTTD 2 分 15 秒）。缺口：没有 Alertmanager、没有外部探针、没有覆盖 Prometheus 自身故障。 |

监控栈自身故障（Prometheus/Grafana/Collector/Jaeger）不在计划内的 8 个场景里，但 4.27 已列为 SPOF：Prometheus 挂 → 指标/告警/SLO 停；Grafana 挂 → 只有可视化；Collector/Jaeger 挂 → trace 断流。恢复手段和 RTO/RPO 见 3.1 第 6–9 行。当前没有外部 watchdog，Prometheus 无法告警自己。

### 4.2 恢复策略的统一结构

一次完整的恢复不是“把 Pod 拉起来”，而是六步：

1. **检测**：告警、Dashboard、合成探针、用户报告。先确认“谁在什么时候发现”。
2. **分诊**：影响面（单 Pod / 单服务 / 整站 / 节点 / DB）、最近变更、是否数据丢失。
3. **止血**：优先可逆动作——回滚、扩容、摘除故障实例、降级、限流；不要一上来重启数据库。
4. **恢复**：恢复容量/数据；确认依赖（DB、downstream）健康。
5. **验证**：`up=1`、readiness、SLI、合成探针、用户路径；不要只看 Pod Running。
6. **复盘**：时间线、MTTD/MTTR、根因、行动项；更新 runbook/ADR。

四条原则：

- **先止血，后根因**：用户还在受影响时，先回滚/扩容/降级，再慢慢查日志和 trace。
- **优先可逆动作**：`rollout undo`、`scale`、释放锁都是可逆的；删库、强制重启有状态组件不是。
- **数据恢复最后做**：没有备份时，任何“重建数据库”的动作都可能把可恢复故障变成不可恢复故障。
- **恢复判据是用户路径**：Pod Running / Ready 只说明进程在，`up=1`、SLI 恢复、合成探针成功才算恢复。

| 场景 | 自动恢复 | 需要人工的动作 | 第一条动作 |
|---|---|---|---|
| Pod 崩溃 | ReplicaSet 重建 | 确认新 Pod Ready、重开 port-forward | `kubectl get pods -n petclinic -w` |
| 节点不可用 | 无 | 重启 Docker Desktop、验证数据/PVC | `kubectl get nodes` |
| 流量突增 | HPA 扩容 | 到 max 后手动扩容/限流 | `kubectl get hpa -n petclinic -w` |
| DB 缓慢 | 锁释放后连接池恢复 | 找到并释放锁/慢查询 | `ROLLBACK` |
| 下游故障 | CB + fallback | 扩回 downstream、确认 HALF_OPEN→CLOSED | `kubectl scale deploy/petclinic-downstream -n petclinic --replicas=1` |
| 发布 Bug | ReplicaSet/rollout | `rollout undo`、确认 revision | `kubectl rollout undo deploy/petclinic -n petclinic` |
| 可用性下降 | 部分 | 按 RED/SLO/Jaeger 定位、止血 | PromQL + Jaeger 查询 |
| DB 空库 | 无 | 重建 schema/恢复备份、验证 owner 数 | `psql` + 备份恢复 |
| target 消失 | ReplicaSet | 恢复应用/HPA、确认 `up=1` | `kubectl scale ...` + `kubectl apply -n petclinic -f k8s/hpa.yml` |

### 4.3 演练优先级

按“安全、可逆、能验证 4.27 的关键发现”排序：

**P0（先做）**

1. **#10 应用缩 0**：验证整站故障时告警静默；不丢数据、可逆。（已执行，见 4.28.1）
2. **#1 应用 Pod 删除**：测 RTO，和 #10 对比。
3. **#4 DB 加锁**：验证 Hikari/p99/readiness 级联；只加锁、不改数据。
4. **#7 坏配置发布**：验证 readiness 卡住 rollout + `rollout undo`。

**P1（需要准备）**

5. **#3 流量突增**：重复 HPA 实验，确认当前监控栈下的扩缩容信号。
6. **#8 可用性下降**：组合 #6/#10，验证 SLO/burn rate。
7. **#9 DB 空库**：必须先有 PVC/备份；否则不做。

**P2（单节点不可验证）**

8. **#2 节点不可用**：只做架构推演，或用多节点 kind/k3d。
9. **#5 Kafka**：N/A；用 downstream 代替同步依赖。

第一场 #10 的前置检查：

- 记录基线：`date`、`kubectl get hpa -n petclinic`、`up{job="petclinic"}`、`ALERTS{alertstate="firing"}`。
- 确认只有一个负载源；演练期间不要另起循环。
- 删除 HPA：`kubectl delete hpa petclinic -n petclinic`。
- 缩 0：`kubectl scale deploy/petclinic -n petclinic --replicas=0`。
- 观察 5–6 分钟（等 Prometheus staleness）：`up` 变 absent；`ALERTS` 为空；`absent_over_time(up{job="petclinic"}[2m])` 返回 1（验证补丁表达式）。
- 恢复：`kubectl scale deploy/petclinic -n petclinic --replicas=1`；`kubectl apply -n petclinic -f k8s/hpa.yml`；重开 port-forward。
- 验证：`up=1`、readiness、SLI；记录 MTTD/MTTR。

演练结果（2026-12-05，见 `docs/setup.md` 4.28.1）：应用缩 0 后 `up` 为空、`ALERTS` 为空；`absent_over_time(up[2m])` 返回 1；恢复后新 Pod 首个 `up=1` 在 21:55:47，`/owners` 200。现有告警 0 firing，停机窗口约 7 分 30 秒。4.28.2 补上 `PetClinicTargetDown` 后复测：target 消失 2 分 15 秒后 firing，恢复后自动解除。

### 4.4 演练记录模板

```text
### 4.x <场景>
- 日期/环境/镜像/副本：
- 注入命令与时间：
- 预期信号：
- 时间线：注入 → 检测 → 止血 → 恢复 → 告警解除
- MTTD / MTTR：
- 数据影响 / RPO：
- 做得好：
- 待改进：
- 行动项：
```

### 4.5 边界

- 节点故障、多 AZ、DB 主备、多副本熔断/缓存、真实网络分区、备份恢复：单节点不可验证，标注为“架构推演”，详见附录 B。
- 单节点可以验证 Pod 级自愈、依赖级降级、HPA 和发布回滚；不要用这些结果宣称节点级高可用。
- 每次演练前先确认“是否有数据丢失风险”；有风险且没有备份的场景（#9）不做，只做推演。

---

## 附录 A：只读证据命令

以下命令均为只读；`kubectl exec` 里只执行查询，不写数据。

### A.1 Git 与集群基线

```bash
git status --short --branch
git log --oneline -3

kubectl get pods -n petclinic -o wide
kubectl get hpa -n petclinic
kubectl get pods,pvc -n monitoring -o wide

kubectl get deploy -n petclinic petclinic petclinic-downstream \
  -o jsonpath='{range .items[*]}{.metadata.name}{" image="}{.spec.template.spec.containers[0].image}{" ready="}{.status.readyReplicas}{"\n"}{end}'
```

结果：

```text
## cloude-native-sre-v3...origin/cloude-native-sre-v3
87dbe6a docs(incident): record downstream outage drill and postmortem

petclinic-d8cd7bdd7-psvf4               1/1 Running   0   30h
petclinic-downstream-5bc876bd87-fqxh5   1/1 Running   0   29h
demo-db-7c88d8764d-prdlr                1/1 Running   1   11d

petclinic cpu: 1%/70% 1 5 1 29h

prometheus-558b666975-jmr6r   1/1 Running   6   2d5h
grafana-5b5b867595-p42t4      1/1 Running   0   2d6h
jaeger-864b6c78f6-tn7tx       1/1 Running   0   31h
otel-collector-7599f47d98-kpjtj 1/1 Running 0   30h

petclinic image=petclinic:v17 ready=1
petclinic-downstream image=petclinic:v17 ready=1
```

### A.2 资源、存储与访问

```bash
kubectl get pdb,networkpolicy,resourcequota,limitrange -n petclinic
kubectl get pdb,networkpolicy -n monitoring
kubectl get sc
kubectl get pv

kubectl get svc,endpoints -n petclinic
kubectl get svc,endpoints -n monitoring

kubectl get deploy -n petclinic -o custom-columns='NAME:.metadata.name,REQ_CPU:.spec.template.spec.containers[0].resources.requests.cpu,REQ_MEM:.spec.template.spec.containers[0].resources.requests.memory,LIM_CPU:.spec.template.spec.containers[0].resources.limits.cpu,LIM_MEM:.spec.template.spec.containers[0].resources.limits.memory'
```

结果要点：

```text
petclinic / monitoring 两个 namespace 都没有 PDB、NetworkPolicy、ResourceQuota、LimitRange。

StorageClass：standard (default)，rancher.io/local-path，Delete，WaitForFirstConsumer，不允许扩容。
PVC：monitoring/prometheus-data 2Gi RWO、monitoring/grafana-data 1Gi RWO。

应用 Service：NodePort 80:32260（宿主不可达）；downstream/demo-db 为 ClusterIP。
监控 Service：Prometheus 9090、Grafana 3000、Jaeger 16686/4317/4318、Collector 4317/4318，均为 ClusterIP。

demo-db：REQ_CPU/REQ_MEM/LIM_CPU/LIM_MEM 全部为空。
petclinic / petclinic-downstream：250m/512Mi，limits 2 CPU/1Gi。
```

### A.3 DB 持久化与数据量

```bash
POD=$(kubectl get pod -n petclinic -l app=demo-db -o jsonpath='{.items[0].metadata.name}')
kubectl get pod -n petclinic "$POD" \
  -o jsonpath='{range .spec.volumes[*]}{.name}{" "}{.emptyDir}{.persistentVolumeClaim}{"\n"}{end}'

kubectl exec -n petclinic deploy/demo-db -- sh -c 'echo PGDATA=$PGDATA; df -h /var/lib/postgresql | tail -1'
kubectl exec -n petclinic deploy/demo-db -- psql -U user -d petclinic -tAc 'select count(*) from owners;'
```

结果：

```text
Pod 只有 kube-api-access 一个卷；没有 PVC、没有 emptyDir 数据卷。
PGDATA=/var/lib/postgresql/18/docker
文件系统 /dev/vda1 453G，挂载点 /var/lib/postgresql（容器可写层）
owners 行数：11
```

### A.4 Prometheus 状态

```bash
curl -s --get localhost:9090/api/v1/query \
  --data-urlencode 'query=ALERTS{alertstate="firing"}'

curl -s --get localhost:9090/api/v1/query \
  --data-urlencode 'query=max by (state) (resilience4j_circuitbreaker_state{name="downstream"})'

curl -s --get localhost:9090/api/v1/query \
  --data-urlencode 'query=sum(rate(http_server_requests_seconds_count{uri="/demo/call"}[1m]))'

curl -s localhost:9090/api/v1/rules | python3 -I -c "
import sys, json
for g in json.load(sys.stdin)['data']['groups']:
    print(g['name'], g['interval'], len(g['rules']))
    for r in g['rules']:
        print(' ', r['type'], r['name'], r.get('state', ''))
"
```

结果：

```text
firing 告警：空
熔断状态：closed=1，其余状态为 0
/demo/call 速率：0
规则组 petclinic-alerts：15s 求值；4 条 recording + 4 条 alerting，alerting 全部 inactive
```

### A.5 端口与 Prometheus 重启记录

```bash
for p in 8080 9090 3000 16686; do
  printf "%s: " "$p"
  lsof -nP -iTCP:$p -sTCP:LISTEN >/dev/null 2>&1 && echo listening || echo down
done

kubectl describe pod -n monitoring -l app=prometheus | sed -n '/Containers:/,/Conditions:/p'
```

结果：

```text
8080: listening
9090: listening
3000: listening
16686: listening

Restart Count: 6
Last State: Terminated
  Reason: Error
  Exit Code: 1
Started: Tue, 01 Dec 2026 15:57:08 +0800
```

### A.6 配置漂移检查

```bash
grep -n 'namespace:' k8s/db.yml k8s/hpa.yml
```

结果：无输出。`k8s/db.yml` 和 `k8s/hpa.yml` 都没有写 `namespace`，必须用 `-n petclinic` 应用；否则会在 `default` 建一套同名资源，应用仍然连旧的 `petclinic/demo-db`，表现为“改了没生效”。

---

## 附录 B：单节点无法验证的项

| 项 | 为什么无法验证 | 后续替代方案 |
|---|---|---|
| 节点故障后的重新调度 | 只有 1 个节点，没有第二节点可调度 | 多节点 kind/k3d 集群 |
| 多节点反亲和/拓扑分布 | 单节点上没有“跨节点”概念 | 多节点集群 |
| PDB 在节点 drain 时的效果 | 单节点 drain 会驱逐全部 Pod | 多节点集群 |
| 多可用区/多地域故障切换 | 环境只有单节点、单区域 | 云上多 AZ 实验或文档推演 |
| 真实网络分区 | Docker Desktop 单节点，难以模拟节点间分区 | chaos 工具或多节点集群 |
| 跨节点 Service 路由 | 所有 Pod 在同一节点 | 多节点集群 |
| 多副本熔断器/缓存状态差异 | HPA 当前 1 副本；实验期间通常也是 1 副本 | 手动扩到 2–3 副本后重复 Week 3 实验 |
| Prometheus HA/远端存储 | 单副本 + local-path | 远端存储/Thanos 等 |
| Alertmanager 路由/去重/静默 | 未部署 | 部署 Alertmanager 或 Grafana Alerting |
| PVC 快照/备份恢复 | local-path 没有快照能力 | 支持快照的 StorageClass 或备份工具 |
| Ingress/LoadBalancer/TLS | NodePort 宿主不可达，未部署 Ingress | Ingress Controller + 证书 |
| DB 主备/故障切换 | 单实例 Postgres | 托管数据库或 Patroni 等 |

**可以部分验证的项**

- 删除 Pod、kill 容器、`kubectl scale`、移除 Service endpoint：可以验证控制器自愈和降级。
- 删除 `demo-db` Pod：可以验证“空库”行为，但它会**真的丢数据**；当前没有备份，除非先导出数据，否则不要做。
- 节点 drain：单节点上会驱逐所有 Pod，不能代表生产的高可用行为；只适合验证“全部重建”的恢复流程。

**结论**：Week 4 后续的故障场景应优先选择“单节点可验证、且不破坏数据”的实验；节点级、AZ 级、DB 主备切换等，明确标注为“架构推演，未实测”，不要用单节点结果冒充高可用验证。

---

## 小结

- 架构上，这是“单节点 + 单副本 + 弱持久化”的实验环境；它能很好地演示 Pod 自愈、HPA、熔断和降级，但不能证明节点级高可用。
- 最大的业务风险是 `demo-db`：无 PVC、无备份、无资源限制，且 readiness 只探 TCP；Pod 重建就是空库，空库还可能通过健康检查。
- 最大的检测风险是“只抓 ready Pod + 依赖 target 样本的告警”：整站挂掉时 target 消失，告警可能全不响；需要 `absent` 告警、外部探针和 Alertmanager。
- 4.28 已把 4.27 的 SPOF 清单转成 10 个可执行场景；4.28.1 复现了“整站挂掉、现有告警 0 firing”；4.28.2 补上 `PetClinicTargetDown`，复测 MTTD 2 分 15 秒，恢复后自动解除。下一步 4.29 检查资源分配和自动扩缩容策略；4.30 补齐外部探针、Alertmanager 和完整告警要求；4.32 汇总成 PRR；4.33 为关键决策写 ADR。
