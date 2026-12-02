# Week 3 故障演练：下游整体宕机

日期：2026-12-02（UTC）  
环境：Docker Desktop Kubernetes v1.36.4，单节点；namespace `petclinic`；应用与 downstream 均为 `petclinic:v17`，各 1 副本；HPA 在演练期间移除。  
演练依据：`docs/setup.md` 4.18、4.23–4.26。

## 一句话总结

把 `petclinic-downstream` 缩到 0 副本，模拟依赖服务完全不可用：应用在 **41 秒**内由熔断告警发现，**7 分 30 秒**后服务恢复，全程 HTTP 200 降级、没有 5xx，也没有影响应用自身的存活。这次演练同时暴露了三个值得写进 runbook 的细节：**COUNT_BASED 窗口会保留旧失败、降级缓存在 5 分钟后过期、告警恢复比故障恢复慢半拍**。

## 演练场景

- 故障：下游 `petclinic-downstream` Deployment 缩到 0，Service 没有 endpoint。
- 负载：应用 Pod 内 1 次/秒调用 `/demo/call?mode=ok`。
- 预期：连接失败 → 熔断 CLOSED → OPEN → fallback 降级 → 告警 → 扩容恢复 → HALF_OPEN 探针成功 → CLOSED。

## 时间线（UTC；本地时间 = UTC+8）

| 时间 | 事件 | 证据 |
|---|---|---|
| 08:01:53 | 注入：`kubectl scale ... --replicas=0` | 下游 Pod 列表为空 |
| 08:02:02–03 | 最后一批健康调用，trace 3 Span | Jaeger |
| 08:02:04 | 首个降级响应；`ResourceAccessException` / `HttpConnectTimeoutException`，`circuit=CLOSED` | 负载循环输出；应用日志 |
| 08:02:06 | 熔断 OPEN（窗口内第 5 次失败） | 响应 `circuit=OPEN` |
| 08:02:07–16 | OPEN：`CallNotPermittedException`；trace 只剩根 Span | Jaeger |
| 08:02:17 | 自动 HALF_OPEN，3 次探针连接失败 → 回到 OPEN | 响应 `circuit=HALF_OPEN` |
| 08:02:34 | `PetClinicDownstreamCircuitBreakerOpen` firing | Prometheus `ALERTS` |
| 08:03:16 | `PetClinicHighDegradedRatio` 进入 pending | `ALERTS.activeAt` |
| 08:05:26 | `PetClinicHighDegradedRatio` firing | Prometheus `ALERTS` |
| ~08:07:03 | fallback 缓存超过 `max-stale-ms=5min`，`source` 从 `cache` 变为 `default` | 负载循环输出 |
| 08:09:01 | 恢复：`kubectl scale ... --replicas=1` | 用户记录 |
| 08:09:10 | 仍 OPEN；HALF_OPEN 探针连到未就绪 Pod，再次 OPEN | 负载循环输出 |
| 08:09:23 | 新 Pod 返回首个成功响应 | 响应 `instance=...fqxh5` |
| ~08:09:25–35 | 3 次成功探针后熔断 CLOSED | 状态指标 08:09:51 首次显示 closed |
| 08:10:33 | `CircuitBreakerOpen` 最后一个 firing 样本 | 约 1m25s 后解除 |
| 08:13:18 | `HighDegradedRatio` 最后一个 firing 样本 | 约 4m10s 后解除 |

## 检测与定位

### 1. 应用侧：HTTP 200 也可能是故障

降级响应示例：

```json
{"status":"degraded","degraded":true,"source":"cache","error":"CallNotPermittedException","circuit":"OPEN"}
```

- `status=degraded` 是业务失败信号；HTTP 状态码仍是 200。
- `error` 区分两种阶段：连接阶段是 `ResourceAccessException`（`HttpConnectTimeoutException` / `ConnectException`），熔断 OPEN 后是 `CallNotPermittedException`（请求根本没发出去）。
- `circuit` 直接给出当前状态，适合在排障时快速判断是否已经短路。
- `source=cache` 表示还在用最近一次成功响应；超过 5 分钟后变成 `source=default`，内容退化为 `status=unavailable`。

### 2. Prometheus：几条互相印证的曲线

- `resilience4j_circuitbreaker_state{name="downstream",state="open"} == 1`：最直接的“熔断已打开”。
- `resilience4j_circuitbreaker_failure_rate`：OPEN 期间因为只有 HALF_OPEN 的 3 次失败探针，值会在 100% 和 -1（样本不足）之间跳动。
- `sum(rate(petclinic_downstream_degraded_total[5m])) / sum(rate(http_server_requests_seconds_count{uri="/demo/call"}[5m]))`：降级比例；5 分钟窗口从 0 爬升到约 100%。
- `slo:availability:ratio5m`：可用性 SLI 同步下降（08:06 约 28.7%）。
- `ALERTS{alertstate="firing"}`：08:02:34 出现 critical，08:05:26 出现 warning。

### 3. Jaeger：Span 形态直接说明“请求有没有发出去”

| 阶段 | Span 数 | 形态 |
|---|---|---|
| 健康 | 3 | root → client → downstream server |
| 连接失败 | 2 | root + client `error=true` / `otel.status_code=ERROR` |
| 熔断 OPEN | 1 | 只有 root；fallback 短路，没有 client Span |
| HALF_OPEN 探针 | 2 | root + client ERROR（探针真的去连了） |

关键点：**根 Span 通常没有 error**（fallback 返回 200），必须看 client Span；**OPEN 时 Span 变少不代表健康**，而是请求根本没发出去。

### 4. 日志

`kubectl logs -n petclinic deploy/petclinic | grep 'downstream degraded'` 能看到每次 fallback 的 error、circuit、ageMs；日志里的 trace ID 可以和 Jaeger 对上。

## 根因

直接原因：下游 Deployment 被缩到 0，Service 没有 endpoint，应用连接被拒/超时。

放大因素（实验配置，不是线上故障的根因）：

- 连接失败不在 Retry 的 `retry-exceptions` 里，所以每次调用只尝试 1 次；如果是下游 503，会重试 3 次，熔断窗口消耗更快。
- 熔断器 `COUNT_BASED`、窗口 10、最少 5 次调用：5 次失败即可达到 50% 阈值。
- fallback 缓存 5 分钟过期：长时间故障时，降级内容会从“最近一次真实数据”退化为静态默认值。

## MTTD / MTTR

| 指标 | 数值 | 计算 |
|---|---|---|
| MTTD（critical 告警） | 41 秒 | 08:02:34 − 08:01:53 |
| MTTD（SLI 告警） | 3 分 33 秒 | 08:05:26 − 08:01:53 |
| 缓解时间（执行扩容） | 7 分 08 秒 | 08:09:01 − 08:01:53 |
| MTTR（首个成功响应） | 7 分 30 秒 | 08:09:23 − 08:01:53 |
| 告警全部解除 | 11 分 40 秒 | 08:13:33 − 08:01:53 |

告警恢复节奏：

- `CircuitBreakerOpen`：最后一次 OPEN 后 `keep_firing_for: 1m`，恢复后约 1 分 25 秒解除。
- `HighDegradedRatio`：5 分钟窗口 + `for: 2m`，恢复后约 4 分 10 秒解除。

## 做得好的

1. 熔断器按设计完成 OPEN → HALF_OPEN → CLOSED；探针失败会回到 OPEN，成功 3 次才关闭。
2. fallback 全程返回 HTTP 200，`/demo/call` 没有 5xx；应用自身 readiness/liveness 正常，没有重启。
3. critical 告警 41 秒内到达；SLI 告警虽然慢，但准确反映了 5 分钟窗口的真实影响。
4. Jaeger 三种 Span 形态清晰地区分了“连接失败 / 短路 / 探针”，定位路径很短。
5. 缓存和静态默认值两级兜底都真实执行到了；缓存过期这一行为被实际观察到。

## 待改进

1. **告警没有通知渠道**：只有 Prometheus UI/API；没有 Alertmanager，也没有 Grafana 告警面板。下一步可加 Alertmanager，或先在 Grafana 加一个查询 `ALERTS` 的表盘。
2. **COUNT_BASED 窗口会保留旧失败**：演练前的一次真实小插曲——07:37 的 `mode=error` 留下 3 次失败，07:54 加载循环第一次调用凑满 5 条（3 失败 + 2 成功 = 60%），熔断立即 OPEN。它没有影响正式演练（之后窗口已滚成 10 次成功），但说明 COUNT_BASED 窗口不会随时间过期；监控上要关注 `failure_rate=-1`（样本不足），不能只看状态。生产可考虑 `TIME_BASED`，或在发布/演练前重置熔断器。
3. **负载源要唯一**：本次注入时旧循环没有真正停止，实际是 2 次/秒，导致“第 3 次失败就 OPEN”的假象，也正好顶到 RateLimiter 的 2 次/秒上限。建议用单独的负载 Pod/Job，并在注入前确认只有一个来源。
4. **降级内容的语义要写进 runbook**：`source=default` 意味着用户拿到的是静态兜底，不是最近数据；应在告警注解或面板上明确提示。
5. **下游自身没有指标**：Prometheus 只抓 `app=petclinic`，downstream 的健康只能通过应用侧间接观察。建议给 downstream 也加抓取配置，或加合成探针。
6. **单副本限制**：演练期间移除了 HPA，熔断状态是进程内的；多副本时每个 Pod 的窗口和探针节奏不同，告警应按 pod 聚合，恢复判断要看所有副本。
7. **更快的 SLI 告警（可选）**：如果希望比 critical 熔断告警更早看到“业务降级”，可以加一条 1m 窗口、比例 >50%、`for: 1m` 的快速 warning；但要接受抖动带来的误报。

## 复盘结论（blameless）

- 这是一次**人为注入的、预期内的故障**，没有个人责任问题。
- 真正需要改的是工具和流程：告警通知、负载源管理、熔断窗口的观测、降级语义的文档化。
- Week 3 的验收问题在这次演练里都有了可引用的证据：如何发现（告警）、如何定位（指标 + 日志 + trace）、如何衡量（MTTD/MTTR）、如何改善（上面的待改进项）。
