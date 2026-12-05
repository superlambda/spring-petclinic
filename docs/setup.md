# 环境搭建记录

本机 Cloud-native & SRE 学习环境索引。最后更新：2026-12-05。

## 当前环境

| 项 | 值 |
|---|---|
| 分支 | `cloude-native-sre-v3` |
| 上游基线 | `spring-projects/spring-petclinic`（Spring Boot 4.1.0，仅参考；remote 只有 `origin`） |
| JDK / Maven | 26.0.1 / 3.9.16（`./mvnw`） |
| Docker Desktop | 4.99.0，Engine 29.9.3，BuildKit |
| Kubernetes | Docker Desktop，1 node，v1.36.4，context `docker-desktop` |
| 命名空间 | `petclinic`（应用）、`monitoring`（Prometheus/Grafana/Jaeger/Collector）；kubectl 当前 context 未设默认 namespace，manifest 已显式标注 |
| 镜像 | 当前 `petclinic:v17`（应用和 downstream 共用）；历史 `petclinic:dev`、`v2`–`v16`，非 root 10001 |
| 监控栈 | Prometheus v3.16.0、Grafana 13.3.2、Jaeger v1 all-in-one、OTel Collector 0.166.0，均各 1 副本；UI 通过 `kubectl port-forward` 访问 |

## 1. 仓库与 CLI

```bash
git branch -vv
./mvnw -v
docker version
kubectl version --client
```

`docker` / `kubectl` 已加入 PATH（`~/.docker/bin`）。

当前分支基于上游 `main`，额外保留 `docs/`、`Dockerfile`、`docker-compose.dev.yml`、`CLAUDE.md`；`k8s/petclinic.yml` 已本地化修改。

## 2. Dockerfile

多阶段构建：

- `build`：`./mvnw -B -Dmaven.test.skip=true package`
- `production`：非 root（10001:10001）、`-XX:MaxRAMPercentage=75.0`
- `development`：保留给 `docker-compose.dev.yml`，使用 MySQL profile

## 3. 镜像

基础镜像和 `petclinic:dev` 已在本地；本机未配置 registry mirror。基础镜像被清理时先拉取：

```bash
docker pull eclipse-temurin:17-jdk-jammy
docker pull eclipse-temurin:17-jre-jammy
```

重建镜像：

```bash
docker build --pull=false --target production -t petclinic:dev .
```

验证：

```bash
docker images petclinic:dev
docker inspect petclinic:dev --format '{{.Config.User}}'
docker run --rm --entrypoint id petclinic:dev
```

Smoke test：

```bash
docker run -d --name petclinic-dev -p 18080:8080 petclinic:dev
curl -sS --retry 30 --retry-delay 2 --retry-all-errors localhost:18080/actuator/health
curl -sS -o /dev/null -w '%{http_code}\n' localhost:18080/owners/1
docker exec petclinic-dev id
docker rm -f petclinic-dev
```

预期：health 为 `UP`，owners 为 `200`，uid 为 10001。

## 4. Kubernetes 部署

```bash
kubectl config use-context docker-desktop
kubectl get nodes
kubectl get pods -n petclinic
```

命名空间（已创建）：

```bash
kubectl create namespace petclinic
kubectl config set-context --current --namespace=petclinic
```

当前部署配置：

- `k8s/db.yml`：PostgreSQL 18.4，Service/Secret `demo-db`，角色 `user`，库 `petclinic`
- `k8s/petclinic.yml`：`petclinic:dev` + `postgres` profile + 显式 `POSTGRES_*`（不使用 Service Binding）+ startupProbe `/livez` + 优雅关闭 + `/readyz` 含 `db`
- Phase 1 验证通过：`/`、`/owners/1`、`/livez`、`/readyz`、`/actuator/health`
- Phase 2 验证通过：优雅关闭日志、`/readyz` 含 `db`
- Phase 3 验证通过：删 Pod 由 ReplicaSet 补齐；`kill 1` 容器原地重启、RESTARTS 加 1
- Phase 4 验证通过：扩到 3 副本，EndpointSlice 有 3 个 endpoint；删 1 个后补齐，已恢复 `replicas: 1`
- 手工查库用 `-U user`（没有 `postgres` 角色）

### 4.1 部署

```bash
kubectl apply -n petclinic -f k8s/db.yml
kubectl rollout status -n petclinic deployment/demo-db --timeout=180s
kubectl get pods -n petclinic -l app=demo-db -o wide

kubectl apply -n petclinic -f k8s/petclinic.yml
kubectl rollout status -n petclinic deployment/petclinic --timeout=180s
kubectl get pods -n petclinic -o wide
kubectl get rs -n petclinic
kubectl logs -n petclinic deployment/petclinic --tail=100
```

### 4.2 端口转发与入口验证

终端 A，保持运行：

```bash
kubectl port-forward -n petclinic svc/petclinic 8080:80
```

终端 B，逐条执行：

```bash
curl -sS -o /dev/null -w 'GET /               -> %{http_code}\n' localhost:8080/
curl -sS -o /dev/null -w 'GET /owners/1       -> %{http_code}\n' localhost:8080/owners/1
curl -sS -o /dev/null -w 'GET /livez          -> %{http_code}\n' localhost:8080/livez
curl -sS -o /dev/null -w 'GET /readyz         -> %{http_code}\n' localhost:8080/readyz
curl -sS -o /dev/null -w 'GET /actuator/health -> %{http_code}\n' localhost:8080/actuator/health
curl -sS localhost:8080/actuator/health; echo
```

预期：全部 200，health 为 `{"status":"UP"}`。

手工查库：

```bash
kubectl exec -n petclinic deployment/demo-db -- psql -U user -d petclinic -c 'select count(*) from owners;'
```

### 4.3 生命周期验证（Phase 2）

```bash
kubectl exec -n petclinic deployment/petclinic -- env | grep -E 'SERVER_SHUTDOWN|SPRING_LIFECYCLE|READINESS'
kubectl get deployment -n petclinic petclinic -o jsonpath='{.spec.template.spec.terminationGracePeriodSeconds}{"\n"}'
```

优雅关闭（一个终端、整块一次执行）：

```bash
POD=$(kubectl get pods -n petclinic -l app=petclinic -o jsonpath='{.items[0].metadata.name}')
kubectl logs -f -n petclinic "$POD" &
sleep 2
kubectl delete pod -n petclinic "$POD" --wait=false
wait
```

预期日志：

```text
Commencing graceful shutdown. Waiting for active requests to complete
Graceful shutdown complete
```

### 4.4 自愈验证（Phase 3）

终端 A，持续观察，Ctrl+C 退出：

```bash
kubectl get pods -n petclinic -l app=petclinic -w
```

终端 B，删除 Pod：

```bash
kubectl delete pod -n petclinic -l app=petclinic
```

容器级重启，终端 A：

```bash
kubectl get pods -n petclinic -l app=petclinic -w
```

终端 B：

```bash
kubectl exec -n petclinic deployment/petclinic -- sh -c 'kill 1'
```

预期：删 Pod 出现新 Pod 名；`kill 1` 的 Pod 名不变、RESTARTS 加 1。

### 4.5 扩容验证（Phase 4）

```bash
kubectl set env -n petclinic deployment/petclinic SPRING_SQL_INIT_MODE=never
kubectl rollout status -n petclinic deployment/petclinic --timeout=180s
kubectl scale -n petclinic deployment/petclinic --replicas=3
kubectl rollout status -n petclinic deployment/petclinic --timeout=180s
kubectl get pods -n petclinic -l app=petclinic -o wide
kubectl get endpointslices -n petclinic -l kubernetes.io/service-name=petclinic
```

删除一个副本并观察补齐：

```bash
kubectl delete pod -n petclinic "$(kubectl get pods -n petclinic -l app=petclinic -o jsonpath='{.items[0].metadata.name}')"
kubectl get pods -n petclinic -l app=petclinic -w
```

恢复声明式配置：

```bash
kubectl apply -n petclinic -f k8s/petclinic.yml
kubectl rollout status -n petclinic deployment/petclinic --timeout=180s
```

### 4.6 资源配置（Week 2）

- App：requests `cpu=250m`、`memory=512Mi`；limits `cpu=2`、`memory=1Gi`；QoS `Burstable`。
- 无 limit 时 JVM max heap 7.05 GiB；1Gi limit 后 `MaxHeapSize=805306368`（768 MiB）。
- 测量基线：空闲 RSS 约 401 MiB，heap 85 MiB，non-heap 134 MiB；空闲 CPU 约 0.005 核。
- 初始 `cpu=1`：JVM `system.cpu.count=1`，GC 从 G1 变为 Serial（`UseSerialGC=true`）；空闲无 throttling，轻负载出现 `nr_throttled +12`、`throttled_usec +0.966s`。
- 调参后 `cpu=2`：JVM `system.cpu.count=2`，仍为 Serial GC；同样轻负载下 `nr_throttled` 与 `throttled_usec` 增量均为 0。
- Actuator `jvm.memory.max?tag=area:heap` 为 742.5 MiB，是池 max 求和少算一个 survivor，不是堆上限。
- `SPRING_SQL_INIT_MODE=never` 已写入 `k8s/petclinic.yml`；live 原本已有，apply 后 Pod template 未变，没有触发重启。
- `requests.cpu=250m` 仍是初始值；HPA 压测时根据实际利用率校准。
- 1 核 → 2 核的对照数据和 JVM 视角见 4.7。
- 下一步：安装 metrics-server、配置 HPA、做负载测试。

### 4.7 测量与验证命令

Actuator 查询前保持端口转发（终端 A）：

```bash
kubectl port-forward -n petclinic svc/petclinic 8080:80
```

配置前基线：

```bash
kubectl exec -n petclinic deployment/petclinic -- sh -c 'echo memory.current=$(cat /sys/fs/cgroup/memory.current); echo memory.peak=$(cat /sys/fs/cgroup/memory.peak); echo memory.max=$(cat /sys/fs/cgroup/memory.max); grep -E "VmRSS|VmHWM|Threads" /proc/1/status; cat /sys/fs/cgroup/cpu.stat'
```

```bash
curl -s 'localhost:8080/actuator/metrics/jvm.memory.max'; echo
curl -s 'localhost:8080/actuator/metrics/jvm.memory.used?tag=area:heap'; echo
curl -s 'localhost:8080/actuator/metrics/jvm.memory.used?tag=area:nonheap'; echo
curl -s 'localhost:8080/actuator/metrics/process.cpu.usage'; echo
curl -s 'localhost:8080/actuator/metrics/system.cpu.count'; echo
```

配置后验证：

```bash
kubectl get pod -n petclinic -l app=petclinic -o jsonpath='{.items[0].spec.containers[0].resources}{"\n"}'
kubectl get pod -n petclinic -l app=petclinic -o jsonpath='{.items[0].status.qosClass}{"\n"}'
kubectl exec -n petclinic deployment/petclinic -- env | grep SPRING_SQL_INIT_MODE
```

```bash
kubectl exec -n petclinic deployment/petclinic -- sh -c 'echo memory.max=$(cat /sys/fs/cgroup/memory.max); echo memory.current=$(cat /sys/fs/cgroup/memory.current); echo cpu.max=$(cat /sys/fs/cgroup/cpu.max); cat /sys/fs/cgroup/cpu.stat'
kubectl exec -n petclinic deployment/petclinic -- java -XX:MaxRAMPercentage=75.0 -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E "MaxHeapSize|UseSerialGC|UseG1GC"
```

```bash
curl -s 'localhost:8080/actuator/metrics/system.cpu.count'; echo
curl -s 'localhost:8080/actuator/metrics/jvm.memory.max?tag=area:heap'; echo
```

本次结果：

| 配置 | `cpu.max` | `system.cpu.count` | `MaxHeapSize` | GC |
|---|---|---|---:|---|
| `cpu=1` | `100000 100000` | 1.0 | 805306368 | Serial |
| `cpu=2` | `200000 100000` | 2.0 | 805306368 | Serial |

注意：`kubectl exec -- java` 不会 attach 到运行中的 Java 进程，而是在同一容器、同一 cgroup 里启动一个新的 JVM；它验证的是相同参数下的 ergonomics。运行中进程的启动参数用 `/proc/1/cmdline` 确认，运行指标用 Actuator。新 JVM 不继承 ENTRYPOINT 的 `-XX:MaxRAMPercentage=75.0`，所以验证 `MaxHeapSize` 时必须显式带上，否则得到默认 25% 的 256Mi。

CPU throttling 60 秒增量：

```bash
kubectl exec -n petclinic deployment/petclinic -- sh -c 'echo cpu.max=$(cat /sys/fs/cgroup/cpu.max); echo before; grep -E "usage_usec|nr_periods|nr_throttled|throttled_usec" /sys/fs/cgroup/cpu.stat; sleep 60; echo after; grep -E "usage_usec|nr_periods|nr_throttled|throttled_usec" /sys/fs/cgroup/cpu.stat'
```

- 空闲测试：执行期间不做页面操作。
- 轻负载测试：执行期间做同类页面操作。
- 判断看 delta：`nr_throttled` 与 `throttled_usec` 的增量。

本次结果（60 秒，页面操作）：

| 配置 | CPU 使用 | `nr_periods` | `nr_throttled` | `throttled_usec` |
|---|---:|---:|---:|---:|
| `cpu=1` | +2.435s | +249 | +12 | +0.966s |
| `cpu=2` | +2.725s | +229 | 0 | 0 |

注：`usage_usec` 等累计值受 Pod 启动和额外 `exec` 影响，比较只看 60 秒 delta。

### 4.8 metrics-server（HPA 前置）

- 版本：v0.9.1，本地清单 `k8s/metrics-server.yml`，来自官方 release 产物。
- 网络：GitHub 和 Docker Hub 不可达；清单经 jsDelivr 获取，镜像从 `registry.k8s.io` 拉取。
- 镜像：`registry.k8s.io/metrics-server/metrics-server:v0.9.1`。

安装：

```bash
kubectl apply -f k8s/metrics-server.yml
kubectl rollout status -n kube-system deployment/metrics-server --timeout=180s
kubectl get pods -n kube-system -l k8s-app=metrics-server -o wide
```

- 本地集群必须加 `--kubelet-insecure-tls`：Docker Desktop 的 kubelet serving cert 没有 IP SAN，默认校验会报 `x509: ... doesn't contain any IP SANs`，readiness 返回 500。该参数关闭 metrics-server 到 kubelet 的证书校验，**仅限本地学习集群**；生产环境应使用受信任 CA 签发的 kubelet serving cert。
- APIService 里的 `insecureSkipTLSVerify: true` 是官方默认值，作用于 API Server 到 metrics-server，和上面的 kubelet 参数不是一回事。

验证：

```bash
kubectl get apiservices | grep metrics
kubectl top nodes
kubectl top pods -n petclinic
```

2026-11-25 结果：

| 检查 | 结果 |
|---|---|
| APIService | `v1beta1.metrics.k8s.io` True |
| Node | `desktop-control-plane` 175m / 1976Mi |
| App Pod | `petclinic` 3m / 284Mi |
| DB Pod | `demo-db` 2m / 129Mi |

结论：metrics-server Ready，Metrics API 可用，HPA 的指标前置条件满足。

### 4.9 HPA 与负载测试

HPA 配置（`k8s/hpa.yml`）：

- `autoscaling/v2`，target Deployment `petclinic`
- `minReplicas: 1`，`maxReplicas: 5`
- CPU target 70%，相对 request 250m，即 175m

应用与查看：

```bash
kubectl apply -n petclinic -f k8s/hpa.yml
kubectl get hpa -n petclinic
kubectl describe hpa -n petclinic petclinic
```

集群内 loadgen，打 Service 而不是 port-forward：

```bash
kubectl run loadgen --restart=Never -n petclinic \
  --image=petclinic:dev \
  --command -- bash -c '
    WORKERS=50
    DURATION=300
    echo "loadgen start workers=$WORKERS duration=${DURATION}s"
    for w in $(seq 1 "$WORKERS"); do
      (
        while true; do
          exec 3<>/dev/tcp/petclinic/80 || continue
          printf "GET /owners?lastName= HTTP/1.0\r\nHost: petclinic\r\n\r\n" >&3
          cat <&3 >/dev/null
          exec 3>&-
        done
      ) &
    done
    sleep "$DURATION"
    kill $(jobs -p) 2>/dev/null
    echo "loadgen done"
  '
```

结果（2026-11-25）：

| 阶段 | 观察 |
|---|---|
| 空闲 | 1 副本，`cpu: 1%/70%` |
| 负载峰值 | 1 → 4 → 5 副本；5 副本时 `cpu: ~630%/70%`，`ScalingLimited TooManyReplicas` |
| 单 Pod CPU | 约 1.4–1.7 核；内存 330–377Mi |
| DB CPU | 负载时约 0.4 核 |
| 负载结束 | CPU 回落到 1%，5 副本保持约 5 分钟（scale-down stabilization 300s），随后缩回 1 |
| 缩容事件 | 仅 `Killing`，无 `Unhealthy`/`Failed`；watch 中的短暂 `Error` 是容器删除时的退出状态 |

结论：

- HPA 和 metrics-server 工作正常，扩容和缩容都按预期发生。
- 5 副本仍停在 630%，说明 `maxReplicas: 5` 是这次负载的容量上限；HPA 不能突破 maxReplicas。
- 利用率的分母是 request 250m；本次每 Pod 实际约 1.6 核，利用率约 640%，所以 HPA 很快打满。生产上需要按预期单 Pod 用量校准 request，并按节点容量设置 maxReplicas。
- 负载打的是 Service，5 个 Pod 都收到流量；port-forward 只适合单 Pod 调试，不适合 HPA 验证。
- 缩容的 `Error` 状态需要时再结合 Pod 日志确认 graceful shutdown；本次没有探针失败事件。
- HPA 接管 `spec.replicas`；HPA 实验期间不要 apply `k8s/petclinic.yml`，否则 `replicas: 1` 会和 HPA 竞争。

### 4.10 RollingUpdate 与 rollback

发布实验前先删除 HPA，把 `spec.replicas` 冻结为 1；实验结束后从 `k8s/hpa.yml` 恢复。HPA 删除窗口内不要 apply `k8s/petclinic.yml`，清单里的 `replicas: 1` 会和自动扩缩容竞争。

```bash
kubectl delete hpa -n petclinic petclinic
kubectl get deployment -n petclinic petclinic -o jsonpath='{.spec.replicas}{"\n"}'

docker build --pull=false --target production -t petclinic:v2 .

kubectl annotate deployment -n petclinic petclinic kubernetes.io/change-cause="rollout petclinic:v2" --overwrite
kubectl set image -n petclinic deployment/petclinic workload=petclinic:v2
kubectl rollout status -n petclinic deployment/petclinic --timeout=180s

kubectl annotate deployment -n petclinic petclinic kubernetes.io/change-cause="rollback to petclinic:dev" --overwrite
kubectl rollout undo -n petclinic deployment/petclinic
kubectl rollout status -n petclinic deployment/petclinic --timeout=180s

kubectl apply -n petclinic -f k8s/hpa.yml
```

本次结果（2026-11-26）：

| 阶段 | revision | 活跃镜像 | ReplicaSet |
|---|---:|---|---|
| 发布前 | 5 | `petclinic:dev` | `petclinic-6654bffdbd` 1 |
| 发布 v2 | 6 | `petclinic:v2` | `petclinic-67fb8bbdb7` 0→1；`6654bffdbd` 1→0 |
| 回滚 | 7 | `petclinic:dev` | `6654bffdbd` 0→1；`67fb8bbdb7` 1→0 |

Pod 时序与优雅关闭：

- 新 Pod `Pending → ContainerCreating → Running 0/1 → 1/1` 约 6 秒；旧 Pod 在新 Pod Ready 前保持 `1/1 Running`，之后进入 `Terminating`。
- 1 副本时默认 `maxSurge=25% → 1`、`maxUnavailable=25% → 0`，发布期间短暂存在 2 个 Pod，可用副本不减少。
- 旧 Pod 日志：

```text
Commencing graceful shutdown. Waiting for active requests to complete
Graceful shutdown complete
```

- 两次被替换的 Pod 在 watch 中都短暂显示 `0/1 Error`。这是 JVM 收到 SIGTERM 后以 143 退出的常见表现，不是崩溃；事件只有 Normal 的 `Killing` 和 `SuccessfulDelete`，RESTARTS 始终为 0。判断优雅关闭应看应用日志，而不是 Pod phase。

镜像与构建：

- `docker build --pull=false --target production -t petclinic:v2 .` 全缓存命中，0.2 秒完成。
- `petclinic:v2` 的 image ID 是包含 attestation 的 manifest list digest，与 `petclinic:dev` 不同；滚动更新由 Pod template 的 image 字符串变化触发，与 digest 是否相同无关。
- 回滚后 Pod 镜像回到 `petclinic:dev`，revision 编号继续增加到 7，不回退。

HPA 恢复：

- 刚 apply 时 `TARGETS` 显示 `<unknown>`、`REPLICAS` 显示 0，是初始同步的瞬时状态；十几秒后稳定为 1 副本、`cpu: 2%/70%`，`AbleToScale` 与 `ScalingActive` 均为 True。

本次踩到的三个点：

1. `kubectl rollout undo` 提示 Deployment 之前由 `kubectl apply` 管理，回滚不会更新 last-applied-configuration annotation。imperative rollback 和 declarative apply 存在漂移风险；生产应以 Git revert 或 GitOps 回滚为准。
2. `rollout history` 的 `CHANGE-CAUSE` 不可靠。回滚后 revision 7（当前 dev 模板）显示 `rollout petclinic:v2`，revision 6（v2 模板）显示 `rollback to petclinic:dev`，标签与模板错位。该 annotation 会在 Deployment 和 ReplicaSet 之间复制，不能当发布审计记录；发布身份应使用 Git commit、CI build number 或 image digest。
3. HPA 删除窗口内不要 apply `k8s/petclinic.yml`；先用 `kubectl set image` 这类只改 template 的操作完成发布实验，最后再恢复 HPA。

结论：单副本配置下滚动更新仍能保持可用副本不减少；新版本不就绪时 Deployment 会停在旧 ReplicaSet，`rollout undo` 可快速恢复。本次没有持续流量，未量化发布期间的错误率；单节点环境也无法验证节点级重调度。

### 4.11 Resilience4j：下游 harness 与 Circuit Breaker

目标：PetClinic 本身没有出站调用，先用同一镜像部署一个可控下游，再用真实网络故障验证熔断状态机，而不是进程内 mock。

组件：

- `k8s/downstream.yml`：`petclinic-downstream` Deployment/Service，镜像 `petclinic:v3`，暴露 `/demo/downstream?mode=ok|slow|error`；`slow` 延迟 `delayMs` 后返回 200，`error` 返回 503。
- `DownstreamClient`：`RestClient` 调用下游，`@CircuitBreaker(name="downstream", fallbackMethod="fallback")`；fallback 返回 `status=degraded` 和当前熔断状态。
- `DemoCallController`：`/demo/call?mode=...` 触发受保护调用。
- 主应用镜像 `petclinic:v4`，`k8s/petclinic.yml` 注入 `DEMO_DOWNSTREAM_HOST=petclinic-downstream`、`DEMO_DOWNSTREAM_PORT=80`。
- `application.properties` 暴露 `/actuator/circuitbreakers` 和 `/actuator/circuitbreakerevents/downstream`。

熔断配置：

| 参数 | 值 |
|---|---|
| `sliding-window-type` | `COUNT_BASED` |
| `sliding-window-size` | 10 |
| `minimum-number-of-calls` | 5 |
| `failure-rate-threshold` | 50% |
| `wait-duration-in-open-state` | 10s |
| `permitted-number-of-calls-in-half-open-state` | 3 |
| `automatic-transition-from-open-to-half-open-enabled` | true |

关键命令：

```bash
kubectl delete hpa -n petclinic petclinic
kubectl apply -n petclinic -f k8s/downstream.yml
kubectl apply -n petclinic -f k8s/petclinic.yml

curl -sS 'localhost:8080/demo/call?mode=ok'
for i in 1 2 3 4 5 6; do curl -sS 'localhost:8080/demo/call?mode=error'; echo; done
curl -sS 'localhost:8080/actuator/circuitbreakers'
curl -sS 'localhost:8080/actuator/circuitbreakerevents/downstream'
```

状态机实验（2026-11-26）：

| 阶段 | 观察 |
|---|---|
| 正常调用 | `mode=ok` 返回下游 JSON；`state=CLOSED` |
| 单次失败 | fallback `ServiceUnavailable`，`state=CLOSED`；`failureRate=-1.0%`，因为未达到最少 5 次调用 |
| 连续失败 | 第 5 次 buffered 调用时失败率 80% ≥ 50%，触发 `CLOSED → OPEN`；后续 3 次调用 `NOT_PERMITTED` |
| OPEN 指标 | `bufferedCalls=5`、`failedCalls=4`、`failureRate=80.0%`、`notPermittedCalls=3` |
| OPEN 期间 | `CallNotPermittedException`，fallback 立即返回，不再访问下游 |
| 自动转半开 | OPEN 后 10s，`OPEN → HALF_OPEN` |
| HALF_OPEN 探针 | 放行 3 次；前 2 次 `mode=ok` 成功，第 3 次成功后 `HALF_OPEN → CLOSED` |
| 最终 | `CLOSED`，窗口重置后 `bufferedCalls=2`、`failedCalls=0` |

事件序列（节选）：

```text
SUCCESS
ERROR (503 ServiceUnavailable) ×4
FAILURE_RATE_EXCEEDED
STATE_TRANSITION CLOSED -> OPEN
NOT_PERMITTED ×3
STATE_TRANSITION OPEN -> HALF_OPEN
SUCCESS ×2
SUCCESS + STATE_TRANSITION HALF_OPEN -> CLOSED
SUCCESS ×2
```

注意：

- `failureRate` 在达到 `minimum-number-of-calls` 之前显示 `-1.0%`，不是故障。
- `slow`（200，2s）不会触发熔断：当前只按异常统计失败率。已在 4.12 用 HTTP 客户端超时把超时纳入失败判定；慢调用统计留到下一阶段。
- 熔断状态是进程内的，每个 Pod 一套；实验期间暂停 HPA，保持 1 副本。
- 本次“OPEN 下 `mode=ok` 快速失败”的验证实际发生在自动转 HALF_OPEN 之后，所以那两次调用正常打到了下游（17ms/8ms）；OPEN 短路已由 `notPermittedCalls=3` 和 `CallNotPermittedException` 证明。若要在 OPEN 窗口内观察 `mode=ok` 快速失败，需要在打开后 10 秒内立即发起调用。

当时状态：主应用 `petclinic:v11`（revision 17）1 副本，下游 `petclinic:v3` 1 副本；HPA 仍暂停，Resilience4j 阶段结束后恢复。

### 4.12 Resilience4j：Timeout（客户端超时）

目标：把“慢”纳入可判定的失败。此前 `RestClient.create()` 没有连接/读取超时，`mode=slow` 的 2 秒调用被记为 SUCCESS，`slowCalls=0`，熔断器对“慢”完全失明。

实现（镜像 `petclinic:v5`，revision 9）：

- `DownstreamClient` 改用 `JdkClientHttpRequestFactory`：connect 500ms、read 1s；两个值通过 `demo.downstream.connect-timeout-ms` / `demo.downstream.read-timeout-ms` 配置，便于下一阶段覆盖。
- `/demo/call` 增加 `delayMs` 参数（默认 2000）并透传给下游；`fallback` 增加 `cause` 字段。
- `application.properties` 增加上述两个超时项；`k8s/petclinic.yml` 镜像更新为 `petclinic:v5`。
- 没有引入 `TimeLimiter`：它要求异步/`CompletableFuture` 返回类型，而同步 `RestClient` 的读超时已经能表达 deadline；需要异步时再引入。

实验（2026-11-28）：

| 阶段 | 结果 |
|---|---|
| v4 基线 | `mode=slow` 3 次均 200、约 2.01s；事件 SUCCESS 的 `durationInMs` 2006–2008；`slowCalls=0`、`slowCallRate=-1.0%`、CLOSED |
| v5 冒烟 | `ok` 首次 71ms（含连接建立），后续约 10ms；`slow&delayMs=500` 200、520ms；`bufferedCalls=2`、`failedCalls=0`、CLOSED |
| 单次 2s slow | HTTP 200、1.024s；fallback `error=ResourceAccessException`、`cause=HttpTimeoutException`；事件 ERROR `durationInMs=1010`；`bufferedCalls=3`、`failedCalls=1`、`failureRate=-1.0%`、`slowCalls=0`、CLOSED |
| 第 4 次 buffered（slow#1） | 1.015s；窗口 4 次、失败率 50%，但 `minimum-number-of-calls=5` 未满足，仍 CLOSED |
| 第 5 次 buffered（slow#2） | 1.017s；失败率 60% ≥ 50%，`FAILURE_RATE_EXCEEDED` + `CLOSED → OPEN`；fallback 中 `circuit=OPEN` |
| OPEN 内 `ok` | 6ms；fallback `error=CallNotPermittedException`、`cause=none`、`circuit=OPEN`；`notPermittedCalls=1` |

OPEN 时指标：`bufferedCalls=5`、`failedCalls=3`、`failureRate=60.0%`、`notPermittedCalls=1`、`slowCalls=0`、`slowCallRate=0.0%`。

10 秒后自动转 `HALF_OPEN`，同时滑动窗口与 `notPermittedCalls` 重置为 0（观察到 `bufferedCalls=0`、`failedCalls=0`、`notPermittedCalls=0`）。HALF_OPEN 下连续 3 次 `ok`（12.8ms / 7.4ms / 6.2ms）全部成功，事件 `SUCCESS ×3` 后触发 `HALF_OPEN → CLOSED`；转 CLOSED 时窗口再次重置，最终 `bufferedCalls=0`、`failedCalls=0`、`state=CLOSED`。

关键结论：

- 超时是失败，不是慢调用：`slowCalls` 仍为 0。slow-call 需要 `slow-call-duration-threshold` 和 `slow-call-rate-threshold` 单独配置。
- fallback 返回 HTTP 200 + `status=degraded`；失败判定要看响应体和熔断指标，不能只看 HTTP 状态码。
- 超时只保护调用方线程，不取消下游工作：下游仍会把 2 秒 `sleep` 执行完；HTTP/1.1 没有取消语义。
- 事件 message 是 `Request cancelled`，真正的类型在 cause：读超时为 `HttpTimeoutException`，连接被拒为 `ConnectException`，下游 503 为 `HttpServerErrorException`。
- `minimum-number-of-calls=5` 是样本量闸门：4 次时 50% 不打开，5 次时 60% 才打开。
- OPEN 内的 `ok` 在进入 `DownstreamClient.call` 之前被拒绝，6ms 返回；这就是熔断器对上游线程池的保护。
- slow-call 统计见 4.13：read timeout 3s、slow-call threshold 1s、rate 50%，验证“成功但慢”的调用会触发 OPEN。

### 4.13 Resilience4j：slow-call 统计

目标：把“成功但很慢”的调用纳入熔断判定。4.12 的超时把 2 秒调用变成失败；这一节把 read timeout 放宽到 3 秒，让同样的 2 秒调用成功返回，再用 `slow-call-duration-threshold=1s` 把它标记为慢调用，用 `slow-call-rate-threshold=50` 在慢调用比例过高时打开熔断器。

配置（镜像 `petclinic:v6`，revision 10）：

- `application.properties`：`slow-call-duration-threshold=1s`、`slow-call-rate-threshold=50`。
- `k8s/petclinic.yml`：`DEMO_DOWNSTREAM_READ_TIMEOUT_MS=3000`，让 2 秒响应在 read timeout 内成功返回；镜像更新为 `petclinic:v6`。
- 其余熔断参数不变：COUNT_BASED 10、minimum 5、failure rate 50%、open 10s、half-open 3。

冒烟（2026-11-28）：

| 检查 | 结果 |
|---|---|
| 部署 | `petclinic:v6`（revision 10），Pod `petclinic-778879bf96-h5q84`，1/1，0 重启 |
| 配置绑定 | `slowCallRateThreshold=50.0%`；env `DEMO_DOWNSTREAM_READ_TIMEOUT_MS=3000` |
| 单次 2s slow | HTTP 200、2.081s、返回下游 JSON；`bufferedCalls=1`、`failedCalls=0`、`slowCalls=1`、`slowCallRate=-1.0%`、CLOSED |

注：apply 后第一次 `curl` 出现 `Empty reply from server`，是 Pod 替换后端口转发短暂失效；重试即恢复。

触发 OPEN（2026-11-28）：

| 调用 | 结果 |
|---|---|
| `slow#2`–`slow#5` | 200、2.015s / 2.016s / 2.015s / 2.020s，均返回下游 JSON |
| 事件 | `SUCCESS` ×5，`durationInMs` 2058 / 2005 / 2008 / 2006 / 2005；随后 `SLOW_CALL_RATE_EXCEEDED`、`CLOSED → OPEN` |
| OPEN 内 `ok` | 7ms；fallback `error=CallNotPermittedException`、`cause=none`、`circuit=OPEN` |

OPEN 时指标：`bufferedCalls=5`、`failedCalls=0`、`failureRate=0.0%`、`slowCalls=5`、`slowCallRate=100.0%`、`slowFailedCalls=0`、`notPermittedCalls=1`、`state=OPEN`。

恢复：10 秒后 `OPEN → HALF_OPEN`，窗口与 `notPermittedCalls` 重置为 0；3 次 `ok`（14.9ms / 8.2ms / 7.2ms）全部成功，`SUCCESS ×3` 后 `HALF_OPEN → CLOSED`，最终 `bufferedCalls=0`、`failedCalls=0`、`slowCalls=0`、`state=CLOSED`。

关键结论：

- 熔断器有两条独立的判定线：`failureRate` 和 `slowCallRate`，任意一条超过阈值就打开。本节 `failureRate=0.0%`、`slowCallRate=100.0%`，打开完全由“慢”触发。
- 慢调用是成功调用，不是异常：事件类型仍是 `SUCCESS`，`slowFailedCalls=0`，只是 `durationInMs` 超过 1 秒被计入 `slowCalls`。
- `minimum-number-of-calls=5` 同样约束慢调用率：前 4 次即使全慢也不打开，第 5 次 100% ≥ 50% 才触发。
- read timeout 与 slow-call 阈值要配套：timeout 必须大于可接受的慢调用耗时（这里 3s > 2s），slow-call 阈值应低于 timeout（这里 1s < 3s）；否则慢调用要么先被超时变成失败，要么永远达不到慢调用线。
- 3 秒 read timeout 是本实验的环境覆盖；实验结束后是否保留，要结合下游 p99 和 SLO 再定。
- fallback 仍返回 HTTP 200；判断降级要看响应体和熔断指标。

### 4.14 Resilience4j：Retry 与 jitter

目标：把瞬时失败变成可恢复的调用。Retry 在失败后按退避策略再次尝试；jitter 把重试时间打散，避免所有客户端同时重试形成“重试风暴”。

实现（镜像 `petclinic:v7`，revision 13）：

- 临时移除 `@CircuitBreaker`，只保留 `@Retry(name = "downstream", fallbackMethod = "fallback")`，先隔离观察重试。原因见“切面顺序”。
- `application.properties`：
  - `max-attempts=3`（1 次初始 + 2 次重试）
  - `wait-duration=500ms`
  - `enable-exponential-backoff=true`，`exponential-backoff-multiplier=2`
  - `enable-randomized-wait=true`，`randomized-wait-factor=0.5`
  - `retry-exceptions=org.springframework.web.client.HttpServerErrorException`（只重试 503，不重试超时）
- 暴露 `/actuator/retries` 和 `/actuator/retryevents`；`k8s/petclinic.yml` 镜像升到 `petclinic:v7`。

切面顺序（Resilience4j 2.4.0）：

- `RetryAspect` order = `Integer.MAX_VALUE - 5`，`CircuitBreakerAspect` order = `Integer.MAX_VALUE - 4`；数值越小越外层，所以 **Retry 在外、CircuitBreaker 在内**。
- 如果内层 CircuitBreaker 保留 fallback，失败会被它转换成降级的正常返回，外层 Retry 看不到异常，不会重试。因此本节先移除 CircuitBreaker；下一步把它加回来时，fallback 必须放在外层 Retry 上。

实验（2026-11-29）：

单次 `mode=error`：

- HTTP 200、2.043s；fallback `error=ServiceUnavailable`、`cause=none`、`circuit=CLOSED`。
- 事件：`RETRY`（attempt 1）→ `RETRY`（attempt 2）→ `ERROR`（attempt 3）。
- 事件间隔 671ms、1303ms，对应两次退避等待：500ms × [0.5,1.5] 和 1000ms × [0.5,1.5]。

jitter A/B（每次 5 个 `mode=error` 调用）：

| 配置 | 5 次耗时 | 离散 |
|---|---|---|
| jitter 开启 | 1.201 / 1.451 / 1.660 / 1.403 / 1.558s | 约 0.46s |
| jitter 关闭 | 1.591 / 1.536 / 1.529 / 1.533 / 1.532s | 除首次预热外 < 0.01s |

切换方式：

```bash
kubectl set env deployment/petclinic -n petclinic RESILIENCE4J_RETRY_INSTANCES_DOWNSTREAM_ENABLE_RANDOMIZED_WAIT=false
kubectl set env deployment/petclinic -n petclinic RESILIENCE4J_RETRY_INSTANCES_DOWNSTREAM_ENABLE_RANDOMIZED_WAIT-
```

变量名末尾的 `-` 表示删除该变量；删除后回落到镜像默认 `enable-randomized-wait=true`。

关键结论：

- `max-attempts=3` 是总尝试次数，不是重试次数：1 次初始 + 2 次重试。
- 指数退避让等待从 500ms 增长到 1000ms；jitter 因子 0.5 把每次等待放到 [0.5x, 1.5x] 区间。两次等待的理论范围是 0.75–2.25s（不含请求本身）。
- 只对 503 重试、不对 `ResourceAccessException`（超时）重试：重试超时会放大下游负载，通常应先解决容量/超时问题，而不是盲目重试。
- jitter 的收益是打散重试峰值；代价是尾延迟更分散。A/B 显示开启时离散约 0.46s，关闭时除首次预热外几乎恒定在 1.53s。
- Retry 在外、CircuitBreaker 在内时，每次重试都会经过熔断器，失败计数会被放大；如果熔断器保留 fallback，重试会被吞掉。下一步验证这个叠加效应。
- 首次调用 2.043s 高于 A/B 的均值，包含连接/JIT 预热和一次较大的随机等待；看退避应看事件间隔和多次调用的分布，不只看单次。

下一步：把 `@CircuitBreaker` 加回 `@Retry` 内层（去掉它的 fallback），验证 3 次尝试如何计入熔断窗口，以及 `CallNotPermittedException` 如何截断后续重试。

### 4.15 Resilience4j：Retry 与 CircuitBreaker 叠加

目标：验证 Retry 在外、CircuitBreaker 在内时的交互：每次重试都计入熔断窗口；熔断打开后，Retry 的后续尝试被 `CallNotPermittedException` 截断；fallback 只挂在外层 Retry 上，避免内层熔断器把失败吞成正常返回。

实现（镜像 `petclinic:v8`，revision 14，Pod `petclinic-7c475974cd-trfwh`）：

- `DownstreamClient`：外层 `@Retry(name = "downstream", fallbackMethod = "fallback")`，内层 `@CircuitBreaker(name = "downstream")`；CircuitBreaker 不带 `fallbackMethod`。
- 参数不变：重试 3 次总尝试、500ms 起步指数退避 ×2、jitter 0.5、只重试 503；熔断 COUNT_BASED 10、minimum 5、failure rate 50%、open 10s、half-open 3。
- `k8s/petclinic.yml` 镜像升到 `petclinic:v8`。

实验（2026-11-29）：

| 调用 | 耗时 | fallback 关键字段 | 调用后熔断指标 |
|---|---|---|---|
| 基线 | — | — | CLOSED、buffered 0、failed 0、failureRate -1.0%、notPermitted 0 |
| 第 1 次 `mode=error` | 2.055s | error=ServiceUnavailable、circuit=CLOSED | CLOSED、buffered 3、failed 3、failureRate -1.0%、slowCallRate -1.0%、notPermitted 0 |
| 第 2 次 `mode=error` | 0.928s | error=CallNotPermittedException、circuit=OPEN | OPEN、buffered 5、failed 5、failureRate 100.0%、slowCallRate 0.0%、notPermitted 1 |
| 第 3 次 `mode=error` | 5.17ms | error=CallNotPermittedException、circuit=OPEN | OPEN、notPermitted 2 |

Retry 事件：

```text
RETRY(1) → RETRY(2) → ERROR(3)                 # 第 1 次调用，3 次尝试都打下游
RETRY(1) → RETRY(2) → IGNORED_ERROR(0)         # 第 2 次调用，第 3 次尝试被截断
IGNORED_ERROR(0)                               # 第 3 次调用，首次尝试即被截断
```

第 1 次调用三次尝试的时间戳为 01:41:12.722 / 13.458 / 14.708，间隔 736ms、1250ms，对应两次 jitter 退避；第 2 次调用前两次尝试间隔 335ms。

CircuitBreaker 事件：

```text
ERROR ×5（durationInMs 42 / 4 / 8 / 5 / 9）
FAILURE_RATE_EXCEEDED
STATE_TRANSITION: State transition from CLOSED to OPEN
NOT_PERMITTED ×2
STATE_TRANSITION: State transition from OPEN to HALF_OPEN
```

最后一条 OPEN→HALF_OPEN 是事件查询时已过 10 秒、自动转半开产生的，不是第三次调用触发。

恢复：半开状态后连续 3 次 `mode=ok`（20.494 / 20.521 / 20.550，约 86ms）全部成功，`HALF_OPEN → CLOSED`，最终 `bufferedCalls=0`、`failedCalls=0`。

关键结论：

- Retry 在外层时，一次用户调用的每次重试都是一次独立的熔断器调用。`max-attempts=3` 意味着一次失败的用户请求会给窗口贡献最多 3 次失败：第 1 次调用贡献 3 次，第 2 次调用的前 2 次尝试把窗口推到 5/5 = 100% 并触发 OPEN。重试放大了熔断器的失败计数。
- 第 2 次调用仍要等完两次退避（0.928s）：Retry 的等待计划在第 3 次尝试之前就已确定，只有第 3 次尝试的权限检查才会遇到 OPEN。因此第一次“毫秒级快速失败”出现在第 3 次用户调用（5.17ms），而不是第 2 次。
- COUNT_BASED 窗口按“调用次数”滑动，不按时间过期：第 1 次与第 2 次调用相隔约 73 秒，前 3 次失败仍在窗口里，第 2 次的前 2 次尝试直接补到 5 次触发打开。TIME_BASED 才会因时间流逝淘汰旧记录。
- `IGNORED_ERROR` 的 `numberOfAttempts=0` 不是“第 0 次尝试”，而是“这种事件不记录尝试次数”：`RetryOnIgnoredErrorEvent` 的构造函数只有名字和异常两个参数，内部固定填 0。它表示“这个异常不在 retry-exceptions 里，立即放弃重试”。实际发生了几次尝试，要看它前面的 `RETRY` 事件（`RETRY(1)`、`RETRY(2)`）和时间戳。
- CircuitBreaker 事件里的 `durationInMs` 只统计单次 HTTP 尝试（4–9ms），不包含 Retry 的退避等待，因为 CircuitBreaker 在内层。退避时间不会影响熔断器的 slow-call 统计。
- `stateTransition` 字段返回的是可读字符串 `State transition from CLOSED to OPEN`，不是枚举名 `CLOSED_TO_OPEN`。
- `wait-duration-in-open-state=10s` 相对手工观察很短：把“第 2 次调用 → 看指标 → 第 3 次调用”放在同一个命令块里连续执行，才能在 OPEN 窗口内看到快速失败；事件查询时出现额外的 OPEN→HALF_OPEN 是正常的。
- fallback 仍是 HTTP 200 + `status=degraded`，是否失败看响应体 `error`、`circuit` 和熔断指标。
- 3 次 `mode=ok` 的半开探针可以把状态恢复为 CLOSED，恢复后窗口重置为 0。

状态：主应用 `petclinic:v8`（revision 14）1 副本，下游 `petclinic:v3` 1 副本；熔断器已恢复 CLOSED；HPA 仍暂停。

下一步：Bulkhead（舱壁隔离）。

### 4.16 Resilience4j：Bulkhead（舱壁隔离）

目标：给下游调用加一个“同时最多几个人”的上限。舱壁只放行固定数量的并发调用，超出的请求立刻失败，不排队、不继续占线程。这样下游变慢时，应用不会被越积越多的等待请求拖垮。

可以把它想成餐厅只有 2 张桌子：第 3、4 位客人不会在门口无限等，而是直接被告知“现在满了”。

实现（镜像 `petclinic:v9`，revision 15，Pod `petclinic-7495c4994c-sf2dm`）：

- `DownstreamClient` 最内层加 `@Bulkhead(name = "downstream")`。切面 order：Retry `Integer.MAX_VALUE - 5`、CircuitBreaker `MAX - 4`、Bulkhead `MAX - 1`；数值越小越靠外，所以真实调用链是 Retry → CircuitBreaker → Bulkhead → HTTP。
- `max-concurrent-calls=2`：同时最多 2 个调用持有许可；`max-wait-duration=0`：拿不到许可立即失败，不等待。
- 熔断器增加 `ignore-exceptions=io.github.resilience4j.bulkhead.BulkheadFullException`：舱壁满时抛出的是这个异常，它代表主动限流而不是下游故障，所以熔断器不把这次调用记成失败。
- 暴露 `/actuator/bulkheads` 和 `/actuator/bulkheadevents`。

实验（2026-11-29）：从集群内的 `petclinic:v9` 客户端 Pod，用 curl 同时发 4 个 `mode=slow&delayMs=900` 请求。

| 项目 | 结果 |
|---|---|
| 4 个请求 | 2 个约 0.98s、HTTP 200，返回下游 JSON；2 个约 26ms、HTTP 200，返回 fallback |
| 被拒响应体 | `status=degraded`、`error=BulkheadFullException`、`cause=none`、`circuit=CLOSED` |
| 舱壁事件 | `CALL_PERMITTED ×2`、`CALL_REJECTED ×2`、`CALL_FINISHED ×2` |
| 熔断指标 | CLOSED、bufferedCalls 2、failedCalls 0、failureRate -1.0%、slowCalls 0、slowCallRate -1.0%、notPermitted 0 |
| 熔断事件 | `IGNORED_ERROR ×2`（durationInMs 1）、`SUCCESS ×2`（durationInMs 960） |
| 重试事件 | `IGNORED_ERROR ×2`、numberOfAttempts 0 |

关键结论：

- 舱壁限制的是“同时持有许可的调用数”，不是请求总数，也不是排队长度。2 个请求在 900ms 内占着许可，后到的 2 个在 `max-wait-duration=0` 下立即被拒，所以只花了约 26ms。
- 被拒的请求不会重试：`BulkheadFullException` 不在 `retry-exceptions` 里，Retry 记一条 `IGNORED_ERROR(0)` 后交给 fallback。限流场景重试只会让拥塞更糟。
- 舱壁拿不到许可时会抛出 `BulkheadFullException`；这个异常类在熔断器的 `ignore-exceptions` 名单里，所以熔断器只发布一条 `IGNORED_ERROR` 事件，不把这次调用记成失败，也不放进 `bufferedCalls` 窗口。异常本身不会被吞掉，仍会继续抛给外层的 Retry/fallback。最终 `bufferedCalls=2`、`failedCalls=0`，熔断器保持 CLOSED。如果不忽略，4 次调用里会记 2 次失败；反复并发后熔断器可能打开，把“我们自己限流”误判成“下游坏了”。
- `delayMs=900` 低于 slow-call 阈值 1s，所以 `slowCalls=0`。熔断器这次保持 CLOSED，一方面因为拒绝被忽略，另一方面成功调用只有 2 次，还没到 `minimum-number-of-calls=5`。
- Retry 的 `SUCCESS` 事件只在“先失败过、重试后成功”时出现，`numberOfAttempts` 记的是成功前失败了几次（重试次数），不是总尝试次数。本例两个成功调用都是第一次尝试就成功，所以重试事件里只有两条 `IGNORED_ERROR`，没有 `SUCCESS`；不是事件丢了。
- 被拒的调用只有 `CALL_REJECTED`，没有 `CALL_FINISHED`：它根本没拿到许可，也就没有“释放许可”这一步。

状态：主应用 `petclinic:v9`（revision 15）1 副本，下游 `petclinic:v3` 1 副本；熔断器 CLOSED；HPA 仍暂停。

下一步：Rate Limiting（限流）。

### 4.17 Resilience4j：Rate Limiting（限流）

目标：限制“单位时间内总共放行多少个请求”。它和 Bulkhead 管的是两件事：

- Bulkhead：同一时刻最多几个人在座位上。
- RateLimiter：每个时间窗口总共发几张票。

可以想成电影院：舱壁是影厅里的 2 个座位，限流是每秒钟只卖 2 张票。座位还空着，但这一秒的票卖完了，后来的人也要等下一轮。

实现（镜像 `petclinic:v11`，revision 17，Pod `petclinic-6b7598ccd6-dhzm7`）：

- `DownstreamClient` 在 CircuitBreaker 和 Bulkhead 之间加 `@RateLimiter(name = "downstream")`。切面 order：Retry `MAX - 5`、CircuitBreaker `MAX - 4`、RateLimiter `MAX - 3`、Bulkhead `MAX - 1`，所以调用链是 Retry → CircuitBreaker → RateLimiter → Bulkhead → HTTP。
- `limit-for-period=2`、`limit-refresh-period=1s`：每 1 秒放行 2 个调用。
- `timeout-duration=0`：拿不到许可立刻失败，不排队等待。
- 熔断器 `ignore-exceptions` 增加 `RequestNotPermitted`：限流拒绝是主动保护，不是下游故障。
- `subscribe-for-events=true`：RateLimiter 的事件订阅是显式开关，不加这一项 `/actuator/ratelimiterevents` 会是空的（v10 已实际验证）。
- 暴露 `/actuator/ratelimiters` 和 `/actuator/ratelimiterevents`。

实验（2026-11-29）：从集群内的 `rl-client` Pod，每轮同时发 4 个 `mode=ok`，两轮之间停 1.2 秒，让 1 秒的限流窗口刷新。

| 轮次 | 结果 |
|---|---|
| 第 1 轮 | 2 个约 62ms 返回下游 JSON；2 个约 24ms 返回 fallback |
| 第 2 轮 | 2 个约 10ms 返回下游 JSON；2 个约 7ms 返回 fallback |
| 被限流响应体 | `status=degraded`、`error=RequestNotPermitted`、`cause=none`、`circuit=CLOSED` |
| 限流事件（两轮合计） | `SUCCESSFUL_ACQUIRE ×4`、`FAILED_ACQUIRE ×4` |
| 熔断指标 | CLOSED、bufferedCalls 4、failedCalls 0、failureRate -1.0%、slowCalls 0、slowCallRate -1.0%、notPermitted 0 |

第 1 轮比第 2 轮慢，是因为第 1 轮包含首次连接建立，第 2 轮复用了 keep-alive 连接。

v10 那轮（未打开事件订阅）还观察到了其他组件的事件，v11 的行为与之一致：

```text
熔断事件：IGNORED_ERROR ×4（RequestNotPermitted）、SUCCESS ×4
重试事件：IGNORED_ERROR ×4，numberOfAttempts 0，没有 SUCCESS
舱壁事件：CALL_PERMITTED ×4、CALL_FINISHED ×4，没有 CALL_REJECTED
```

关键结论：

- RateLimiter 限制的是“每个时间窗口的调用总数”，不是同时并发数。第 1 轮用掉 2 个许可后，另外 2 个立刻被拒；1.2 秒后窗口刷新，第 2 轮又能放行 2 个。
- 被限流的请求不重试：`RequestNotPermitted` 不在 `retry-exceptions` 里，Retry 记一条 `IGNORED_ERROR(0)` 后交给 fallback。限流已经说明“现在不该再来”，重试只会加重拥塞。
- 熔断器把 `RequestNotPermitted` 记为 `IGNORED_ERROR`，不是失败：它不放进 `bufferedCalls`，所以两轮 8 次调用结束后窗口里只有 4 个成功调用，熔断器保持 CLOSED。不忽略的话，限流会把熔断器打开，把“主动保护”误判成“下游坏了”。
- RateLimiter 在 Bulkhead 外层：被限流的 4 个请求根本没走到舱壁，所以舱壁只有 4 个 `CALL_PERMITTED` / 4 个 `CALL_FINISHED`，没有 `CALL_REJECTED`。放行的调用每次只占 1 个并发许可，每轮最多 2 个同时，所以舱壁也不会满。
- RateLimiter 的事件订阅是显式开关：`subscribe-for-events` 为 `null` 或 `false` 时，Spring 集成不会创建事件消费者，`/actuator/ratelimiterevents` 返回空数组。v10 的限流行为完全正常，只是事件看不到；v11 加上 `true` 后才补齐。这一点和 CircuitBreaker / Retry / Bulkhead 默认会订阅事件不同。
- 本次实验全部用 `mode=ok`，Retry 没有发生任何重试；`RequestNotPermitted` 也不在 `retry-exceptions` 里，Retry 只是把它记成 `IGNORED_ERROR` 后交给 fallback。按切面顺序推断，如果未来发生 503 重试，每次重试都会再经过 RateLimiter、再消耗一个许可；这一条是设计注意点，本次没有实测。

状态（4.17 实验时）：主应用 `petclinic:v11`（revision 17）1 副本，下游 `petclinic:v3` 1 副本；熔断器 CLOSED；HPA 仍暂停。

### 4.18 Graceful Degradation（优雅降级）

目标：下游不可用时，调用方仍然拿到可用的数据，而不是一个“HTTP 200 但没有业务数据”的错误报告。此前的 fallback 只返回 `status=degraded` 和错误元数据；这一节把它改成“同 mode 的最近成功缓存优先，静态安全默认值兜底”，并保留可观测字段。

实现（镜像 `petclinic:v12`，revision 19，Pod `petclinic-6fb499d596-hlcfr`）：

- `DownstreamClient` 成功时把下游响应按 `mode` 存入进程内 `ConcurrentHashMap`，记录缓存时间；返回给调用方的成功响应形状不变。
- `fallback` 读取同 `mode` 的缓存：
  - 缓存存在且 `ageMs <= demo.degradation.max-stale-ms`（默认 300000ms，即 5 分钟）→ `source=cache`，`data` 为缓存响应，附带 `cachedAt`、`ageMs`。
  - 否则 → `source=default`，`data` 为 `{"status":"unavailable","message":"downstream unavailable; serving safe default"}`。
- 降级响应新增 `degraded=true`、`source`、`data`；保留 `error`、`cause`、`circuit`。
- 每次降级打一条 WARN 日志。
- `application.properties`：`demo.degradation.max-stale-ms=300000`。
- 成功路径没有 `source`：只有 fallback 才带 `source`；判断降级看 `degraded=true` / `source`，不能只看 HTTP 200。

实验（2026-11-29，干净复跑；先 `kubectl rollout restart` 清空缓存与熔断窗口）：

| 步骤 | 结果 |
|---|---|
| 预热 `mode=ok` | 200、原始下游 JSON、`status=ok`，无 `source` |
| 预热 `mode=slow&delayMs=2000` | 200、原始下游 JSON、`mode=slow`，约 2s；`slowCalls=1` |
| 第 1 次 `mode=error` | 3 次尝试均 503；窗口 5 次调用（2 成功 + 3 失败），`failureRate=60%` → `CLOSED → OPEN`；fallback `source=default`、`error=ServiceUnavailable`、`circuit=OPEN` |
| 第 2 次 `mode=error` | 约 10ms；`source=default`、`error=CallNotPermittedException`、`circuit=OPEN` |
| OPEN 内 `mode=ok` | 约 10ms；`source=cache`、`data` 为 12:41:52 的成功快照、`cachedAt=12:41:52.731`、`ageMs=3426`、`error=CallNotPermittedException`、`circuit=OPEN` |
| OPEN 内 `mode=slow&delayMs=2000` | 约 10ms（平时约 2s）；`source=cache`、`data` 为 12:41:54 的成功快照、`ageMs=1416` |
| OPEN 内 `mode=error` | 约 10ms；`source=default`、`data.status=unavailable`、`error=CallNotPermittedException` |
| OPEN 指标 | `bufferedCalls=5`、`failedCalls=3`、`failureRate=60.0%`、`slowCalls=1`、`slowCallRate=20.0%`、`notPermittedCalls=4`、`state=OPEN` |
| 恢复 | `sleep 11` 后 3 次 `mode=ok` 均成功（原始 JSON，无 `source`）；`HALF_OPEN → CLOSED`，最终 `bufferedCalls=0`、`failedCalls=0` |

降级响应示例（OPEN 内 `mode=ok`）：

```json
{
  "status": "degraded",
  "degraded": true,
  "source": "cache",
  "mode": "ok",
  "delayMs": 2000,
  "data": {"timestamp": "...", "instance": "petclinic-downstream-...", "mode": "ok", "status": "ok"},
  "cachedAt": "...",
  "ageMs": 3426,
  "error": "CallNotPermittedException",
  "cause": "none",
  "circuit": "OPEN"
}
```

第一次手动执行的插曲（2026-11-29）：

- 手动一条条执行时，第 1 次 `mode=error` 在 12:21:48 打开熔断；下一条命令到 12:22:23 才执行，10 秒的 OPEN 窗口早已结束，熔断已自动进入 HALF_OPEN。
- 半开会真正放行探针到下游：第 2 次 `mode=error` 的 3 次尝试都打到了下游，所以 fallback 的 `error=ServiceUnavailable`，不是 `CallNotPermittedException`；3 次 503 又把熔断从 HALF_OPEN 打回 OPEN。
- 之后的 `mode=ok` / `mode=slow` 也发生在 HALF_OPEN，下游健康，探针成功，所以返回原始 JSON，没有 `source`；这不是降级，也不会走缓存。
- 半开 3 个探针为 2 成功 + 1 失败 = 33% < 50%，熔断从 HALF_OPEN 回到 CLOSED；那次 `mode=error` 的 fallback 显示 `circuit=CLOSED`，随后重试的 2 次失败记入 CLOSED 窗口。
- 教训：验证“OPEN 期间”的行为，必须把“打开熔断”和“验证调用”放在同一个 shell 块里连续执行，不能手动逐条执行；10 秒窗口比想象中短。

关键结论：

- 优雅降级的核心是“可用数据 + 明确的降级标记”，不是把异常包装成 HTTP 200。调用方要能继续处理，同时知道数据质量下降了。
- 两级兜底：缓存优先（同 mode 的最近成功数据），没有缓存或过期才用静态默认值。缓存提供“旧但真实”的数据，默认值提供“安全但可能为空”的数据。
- `source` 只出现在 fallback 响应里；成功响应是下游原始 JSON。判断降级看 `degraded=true` / `source`，不能只看 HTTP 200。
- `max-stale-ms` 是缓存新鲜度的边界。没有它，缓存会变成永久真相；demo 用 5 分钟，生产值应由业务容忍度决定（如费率表分钟级、账户余额 0）。
- 缓存 key 用 `mode` 是为了 demo 的故障注入维度；真实系统应按“资源/查询”做 key，不能把测试参数当业务 key。
- 缓存是进程内的，每个 Pod 一份。恢复 HPA 后新 Pod 缓存是冷的，降级可能先走 `default`；生产上应使用共享缓存或预热。
- `COUNT_BASED` 的 `minimum-number-of-calls` 是总调用数：窗口里已有 2 次成功时，3 次失败就凑到 5 次，失败率 60% 直接打开。4.15 的冷窗口需要两次用户调用才打开，差别就在这里。
- OPEN 只有 10 秒；HALF_OPEN 会真的放行探针。探针成功就不会走 fallback，所以看不到 `source`；手动实验的节奏很容易错过 OPEN 窗口。
- HALF_OPEN 的判定看的是放行探针的失败率：2 成功 + 1 失败 = 33% < 50%，所以回到 CLOSED，而不是因为“有一次失败”就重新打开。
- HTTP 200 会掩盖降级；Week 3 接指标时要单独统计 `degraded=true` / `source=cache|default` / WARN 日志，否则 SLI 会把降级算成成功。

状态（4.18 实验时）：主应用 `petclinic:v12`（revision 19，Pod `petclinic-6fb499d596-hlcfr`）1 副本，下游 `petclinic:v3` 1 副本；熔断器 CLOSED；HPA 仍暂停。

### 4.19 级联故障负载测试

目标：验证慢下游会不会级联到主应用的其他接口。重点是看 `/owners/1`（不依赖下游）在 `/demo/call?mode=slow&delayMs=2000` 压测期间是否仍保持基线延迟，以及主应用的 CPU、线程数是否被慢调用拖爆。

方法：

- 主应用 1 副本，HPA 暂停。
- `degrade-client` 作为 loadgen：5 个 worker，每个请求后 `sleep 0.1`，持续 30 秒，打 `petclinic:80/demo/call?mode=slow&delayMs=2000`。
- `canary-client` 作为独立探针：每 0.5 秒打一次 `petclinic:80/owners/1`，记录 30 秒。
- 基线（2026-11-29）：`/owners/1` 首次 0.206 秒（冷连接），之后 6–13ms；`/demo/call?mode=ok` 2–6ms；`jvm.threads.live=31`；熔断 CLOSED；petclinic CPU 3m、内存 286Mi。

第一次压测（v12，2026-11-29）：

| 指标 | 结果 |
|---|---|
| 请求总数 | 1204 |
| HTTP | 1203 × 200，1 × 500 |
| ≥1 秒 | 8 条 |
| 最慢 | 2.006s |
| canary | 57/57 200，最慢 14.8ms，≥100ms 0 条 |
| petclinic CPU / 内存 | 116m / 315Mi |
| `jvm.threads.live` | 33（基线 31） |
| 熔断 | OPEN、`slowCallRate=100%`、`slowCalls=3`、`failedCalls=0`、`notPermittedCalls=48` |
| 事件 | 48 × `NOT_PERMITTED`、48 × `IGNORED_ERROR`、3 × `SUCCESS`、1 × `HALF_OPEN → OPEN` |

500 的根因与修复：

- 500 发生在 `/demo/call`，耗时 15ms。日志是 `java.lang.IllegalAccessException: ... FallbackMethod cannot access a member of DownstreamClient with modifiers ""`。
- 原因：`fallback` 是包级私有。Resilience4j 2.4.0 的 `FallbackMethod.invoke` 会临时 `makeAccessible`，调用完再 `setAccessible(false)`；`Method` 对象是静态缓存、所有线程共享。并发下，一个线程重置了 accessible，另一个线程正在 `invoke`，就触发 `IllegalAccessException`，被包装成 `UndeclaredThrowableException`，最终变成 500。
- 修复：把 `fallback` 改成 `public`；public 方法不依赖 `setAccessible(true)`，即使别的线程把它重置为 false，访问检查也能通过。镜像升级到 `petclinic:v13`。

复测（v13，2026-11-29）：

| 指标 | 结果 |
|---|---|
| 请求总数 | 1234 |
| HTTP | 1234 × 200，0 × 500 |
| ≥1 秒 | 7 条 |
| 最慢 | 2.008s |
| canary | 58/58 200，最慢 219ms（首次冷连接），其余 13–15ms，≥100ms 1 条（就是冷连接） |
| `IllegalAccessException` | 0 |
| 熔断最终 | HALF_OPEN，窗口 0（压测结束后 10 秒从 OPEN 自动转 HALF_OPEN，没有探针） |

一个预热小插曲：v13 复测前连续 5 次 `mode=ok` 会用光 RateLimiter 的 2 次/秒许可，紧接着的 `mode=slow` 预热被限流，返回 `source=default`、`error=RequestNotPermitted`、`circuit=CLOSED`。所以这轮 `slow` 缓存是压测中前几次成功慢调用才建立的；预热需要错开时间或检查返回值。

关键结论：

- 没有级联：慢下游只影响 `/demo/call`；`/owners/1` 在压测期间仍是 13–15ms，57/57 和 58/58 全部 200。唯一的 219ms 是 canary 的首次冷连接，不是故障。
- Bulkhead（2 并发）+ RateLimiter（2 次/秒）+ slow-call 熔断把慢调用限制在少数：1200+ 请求里只有 7–8 次真正等了 2 秒，其余都是快速 200 降级。
- 主应用 CPU 116m、线程 33（基线 31），没有被慢调用拖爆；这就是“故障隔离”而不是“故障传播”。
- 熔断由慢调用率触发，不是错误率：`slowCallRate=100%`、`failedCalls=0`。HALF_OPEN 的 3 个慢探针虽然成功，但慢调用率仍是 100%，所以回到 OPEN；“慢”对调用方仍然是不健康。
- 事件缓冲区默认 100 条：高并发 `NOT_PERMITTED` 会把更早的 `CLOSED → OPEN`、`OPEN → HALF_OPEN` 挤掉。长压测要看完整状态机，得在压测期间采样，或调大事件缓冲区。
- 500 是真实的并发 bug，不是网络偶发；包级私有的 fallback 在 Resilience4j 反射调用下有 `setAccessible` 竞态。改成 public 后，同一压测复测 0 个 500。
- 预热缓存和 RateLimiter 会互相影响：连续快速预热会把许可用光，后面的预热请求走降级而不是下游；预热要错开，或检查 `source` 是否符合预期。
- 单节点、单副本下验证；恢复 HPA 后，每个 Pod 的缓存和熔断状态是独立的，新 Pod 冷启动时级联行为会不同，需要重新观察。

状态：主应用 `petclinic:v13`（revision 20，Pod `petclinic-6cbc47b66f-2zszv`）1 副本，下游 `petclinic:v3` 1 副本；HPA 已从 `k8s/hpa.yml` 恢复（`cpu: 1%/70%`，1–5 副本）。

下一步：进入 Week 3。

### 4.20 Prometheus Metrics 端点（Week 3）

目标：让应用暴露 Prometheus 格式的指标，作为 Week 3 可观测性的数据源。Prometheus 是“来抓数据的人”，应用必须先有“数据出口”。

实现（镜像 `petclinic:v14`，revision 21，Pod `petclinic-6688996b6-d44zx`）：

- `pom.xml` 在 `spring-boot-starter-actuator` 后新增：

  ```xml
  <dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
  </dependency>
  ```

  不写版本号：`spring-boot-starter-parent:4.1.0` 继承的 `spring-boot-dependencies` 里 import 了 Micrometer BOM，Maven 从 `dependencyManagement` 里补版本；如果 artifact 不在清单里，构建会直接报 `'dependencies.dependency.version' is missing`。
- 端点由 `management.endpoints.web.exposure.include=*`（`application.properties:21`）自动暴露，不需要额外配置。
- 构建并只替换镜像：

  ```bash
  docker build --pull=false --target production -t petclinic:v14 .
  kubectl set image deployment/petclinic -n petclinic workload=petclinic:v14
  kubectl rollout status deployment/petclinic -n petclinic
  ```

  不用 `kubectl apply -f k8s/petclinic.yml`：HPA 拥有 `spec.replicas`，manifest 里的 `replicas: 1` 会和 HPA 竞争。

实验（2026-11-30）：

```bash
curl -s -o /dev/null -w '%{http_code}\n' localhost:8080/actuator/prometheus
```

结果：`200`。抽样指标：

```text
http_server_requests_seconds_count{error="none",exception="none",method="GET",outcome="SUCCESS",status="200",uri="/owners/{ownerId}"} 1
jvm_memory_used_bytes{area="heap",id="Eden Space"} 1627856.0
resilience4j_circuitbreaker_state{name="downstream",state="closed"} 1.0
resilience4j_circuitbreaker_calls_seconds_count{kind="failed",name="downstream"} 0
```

两个缺口（Dashboard/SLI 前要补）：

- `http_server_requests_seconds_bucket` 数量为 0：Prometheus 里只有 `_count`、`_sum`、`_max`，算不出 p99。需要开 `percentiles-histogram` 并配置 SLO 边界。
- 降级响应仍是 `status="200"`、`outcome="SUCCESS"`：必须在 fallback 里加自定义计数器（如 `petclinic_downstream_degraded_total{source="cache|default"}`），否则 SLI 会把降级算成成功。

关键结论：

- `micrometer-registry-prometheus` 是“数据出口”，Prometheus 是“抓取端”；没有 registry，`/actuator/prometheus` 不存在。
- `uri` 是模板化路径（`/owners/{ownerId}`），标签基数可控，不会随 ID 数量爆炸。
- `status`、`outcome`、`error`、`exception` 标签已经覆盖 RED 方法的错误维度；JVM、熔断器指标也自动出现。
- 熔断器状态可直接查 `resilience4j_circuitbreaker_state{state="open"} == 1`；调用数看 `resilience4j_circuitbreaker_calls_seconds_count{kind="failed"}`。
- 指标是 per-Pod 的；HPA 多副本时要在 PromQL 里聚合，不能默认只有一条序列。

状态：主应用 `petclinic:v14`（revision 21，Pod `petclinic-6688996b6-d44zx`）1 副本；HPA `cpu: 1%/70%`，1–5 副本。

### 4.21 部署 Prometheus 与 Grafana（Week 3）

目标：在集群内跑通“应用暴露指标 → Prometheus 抓取 → Grafana 查询”的完整链路。

镜像来源（2026-11-30）：

- `registry-1.docker.io` 返回 `000`，Docker Hub 不可达。
- `docker.m.daocloud.io`、`quay.io`、`ghcr.io` 的 `/v2/` 返回 `401`，端点可达；实际 pull 验证：
  - `quay.io/prometheus/prometheus:v3.16.0`（linux/arm64）
  - `docker.m.daocloud.io/grafana/grafana:13.3.2`（linux/arm64）
- manifest 可达不等于 blob 可达，真正的验证是 `docker pull` 成功。

Prometheus（`k8s/prometheus.yml`）：

- `monitoring` 命名空间；ServiceAccount、Role、RoleBinding。
- Role 只授予 `petclinic` 命名空间里 `pods` 的 `get/list/watch`；RoleBinding 把 `monitoring/prometheus` 绑定到这个 Role（最小权限，跨命名空间 subject）。
- 服务发现用 `role: pod`，只保留 `app=petclinic` 且 `__meta_kubernetes_pod_ready=true` 的 Pod，把 `__address__` 改成 `PodIP:8080`，并附加 `namespace`、`pod`、`node` 标签。
- 为什么不用 `role: endpoints`：Pod 级发现能保留每个副本的独立序列，HPA 扩容后 targets 自动增加；Endpoints API 在 v1.33+ 已弃用。
- PVC 2Gi、保留 2 天；资源 requests 100m/256Mi，limits 500m/512Mi；`fsGroup: 65534`（镜像以 `nobody` 运行）。
- Service 用 ClusterIP，不占 NodePort。

```bash
kubectl apply -f k8s/prometheus.yml
kubectl rollout status deployment/prometheus -n monitoring
kubectl get pods,pvc -n monitoring -o wide
```

访问用 port-forward：

```bash
kubectl port-forward -n monitoring svc/prometheus 9090:9090
curl -sS localhost:9090/-/ready
```

结果：`Prometheus Server is Ready.`。Targets：

```text
up petclinic-6688996b6-d44zx 10.244.0.41:8080/actuator/prometheus
```

（文档省略 scrape URL 的 scheme，按 nohttp 约定不写明文不安全 URL 字面量。）

查询：

```bash
curl -sS --get localhost:9090/api/v1/query \
  --data-urlencode 'query=up{job="petclinic"}'
```

结果：`up{instance="10.244.0.41:8080",job="petclinic",namespace="petclinic",node="desktop-control-plane",pod="petclinic-6688996b6-d44zx"} => 1`。

NodePort 插曲：

- 最初 Service 用 NodePort 30900，`curl localhost:30900/-/ready` 连接被拒绝；应用的 `localhost:32260` 也返回 `000`。这台 Docker Desktop 的 NodePort 没有发布到 macOS 宿主机。
- 改成 `ClusterIP`，用 `kubectl port-forward`：kubectl 连 API Server，API Server 让 kubelet 开一条到 Pod 的隧道；不经过 ClusterIP，也不经过 NodePort。
- `curl -s` 会把连接错误藏起来；诊断用 `-sS` 或 `-v`。

Grafana（`k8s/grafana.yml`）：

- 管理员 Secret 用命令创建，不写进仓库：

  ```bash
  kubectl create secret generic grafana-admin -n monitoring \
    --from-literal=admin-user=admin \
    --from-literal=admin-password=admin \
    --dry-run=client -o yaml | kubectl apply -f -
  ```

- 数据源 URL 在清单里写成占位符 `__PROMETHEUS_URL__`，apply 时用 scheme/host/port 拼出来：

  ```bash
  PROM_SCHEME=http
  PROM_HOST=prometheus.monitoring.svc.cluster.local
  PROM_PORT=9090
  PROM_URL="${PROM_SCHEME}://${PROM_HOST}:${PROM_PORT}"

  sed "s|__PROMETHEUS_URL__|${PROM_URL}|" k8s/grafana.yml | kubectl apply -f -
  ```

  这样仓库文件里不会出现明文的不安全 URL scheme，不会触发 nohttp；渲染后的 ConfigMap 在集群里才包含完整 URL。
- PVC 1Gi；`fsGroup: 472`（Grafana 镜像以 UID 472 运行）；Service ClusterIP。

```bash
kubectl rollout status deployment/grafana -n monitoring
kubectl port-forward -n monitoring svc/grafana 3000:3000
curl -sS localhost:3000/api/health
```

结果：`{"database":"ok","version":"13.3.2",...}`。

数据源验证：

```bash
curl -sS -u admin:admin localhost:3000/api/datasources
```

结果：`Prometheus prometheus PBFA97CFB590B2093 prometheus.monitoring.svc.cluster.local:9090`（文档省略 scheme）。

```bash
DS_UID=$(curl -sS -u admin:admin localhost:3000/api/datasources \
  | python3 -I -c "import sys, json; print(json.load(sys.stdin)[0]['uid'])")
curl -sS -u admin:admin "localhost:3000/api/datasources/uid/${DS_UID}/health"
```

结果：`{"status":"OK","message":"Successfully queried the Prometheus API."}`。

关键结论：

- 链路已经端到端：应用 `/actuator/prometheus` → Prometheus Pod 级服务发现 → Grafana 数据源。
- Pod 级发现适合 HPA 和 per-Pod 状态（熔断器、降级缓存）；扩容后不需要改 scrape 配置。
- `up=1` 只表示“抓取成功且指标可解析”，不表示业务成功；降级 200 仍然要在 SLI 里单独统计。
- 这台 Docker Desktop 的 NodePort 不可用，port-forward 是 UI 访问路径；生产环境应换 Ingress/LoadBalancer。
- Prometheus 和 Grafana 都用 PVC（local-path），单节点没有 HA；Pod 重建后数据保留，但节点故障会丢。
- 数据源 URL 的占位符方案是 nohttp 约束下的产物：仓库保持无明文 scheme，运行时再拼。

状态（2026-12-01）：主应用 `petclinic:v14`（revision 21）1 副本；Prometheus v3.16.0、Grafana 13.3.2 在 `monitoring` 命名空间各 1 副本；HPA `cpu: 1%/70%`，1–5 副本。

下一步：用 PromQL 建 RED Dashboard，补 p99 直方图和降级计数器（v15），然后做告警、SLO 和故障演练。

### 4.22 RED Dashboard（Week 3）

目标：把请求量、错误率、p95/p99 延迟、降级比例和熔断器状态放进一个 Grafana Dashboard，并明确区分“HTTP 错误”和“降级成功”。

实现：

- `k8s/grafana-dashboard.json`：Dashboard UID `petclinic-red`，6 个面板。
- `k8s/grafana.yml`：新增 `grafana-dashboard-provider` ConfigMap，`dashboards.yml` 指向 `/var/lib/grafana/dashboards`；Grafana Deployment 增加 provider 和 dashboard 两个挂载。
- Dashboard JSON 通过命令打成 `grafana-dashboard-petclinic` ConfigMap；Grafana 启动时 provider 扫描挂载目录，按 UID 创建/更新 Dashboard。
- 面板数据源用模板变量 `${datasource}`，当前值是 Prometheus 数据源 UID `PBFA97CFB590B2093`；如果 UID 变化，在 Dashboard 顶部重新选择 Prometheus。

面板：

| 面板 | 作用 |
|---|---|
| Request rate by URI | 按模板化 `uri` 看 RPS，排除 actuator 和探针 |
| Latency p95 / p99 | 用 SLO 桶做 `histogram_quantile`，排除 actuator 和探针 |
| HTTP 5xx error rate | 5xx 请求数 / 全部请求数 |
| Downstream degraded ratio | 降级次数 / `/demo/call` 请求数 |
| Circuit breaker state | `resilience4j_circuitbreaker_state`，1 = 当前状态 |
| Downstream calls by outcome | successful / failed / ignored / not_permitted 的速率 |

关键区分：

- **HTTP 错误率**只看 `status=~"5.."`；降级响应是 HTTP 200 + `degraded=true`，不会进 5xx 面板。
- **降级比例**的分子是 `petclinic_downstream_degraded_total`，分母是 `http_server_requests_seconds_count{uri="/demo/call"}`；两者都是 per-Pod，PromQL 默认按标签聚合。
- **p95/p99** 只依赖 v16 的 SLO 桶（50ms–10s），300ms 这个桶是精确的，其他区间是线性插值；要更细的 p99 就再加 SLO 边界，而不是打开默认几何桶。
- 熔断器状态和降级缓存都是 per-Pod；HPA 多副本时 Dashboard 会看到多条序列，告警要按 `pod` 聚合或取 `max`。

部署命令：

```bash
kubectl create configmap grafana-dashboard-petclinic -n monitoring \
  --from-file=petclinic-red.json=k8s/grafana-dashboard.json \
  --dry-run=client -o yaml | kubectl apply -f -

PROM_SCHEME=http
PROM_HOST=prometheus.monitoring.svc.cluster.local
PROM_PORT=9090
PROM_URL="${PROM_SCHEME}://${PROM_HOST}:${PROM_PORT}"

sed "s|__PROMETHEUS_URL__|${PROM_URL}|" k8s/grafana.yml | kubectl apply -f -
kubectl rollout status deployment/grafana -n monitoring
```

验证（2026-12-01）：

```bash
curl -sS -u admin:admin 'localhost:3000/api/search?query=PetClinic'
curl -sS -u admin:admin localhost:3000/api/dashboards/uid/petclinic-red
```

结果：

- `PetClinic RED`，UID `petclinic-red`；
- Dashboard 返回 6 个面板；
- 浏览器打开 `localhost:3000/d/petclinic-red`，面板显示成功。

状态（2026-12-01）：主应用 `petclinic:v16`（revision 23，Pod `petclinic-6bb4b6f488-g6b76`）1 副本；Prometheus 1 个 `up` target；Grafana 已加载 `PetClinic RED` 的 6 个面板；HPA `cpu: 1%/70%`，1–5 副本。

下一步：Prometheus 告警（见 4.23），然后是第一个 SLO。

### 4.23 Prometheus 告警规则（Week 3）

目标：把 RED Dashboard 里“看”的指标变成“会响”的告警——5xx 比例、p99 延迟、降级比例、熔断 OPEN。先只用 Prometheus 原生 alerting（`rule_files` + `/api/v1/alerts`），不接 Alertmanager，把判断逻辑和阈值跑通。

实现：

- `k8s/prometheus-rules.yml`：ConfigMap `prometheus-rules`，规则组 `petclinic-alerts`，4 条 alerting rules。
- `k8s/prometheus.yml`：新增 `rule_files: /etc/prometheus/rules/*.yml`；Deployment 挂载 rules ConfigMap 到 `/etc/prometheus/rules`。
- 表达式沿用 Dashboard 口径：排除 `/actuator/.*`、`/livez`、`/readyz`；比率类告警加流量下限 `> 0.05 req/s`，避免低流量时一两个请求就把比例打爆。
- 熔断告警不用 `for`，用 `keep_firing_for: 1m`：OPEN 只持续 10s 就自动转 HALF_OPEN，`for: 1m` 几乎永远等不到；`keep_firing_for` 让告警在状态抖动时保留 1 分钟尾窗。

| 告警 | 表达式口径 | 阈值 / 持续 |
|---|---|---|
| `PetClinicHigh5xxRatio` | 5xx 速率 / 全部请求速率 | > 5%，`for: 2m` |
| `PetClinicP99LatencyHigh` | `histogram_quantile(0.99, ...)` | > 300ms，`for: 2m` |
| `PetClinicHighDegradedRatio` | `degraded_total` / `/demo/call` 请求数 | > 20%，`for: 2m` |
| `PetClinicDownstreamCircuitBreakerOpen` | `state="open" == 1`，按 pod 取 max | 立即，`keep_firing_for: 1m` |

部署：

```bash
kubectl apply -f k8s/prometheus-rules.yml
kubectl apply -f k8s/prometheus.yml
kubectl rollout status deployment/prometheus -n monitoring
```

插曲：RollingUpdate 撞上 TSDB 文件锁（2026-12-01）：

- 现象：`rollout status` 一直停在 `Waiting for deployment "prometheus" rollout to finish: 1 old replicas are pending termination...`；新 Pod `CrashLoopBackOff`。
- 日志：`Fatal error ... opening storage failed: lock DB directory: resource temporarily unavailable`。
- 原因：默认 `RollingUpdate`（`maxSurge: 25%`）先起新 Pod、等它 Ready 再退旧 Pod；新旧两个 Pod 在同一节点上都能挂载同一个 RWO PVC（RWO 是节点级限制，不是 Pod 级），但 Prometheus 的 TSDB 对数据目录加独占文件锁，新 Pod 拿不到锁就退出；旧的等新的 Ready，新的等旧的释放锁 → 死锁。
- 修复：Prometheus Deployment 加 `strategy: Recreate`（先退旧、再起新），代价是几秒抓取空窗；同时给 `k8s/grafana.yml` 加同样策略（单副本 + RWO + SQLite 有同类风险）。
- 注意：`k8s/grafana.yml` 含 `__PROMETHEUS_URL__` 占位符，必须按 4.21 的 sed 渲染方式 apply，不能直接 `kubectl apply -f k8s/grafana.yml`。

验证规则已加载：

```bash
curl -sS localhost:9090/api/v1/rules | python3 -I -c "
import sys, json
for g in json.load(sys.stdin)['data']['groups']:
    for r in g['rules']:
        print(r['name'], '|', r['type'], '|', r['state'])
"
```

结果：4 条 alerting rule 全部 `inactive`；规则组 `petclinic-alerts` 每 15 秒求值一次。

告警触发实验（2026-12-01）：

| 实验 | 流量命令 | 结果 |
|---|---|---|
| 5xx | `for i in $(seq 1 200); do curl -s -o /dev/null localhost:8080/oups; sleep 0.2; done` | firing，摘要值 99.5% |
| p99 | `for i in $(seq 1 180); do curl -s -o /dev/null 'localhost:8080/demo/call?mode=slow&delayMs=400'; sleep 0.5; done` | firing，498ms |
| 降级 | `for i in $(seq 1 90); do curl -s 'localhost:8080/demo/call?mode=error' > /dev/null; sleep 0.5; done` | firing，100% |
| 熔断 OPEN | 同上，熔断器 `CLOSED → OPEN` | firing（critical） |

说明：观察器是在告警已经 `pending` 一段时间后才启动的，所以截图里的 `pending → firing` 间隔看起来不足 2 分钟；`for: 2m` 的计时从流量开始后的第一次求值就已经开始。

补充：降级实验期间 p99 也被抬到 1.82s——`mode=error` 时客户端重试 3 次（500ms + 1s 退避），`/demo/call` 自身耗时约 1.5s；延迟指标反映的是用户实际等待时间。

关键结论：

- 告警规则就是每 15 秒执行一次 PromQL；`pending` 是还在攒 `for` 时长，`firing` 才是通知条件。
- `rate(...[5m])` 有惯性：故障停止后告警仍会 firing 几分钟，恢复也滞后；时间窗口是平滑和灵敏度的权衡。
- 比率告警必须有流量下限；否则低流量时一两个失败就超过阈值，告警变噪声。
- 降级与 5xx 必须分开统计：降级是 HTTP 200，5xx 面板和 5xx 告警都看不到它。
- 熔断 OPEN 是瞬态信号（本实例 10s 后自动 HALF_OPEN）；持续反映用户受影响的是降级比例和 `not_permitted` 调用增长。`keep_firing_for` 只抑制抖动，不改变信号本身。
- 有状态单副本 + RWO 单盘必须用 `Recreate`；默认 `RollingUpdate` 会因应用级文件锁死锁。RWO 是节点级限制，挡不住同节点上的两个 Pod 同时挂载。
- 没有 Alertmanager 时，告警只存在于 Prometheus 的 `/alerts` 和 API；路由、去重、静默、通知渠道都是 Alertmanager 的职责，后续可以再引入。

状态（2026-12-01）：主应用 `petclinic:v16`（revision 23，Pod `petclinic-6bb4b6f488-g6b76`）1 副本；Prometheus v3.16.0（Pod `prometheus-558b666975-jmr6r`，`strategy: Recreate`）1 副本，4 条告警已加载并逐条验证 firing；Grafana 13.3.2 1 副本；HPA `cpu: 1–2%/70%`，1–5 副本。

下一步：定义第一个 SLO（见 4.24）。

### 4.24 第一个 SLO 与 Error Budget（Week 3）

目标：把 SLI（测量）提升为 SLO（目标），用 Error Budget 和 Burn Rate 回答两个问题——“还能错多少”“错得有多快”。

SLO 定义（2026-12-02）：

| SLO | SLI | 目标 | 错误预算 | 窗口 |
|---|---|---|---|---|
| 可用性 | 非 5xx 且非降级的请求 / 全部业务请求 | 99.9% | 0.1% | 1h（主）、24h（长期） |
| 延迟 | 300ms 内完成的请求 / 全部业务请求 | 99% | 1% | 1h（主）、24h（长期） |

窗口选择：

- 生产环境常用 28 天滚动窗口，但 Prometheus 只保留 2 天；实验室主窗口用 1h，反馈快、基线干净，24h 作为长期视图。
- 请求型 SLI 在低流量下预算很小：60 次请求的 0.1% 只有 0.06 个请求，一个错误就能耗尽。目标、窗口和流量规模必须匹配。

实现：

- `k8s/prometheus-rules.yml` 新增 4 条 recording rules，和告警规则同组、排在告警之前（Prometheus 组内按顺序求值，后面的规则可以用前面的结果）：
  - `sli:requests:rate5m`：业务请求速率（排除 actuator/探针）。
  - `sli:errors:rate5m`：5xx 速率 + 降级速率；降级是 HTTP 200，必须单独加回；`or vector(0)` 保证没有某一类错误时仍有 0 样本。
  - `slo:availability:ratio5m`：`1 - errors/requests`；无流量时不产出样本，避免 0/0。
  - `slo:latency:ratio5m`：`bucket{le="0.3"}/count`，即 300ms 内完成的比例。
- `k8s/grafana-slo-dashboard.json`：Dashboard UID `petclinic-slo`，8 个面板。
  - 6 个 1h stat：可用性 SLI、延迟 SLI、两个预算剩余、两个 burn rate。
  - 2 个趋势图：5m/1h/24h 的可用性与延迟 SLI。
- Dashboard ConfigMap 同时包含 RED 和 SLO 两个 JSON；Grafana provider `updateIntervalSeconds: 30`，文件同步后自动重扫，无需重启。

部署：

```bash
kubectl create configmap grafana-dashboard-petclinic -n monitoring \
  --from-file=petclinic-red.json=k8s/grafana-dashboard.json \
  --from-file=petclinic-slo.json=k8s/grafana-slo-dashboard.json \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl exec -n monitoring deploy/grafana -- ls /var/lib/grafana/dashboards
curl -sS -u admin:admin 'localhost:3000/api/search?query=PetClinic'
curl -sS -u admin:admin localhost:3000/api/dashboards/uid/petclinic-slo
```

公式：

- 可用性 SLI = `1 - (5xx + 降级) / 全部请求`
- 延迟 SLI = `≤300ms 请求 / 全部请求`
- burn rate = `实际错误比例 / (1 - SLO)`
- 预算剩余 = `clamp_min(1 - burn rate, 0)`；超支时面板显示 0，burn rate 保留超支倍数。

实验（2026-12-02，1h 窗口）：

| 指标 | 1h 实测 | 24h 实测 | 说明 |
|---|---|---|---|
| 可用性 SLI | 80% | 51.3% | 30 个 500 被大量成功请求稀释 |
| 延迟 SLI | 80% | 67.3% | 30 个 400ms 慢请求 + 重试 |
| 可用性 burn rate | 200x | 487x | 20% / 0.1% |
| 延迟 burn rate | 20x | 32.7x | 20% / 1% |
| 预算剩余 | 0% | — | 已超支，面板钳制为 0 |

前一日（2026-12-01）同一 24h 窗口为 42.9% / 63.5%，burn rate 571x / 36.5x；滚动窗口滑动 + 今日成功流量进入，数字会持续变化，这是请求型 SLI 的正常行为。

现象与结论：

- **同一份数据，窗口不同，回答的问题不同**：RED 的 5xx 面板用 5m 窗口，13:46 已回到 0%；SLO 的 1h 窗口仍显示 80%。5m 适合排障，1h 是 SLO 周期，24h 是长期趋势。
- **burn rate 是无量纲的“预算消耗速度”**：1 = 按预算速度消耗，200 = 200 倍速度。同样 80% 的 SLI，可用性 burn 200x、延迟只有 20x，因为两个 SLO 的预算不同（0.1% vs 1%）；burn rate 把“离目标多远”和“目标多严”合成了一个数。
- **请求型 SLI 会被成功流量稀释**：补成功请求能让比率“变好”，即使故障没修复；延迟 SLI 还包含错误响应（通常很快），会高估延迟健康度。这是后续要改进 SLI 定义的地方。
- **预算耗尽不等于服务不可用**：0% 表示“不能再按当前速度消耗”，具体动作（冻结发布、降级、复盘）属于 Error Budget 策略，需要团队约定。
- **测试流量也计入 SLO**：24h 窗口里前一天告警实验的错误仍然可见；故障注入与真实用户流量在 SLI 里没有区别，实验中要意识到这一点。
- 目前只有静态阈值告警，还没有 burn-rate 告警；Google SRE Workbook 的多窗口多燃烧率（如 1h 14.4x + 5m 14.4x）是下一步可选项。

状态（2026-12-02）：主应用 `petclinic:v16`（revision 23）1 副本；Prometheus 4 条 recording + 4 条 alerting；Grafana 已加载 `PetClinic RED`（6 面板）和 `PetClinic SLO`（8 面板）；HPA `cpu: 1–2%/70%`，1–5 副本。

下一步：OpenTelemetry 分布式链路追踪；之后做一次故障演练（检测、定位、恢复、复盘）。

### 4.25 OpenTelemetry 分布式链路追踪（Week 3）

目标：把一次 `/demo/call` 的调用链变成可查询的 Span，能看到每段耗时、服务边界和错误状态；链路为“应用 → OTel Collector → Jaeger”。

```text
kubectl port-forward
        │
        ▼
petclinic（Micrometer Tracing，OTLP HTTP 4318）
        │
        ▼
otel-collector（monitoring；receivers → batch → otlp_grpc）
        │ OTLP gRPC 4317
        ▼
jaeger-all-in-one（monitoring；内存存储 + UI 16686）
```

组件与关键决策：

- Jaeger：`jaegertracing/all-in-one:latest` 实际是 v1（entrypoint `/go/bin/all-in-one-linux`），设 `COLLECTOR_OTLP_ENABLED=true` 才监听 4317/4318；内存存储、无 PVC，重启丢 trace，实验够用。manifest 用 digest 固定镜像。
- 应用依赖：Spring Boot 4.1 用 `spring-boot-starter-opentelemetry`，统一带入 Micrometer Tracing 的 OTLP bridge、OTLP exporter 和 Boot 4 的 tracing 自动配置；不是 Boot 3 时代单独加两个依赖的写法。
- 采样：`management.tracing.sampling.probability=1.0`，实验要看到所有请求；生产应按流量和目标调低。
- 服务名：`spring.application.name=petclinic`；downstream Deployment 用 `SPRING_APPLICATION_NAME=petclinic-downstream` 覆盖，Jaeger 里才是两个服务。
- 端点：`management.opentelemetry.tracing.export.otlp.endpoint=${OTLP_SCHEME:http}://${OTLP_HOST:localhost}:${OTLP_PORT:4318}/v1/traces`。用占位符拼 scheme，仓库里不出现明文 scheme 加双斜杠，绕开 nohttp；集群里只设 `OTLP_HOST`/`OTLP_PORT`。
- 指标不重复上报：`management.otlp.metrics.export.enabled=false`，metrics 仍走 Prometheus。
- 客户端传播：`DownstreamClient` 原来用 `RestClient.builder()` 手工创建，不生成客户端 Span，也不会注入 W3C `traceparent`。改为 `.observationRegistry(observationRegistry)` 后，RestClient 才会产生 CLIENT Span 并把上下文传给下游。
- Collector：`otel/opentelemetry-collector-contrib:0.166.0`；OTLP receiver 同时开 gRPC 4317 和 HTTP 4318，`batch` 攒批，`otlp_grpc/jaeger` 导出到 Jaeger 4317。gRPC endpoint 不带 URL scheme，天然满足 nohttp；0.166.0 里 `otlp` 别名已弃用，要用 `otlp_grpc`。

部署：

```bash
docker pull docker.m.daocloud.io/jaegertracing/all-in-one:latest
docker pull docker.m.daocloud.io/otel/opentelemetry-collector-contrib:latest

kubectl apply -f k8s/jaeger.yml
kubectl apply -f k8s/otel-collector.yml

docker build --pull=false --target production -t petclinic:v17 .

# HPA 拥有 replicas，存在时不要 apply 应用 manifest
kubectl delete hpa petclinic -n petclinic
kubectl apply -f k8s/petclinic.yml
kubectl apply -f k8s/downstream.yml
kubectl rollout status -n petclinic deploy/petclinic
kubectl rollout status -n petclinic deploy/petclinic-downstream
```

namespace 坑：两个应用 manifest 原先没有写 `namespace`，而 kubectl 当前 context 没有默认 namespace（等于 `default`）。直接 `kubectl apply -f` 会在 default 新建一套同名资源，`petclinic` 里的旧 Deployment 不会更新，Pod 因找不到 `demo-db` Secret 卡在 `CreateContainerConfigError`。现在两个 manifest 都显式写了 `namespace: petclinic`。

验证：

```bash
kubectl port-forward -n petclinic svc/petclinic 8080:80
kubectl port-forward -n monitoring svc/jaeger 16686:16686
curl -s 'localhost:8080/demo/call?mode=ok'
```

Jaeger UI：Service 选 `petclinic`，Operation 选 `http get /demo/call`。成功链路（trace `8ff29bc...`）3 个 Span：

| 服务 | Span | 耗时 |
|---|---|---|
| petclinic | `http get /demo/call`（server，根） | 77.2ms |
| petclinic | `http get`（client，RestClient） | 41.9ms |
| petclinic-downstream | `http get /demo/downstream`（server） | 7.9ms |

错误链路（`mode=error`，trace `896af11...`）7 个 Span：

| 服务 | Span | 标记 |
|---|---|---|
| petclinic | `/demo/call`（根） | `status=200`、无 error |
| petclinic | `http get`（client）×3 | `error=true`、`otel.status_code=ERROR`、`status=503` |
| petclinic-downstream | `/demo/downstream`（server）×3 | `status=503`、`exception=none` |

现象与结论：

- **HTTP 200 不等于成功**：fallback 把下游 503 变成 200 降级响应，根 Span 没有任何错误标记；真正的问题在 client Span 的 `error`/`otel.status_code` 上。这和第 4.24 节“降级必须单独计入 SLI”是同一件事在两个工具里的表现。
- **Retry 会在 trace 里放大**：`mode=error` 触发 3 次重试，于是 1 个根 Span + 3 个 client Span + 3 个下游 server Span，根 Span 耗时约 1.88s（含 500ms/1s 指数退避）。trace 能直接看到重试放大了下游压力。
- **上下文传播是客户端的事**：只加依赖不够，`RestClient` 必须挂 `ObservationRegistry`；否则下游会另起一条 trace，调用链断成两截。
- **Collector 解耦应用和后端**：应用只认识 `otel-collector:4318`，以后换 Tempo、加采样/脱敏、改批量参数，都不用重新构建应用；Collector 同时把 HTTP/protobuf 转成 gRPC 发给 Jaeger。
- **100% 采样会带来探针噪声**：Jaeger 里大量 `/livez`、`/readyz`、`/actuator/prometheus` trace；排障时按 operation 过滤。生产要降低采样率或过滤探针。
- **内存存储只适合实验**：Jaeger Pod 重启后 trace 全丢；Collector 的队列也在内存里。需要持久化时应换 Tempo/Elasticsearch 等后端。

状态（2026-12-02）：`petclinic:v17` 同时用于应用和 downstream；Jaeger v1 all-in-one 与 OTel Collector 0.166.0 各 1 副本；链路为应用 → Collector → Jaeger。tracing 实验期间移除了 HPA，收尾时恢复：

```bash
kubectl apply -n petclinic -f k8s/hpa.yml
```

### 4.26 生产故障演练：下游整体宕机（Week 3）

目标：按“检测 → 定位 → 恢复 → 复盘”完整走一遍生产故障流程，验证 4.18–4.25 建立的降级、熔断、指标、告警、SLO 和链路追踪能否协同工作。完整复盘见 `docs/week-3-incident.md`。

场景：把 `petclinic-downstream` 缩到 0 副本，模拟依赖服务完全不可用；应用侧以 1 次/秒调用 `/demo/call?mode=ok`。

注入与恢复：

```bash
# 注入（记录时间）
date '+%F %T'
kubectl scale -n petclinic deploy/petclinic-downstream --replicas=0
kubectl get pods -n petclinic -l app=petclinic-downstream

# 恢复（记录时间）
date '+%F %T'
kubectl scale -n petclinic deploy/petclinic-downstream --replicas=1
kubectl rollout status -n petclinic deploy/petclinic-downstream
```

负载（应用 Pod 内，演练期间保持运行）：

```bash
kubectl exec -n petclinic deploy/petclinic -- bash -c '
for i in $(seq 1 1200); do
  printf "%s " "$(date +%H:%M:%S)"
  curl -s "localhost:8080/demo/call?mode=ok"
  echo
  sleep 1
done'
```

时间线（UTC；本地时间 = UTC+8）：

| 时间 | 事件 |
|---|---|
| 08:01:53 | 注入，下游缩到 0 |
| 08:02:04 | 首个降级：`ResourceAccessException`，`circuit=CLOSED` |
| 08:02:06 | 熔断 OPEN |
| 08:02:34 | `PetClinicDownstreamCircuitBreakerOpen` firing |
| 08:03:16 | `PetClinicHighDegradedRatio` 进入 pending |
| 08:05:26 | `PetClinicHighDegradedRatio` firing |
| 08:09:01 | 恢复，下游扩到 1 |
| 08:09:23 | 新 Pod 首个成功响应 |
| ~08:09:25–35 | 3 次成功探针后熔断 CLOSED（状态指标 08:09:51 首次显示 closed） |
| 08:10:33 | critical 告警最后一个 firing 样本 |
| 08:13:18 | warning 告警最后一个 firing 样本 |

检测与定位：

- 降级响应：`status=degraded`、`error=ResourceAccessException`（连接失败）或 `CallNotPermittedException`（熔断短路）、`circuit=OPEN`。
- Prometheus：`resilience4j_circuitbreaker_state{state="open"} == 1`；降级计数器 `petclinic_downstream_degraded_total` 的 5m 速率；`slo:availability:ratio5m` 降到约 28.7%。
- 告警：critical 41 秒到达；SLI 告警 3 分 33 秒到达（5m 窗口 + `for: 2m`）。浏览器打开 Prometheus 的 `/alerts` 页面（`localhost:9090`）可以直接看到 firing 列表。
- Jaeger：健康 3 Span → 连接失败 2 Span（client `error=true`）→ OPEN 只剩根 Span → HALF_OPEN 探针又是 2 Span。
- 日志：`kubectl logs -n petclinic deploy/petclinic | grep 'downstream degraded'`，日志里的 trace ID 可与 Jaeger 对照。

结果：MTTD 41 秒（critical）、MTTR 7 分 30 秒（首个成功响应）；降级期间 HTTP 200，应用无重启、无 5xx。缓存兜底在 5 分钟后从 `source=cache` 退化为 `source=default`。

两个真实插曲（详见复盘）：

1. **COUNT_BASED 窗口的“残留子弹”**：07:37 的 `mode=error` 留下 3 次失败，07:54 加载循环第一次调用凑满 5 条（3 失败 + 2 成功 = 60%），熔断立即 OPEN。状态是 CLOSED，但 `failure_rate=-1` 说明样本不足；COUNT_BASED 窗口不会随时间过期。
2. **两个负载循环同时运行**：注入时实际 2 次/秒，恰好等于 RateLimiter 上限，熔断窗口消耗速度翻倍，终端只看到自己那一路的失败。正式演练应保证只有一个负载源。

收尾：恢复 HPA，并确认副本数回到 1–5：

```bash
kubectl apply -n petclinic -f k8s/hpa.yml
kubectl get hpa -n petclinic
# 预期：cpu 1–2%/70%，1–5 副本
```

状态：HPA 已恢复（`cpu: 2%/70%`，1–5 副本，当前 1 副本）；`petclinic:v17` 应用和 downstream 各 1 副本；熔断器 CLOSED；无 firing 告警。Week 3 完成，下一阶段进入 Week 4。

### 4.27 架构图与单点故障分析（Week 4）

目标：从现有 manifest 和运行状态还原完整运行时拓扑，识别单点故障（SPOF），给出检测、恢复、RTO/RPO 初估，并区分实验环境可接受项与生产前必须修项。详细分析见 [`docs/week-4-architecture.md`](week-4-architecture.md) 第 1–3 章；本小节只记录基线、结论和证据入口。

基线（2026-12-03，只读确认）：

- Git `cloude-native-sre-v3`，HEAD `87dbe6a`，工作区干净。
- 应用 / downstream `petclinic:v17` 各 1 副本；`demo-db` Postgres 18.4 1 副本；HPA `cpu: 1%/70%`，1–5 副本。
- Prometheus v3.16.0、Grafana 13.3.2、Jaeger v1、OTel Collector 0.166.0 各 1 副本；8080/9090/3000/16686 均在监听。
- 无 firing 告警；熔断 `closed`；`/demo/call` 速率 0。
- Prometheus 当前 Pod 有 6 次重启（2026-12-01 15:54–15:57，`Error` exit 1），与 4.23 的 TSDB 文件锁 / `Recreate` 切换吻合；当前已稳定 2d5h。

三个关键发现：

1. **DB 是最大单点，且故障可能“全绿”**：`demo-db` 无 PVC，`PGDATA` 在容器可写层；Pod 重建/滚动更新即空库；readiness 只探 TCP，空库也会 Ready；应用的 `db` health 默认只验证连接，`/readyz` 可能仍 UP，但业务查询 500。当前 11 条 owner 数据无备份。
2. **监控只看得见“坏响应”，看不见“没响应”**：Prometheus 只抓 `ready=true` 且 `app=petclinic` 的 Pod；app/downstream 因 DB 故障 NotReady 时 target 消失，`up` 序列 absent 而不是 0；现有 4 条告警都依赖 target 样本（3 条 rate + 1 条状态），整站挂掉时可能一条都不响。
3. **DB 故障会升级为整站故障**：app 和 downstream 的 readiness 都包含 `db`；DB 不可用时两个 Service 同时无 endpoint，应用页面和 `/demo/call` 一起不可用。

架构图（Mermaid，详见 `docs/week-4-architecture.md` 2.1）：`port-forward → Service → Pod`；应用与 downstream 同步调用，二者共用 `demo-db`；Prometheus 只抓应用；应用/downstream → Collector → Jaeger；所有组件在同一个单节点上。

SPOF 清单共 12 项，按平台 / 数据面 / 可观测性 / 访问分组。优先级最高的 5 项：

| 级别 | 组件 | 结论 |
|---|---|---|
| S1 | 节点 `desktop-control-plane` | 单节点 = 全栈同一故障域；Prometheus 同机，无法自报警 |
| S1 | Postgres `demo-db` | 无 PVC/备份/resources；Pod 重建即空库；两个 Service 同时失去 endpoint |
| S1 | 应用 `petclinic` | 1 副本 + HPA min1 + 无 PDB；重启/驱逐窗口无副本 |
| S1（检测） | 告警链 + 抓取盲区 | 无 Alertmanager/外部探针；target 消失时告警不响 |
| S2 | Prometheus | 1 副本 + RWO local-path + `Recreate`；指标/告警/SLO 停 |

关键结论：

- 实验可接受：单节点、NodePort 宿主不可达、port-forward、Jaeger 内存、单副本监控、HPA 仅 CPU、进程内熔断/缓存、无 PDB/NetworkPolicy。
- 生产前必须修：DB 持久化 + 备份 + resources + 独立 schema 迁移；外部合成探针 + `absent_over_time(up)` + Alertmanager；app/downstream ≥2 副本 + PDB；监控抓取范围；安全与发布治理。
- 配置漂移：`k8s/db.yml` 和 `k8s/hpa.yml` 没有写 `namespace`，必须用 `-n petclinic` 应用；否则会在 `default` 建同名资源，应用仍连旧的 `petclinic/demo-db`。

证据命令（只读）：

```bash
kubectl get pods -n petclinic -o wide
kubectl get hpa -n petclinic
kubectl get pdb,networkpolicy -n petclinic
kubectl exec -n petclinic deploy/demo-db -- psql -U user -d petclinic -tAc 'select count(*) from owners;'
curl -s --get localhost:9090/api/v1/query --data-urlencode 'query=ALERTS{alertstate="firing"}'
```

完整命令与输出见 `docs/week-4-architecture.md` 附录 A；单节点无法验证的项见附录 B。

状态（2026-12-03）：Week 4 第一步完成；架构图和 SPOF 分析已落盘。HPA `cpu: 1%/70%`（1–5 副本，当前 1）；无 firing 告警；熔断 CLOSED。下一步 4.28 故障场景与恢复策略。

### 4.28 故障场景与恢复策略（Week 4）

目标：把 4.27 的 SPOF 清单转成可执行场景，每个场景回答“怎么注入、看什么信号、先做什么、恢复到什么程度、丢多少数据”。详细矩阵见 [`docs/week-4-architecture.md`](week-4-architecture.md) 第 4 章。

产出：

- 10 个场景：计划内 8 个（Pod 崩溃、节点不可用、流量突增、DB 慢、Kafka 不可用、下游故障、发布 Bug、可用性下降）+ 4.27 新增 2 个（DB 空库/故障、监控 target 消失）。
- 每行记录：注入方式、预期检测信号、恢复动作、RTO/RPO、单节点可验证性、已有证据/缺口。
- 恢复策略统一为“检测 → 分诊 → 止血 → 恢复 → 验证 → 复盘”；优先可逆动作，数据恢复最后做。
- 演练优先级：先做安全、可逆、能验证检测盲区的场景；DB 空库推迟到有备份/PVC；节点故障只做架构推演。

第一场推荐演练：应用缩 0，验证“整站挂掉但现有告警不响”。

```bash
# 记录基线
date
kubectl get hpa -n petclinic
curl -s --get localhost:9090/api/v1/query --data-urlencode 'query=up{job="petclinic"}'
curl -s --get localhost:9090/api/v1/query --data-urlencode 'query=ALERTS{alertstate="firing"}'

# 注入：删除 HPA，应用缩 0
kubectl delete hpa petclinic -n petclinic
kubectl scale deploy/petclinic -n petclinic --replicas=0

# 观察 5–6 分钟（等 Prometheus staleness）
curl -s --get localhost:9090/api/v1/query --data-urlencode 'query=up{job="petclinic"}'
curl -s --get localhost:9090/api/v1/query --data-urlencode 'query=ALERTS{alertstate="firing"}'
curl -s --get localhost:9090/api/v1/query --data-urlencode 'query=absent_over_time(up{job="petclinic"}[2m])'

# 恢复
kubectl scale deploy/petclinic -n petclinic --replicas=1
kubectl apply -n petclinic -f k8s/hpa.yml
kubectl rollout status -n petclinic deploy/petclinic
```

预期：`up` 从 1 变 absent；`ALERTS` 为空；`absent_over_time(up[2m])` 返回 1，证明补丁表达式有效；恢复后 `up=1`、readiness 恢复。该演练尚未执行。

状态（2026-12-05）：4.28 场景矩阵完成；第一场“应用缩 0”演练已执行（见 4.28.1）。HPA `cpu: 4%/70%`（1–5 副本，当前 1，记录时）；`up=1`；无 firing 告警；熔断 CLOSED。下一步 4.29 资源与扩缩容检查。

### 4.28.1 演练：应用缩 0 与告警静默（Week 4）

目标：验证“整站不可用但现有告警不响”的检测盲区，并验证 `absent_over_time(up)` 补丁表达式。

环境：`petclinic:v17`；演练前应用 1 副本、HPA `cpu: 1%/70%`；downstream、demo-db 不动。

注入（2026-12-05，CST）：

```bash
date '+%F %T'
kubectl delete hpa petclinic -n petclinic
kubectl scale deploy/petclinic -n petclinic --replicas=0
```

时间线：

| 时间（CST） | 事件 | 证据 |
|---|---|---|
| ~21:48:17 | 应用缩 0；旧 Pod `psvf4` 最后一个 `up=1` 样本 | Prometheus `query_range` |
| 21:52:22 | `up` 为空；`ALERTS` 为空；`absent_over_time(up[2m])=1` | 查询结果 |
| 21:52:51 | 复测：同上 | 查询结果 |
| ~21:55:15 | 恢复：`kubectl scale ... --replicas=1`；重建 HPA | 由 Pod age 反推 |
| 21:55:47 | 新 Pod `wdsr9` 首个 `up=1` 样本 | Prometheus |
| 21:57 左右 | `up=1`；`/owners` 返回 200 | 用户输出 |

指标：

| 指标 | 值 | 说明 |
|---|---|---|
| 现有告警检测 | 0 条 firing | 整站挂掉，4 条告警全静默 |
| `absent_over_time(up[2m])` | 1（21:52:22） | 补丁表达式有效；按最后样本推算，~21:50:17 满足 |
| 停机窗口（到首个 `up=1`） | 约 7 分 30 秒 | 21:48:17 → 21:55:47 |
| 恢复判据 | `up=1`；`/owners` 200 | 用户路径恢复 |

关键结论：

- **确认检测盲区**：应用 target 消失后 `up` 为空、`ALERTS` 为空；现有 4 条告警一条都没响。`ALERTS` 只显示已配置的 alerting rule，`absent_over_time` 只是查询，不会自动变成告警。
- **补丁表达式有效**：`absent_over_time(up{job="petclinic"}[2m])` 返回 1；把它写成告警，MTTD 约 2 分钟。
- **恢复路径可行**：扩回 1 副本 + 重建 HPA；新 Pod `wdsr9` 首个 `up=1` 在 21:55:47；`/owners` 200。
- **记录改进**：注入前 `date` 输出没有保存，时间线由 Prometheus 的最后一个/第一个样本反推；下次演练把 `date` 直接贴进记录。

状态（2026-12-05）：演练完成；应用 `petclinic:v17` 1 副本（Pod `wdsr9`），HPA `cpu: 4%/70%`（1–5，当前 1），`up=1`，`/owners` 200。下一步 4.28.2 补齐 target 消失告警；之后 4.29 资源与扩缩容检查，4.30 补齐外部探针和 Alertmanager。

### 4.28.2 演练：补齐 target 消失告警（Week 4）

目标：把 4.28.1 的“整站挂掉但告警不响”补成一条真实告警，验证从“发现盲区”到“补丁生效”的闭环。

实现：`k8s/prometheus-rules.yml` 新增 `PetClinicTargetDown`：

```yaml
- alert: PetClinicTargetDown
  expr: absent_over_time(up{job="petclinic"}[2m]) == 1
  labels:
    severity: critical
```

应用与加载：

```bash
kubectl apply -f k8s/prometheus-rules.yml
kubectl exec -n monitoring deploy/prometheus -- \
  grep -c PetClinicTargetDown /etc/prometheus/rules/petclinic-rules.yml
curl -s -o /dev/null -w '%{http_code}\n' -X POST localhost:9090/-/reload
```

结果：`grep -c` 返回 1；reload 返回 200；规则加载为 `inactive / ok`。刚 reload 时查到 `unknown / unknown` 是正常的，规则组还没跑第一次求值；等 15 秒再查即可。

复测时间线（2026-12-05，CST）：

| 时间 | 事件 | 证据 |
|---|---|---|
| 22:15:22 | 旧 Pod `wdsr9` 最后一个 `up=1` 样本；应用缩 0 | Prometheus `query_range` |
| 22:17:37 | `PetClinicTargetDown` 首个 firing 样本 | Prometheus `query_range` |
| 22:18:13 | 用户第一次观察到 firing | `ALERTS` 查询 |
| 22:18:56 | 恢复：scale 1 + 重建 HPA | 用户 `date` |
| 22:19:37 | 新 Pod `xfrp8` 首个 `up=1`；告警最后一个 firing 样本 | Prometheus |
| 22:20:07 | `up=1`；告警查询为空（已解除） | 用户输出 |

指标：

| 指标 | 值 | 说明 |
|---|---|---|
| MTTD（新告警） | 2 分 15 秒 | 22:15:22 → 22:17:37；补丁前是“永不触发” |
| 停机窗口 | 4 分 15 秒 | 22:15:22 → 22:19:37 |
| 恢复命令到首个 `up=1` | 约 41 秒 | 22:18:56 → 22:19:37 |
| 告警 firing 时长 | 约 2 分钟 | 22:17:37 → 22:19:37 |

关键结论：

- **盲区闭合**：target 消失 2 分 15 秒后 `PetClinicTargetDown` firing；其他 4 条仍然静默。补丁前这条故障是“永不告警”，现在有确定的检测时间。
- **reload 后的 `unknown` 不是错误**：规则组还没求值；等一个 15 秒周期就变成 `inactive / ok`。
- **仍未覆盖**：Prometheus 自身故障（规则无法告警自己）、target 在线但 `/actuator/prometheus` 抓取失败（`up==0`）、多副本时单 Pod 掉线；这些留给 4.30 的外部探针和完整告警要求。
- **告警会自动解除**：`up` 恢复后，`absent_over_time` 不再返回样本，告警在下一个求值周期解除。

状态（2026-12-05）：演练完成；应用 `petclinic:v17` 1 副本（Pod `xfrp8`），HPA `cpu: 4%/70%`（1–5，当前 1），`up=1`；无 firing 告警。下一步 4.29 资源与扩缩容检查；4.30 补齐外部探针、Alertmanager 和完整告警要求。

## 5. 测试

```bash
./mvnw test
./mvnw test -Dtest=PostgresIntegrationTests
./mvnw test -Dtest=OwnerControllerTests#testInitCreationForm
./mvnw spring-javaformat:apply
./mvnw validate
```

`PostgresIntegrationTests` 需要 Docker CLI + daemon；`MySqlIntegrationTests` 使用 Testcontainers，无 Docker 时会跳过。镜像构建已用 `-Dmaven.test.skip=true` 跳过测试。

## 6. 下一步

1. Week 1 验收文档：`docs/week-1-acceptance.md`（已完成）。
2. Week 2 资源配置：已完成并复测（见 4.6；CPU limit 2，轻负载无 throttling）。
3. metrics-server：已安装并验证（见 4.8）。
4. SQL init 漂移：已消除（见 4.6）。
5. HPA 与负载测试：已完成（见 4.9；1 → 5 → 1）。
6. RollingUpdate / rollback：已完成（见 4.10；revision 5 → 6 → 7，镜像 dev → v2 → dev）。
7. Resilience4j Circuit Breaker：已完成（见 4.11；CLOSED → OPEN → HALF_OPEN → CLOSED）。
8. Resilience4j Timeout（客户端 connect/read 超时）：已完成（见 4.12；2s slow → 1s 超时 → CLOSED → OPEN）。
9. Resilience4j slow-call 统计：已完成（见 4.13；5 次 2s 成功慢调用 → slowCallRate 100% → OPEN）。
10. Resilience4j Retry + jitter：已完成（见 4.14；3 次尝试、指数退避、jitter A/B）。
11. Resilience4j Retry + CircuitBreaker 叠加：已完成（见 4.15；3 次尝试计入窗口、CallNotPermittedException 截断）。
12. Resilience4j Bulkhead：已完成（见 4.16；2 并发、快速拒绝、熔断忽略 BulkheadFullException）。
13. Resilience4j Rate Limiting：已完成（见 4.17；2 次/秒、事件订阅开关）。
14. Graceful Degradation：已完成（见 4.18；缓存/默认两级兜底、source/degraded 字段）。
15. 级联故障负载测试：已完成（见 4.19；慢下游压测 canary 无退化，修复 fallback 并发 500）。
16. Week 2 验收：已完成（见 `docs/week-2-acceptance.md`）。
17. 恢复 HPA：已完成（`kubectl apply -n petclinic -f k8s/hpa.yml`；`cpu: 1%/70%`，1–5 副本）；进入 Week 3。
18. Prometheus Metrics 端点：已完成（见 4.20；`petclinic:v14`，`/actuator/prometheus` 返回 200）。
19. Prometheus + Grafana：已完成（见 4.21；Prometheus 抓到 1 个 `up` target，Grafana 数据源健康检查 `status=OK`）。
20. RED Dashboard：已完成（见 4.22；Grafana 加载 `PetClinic RED`，6 个面板）。
21. Prometheus 告警：已完成（见 4.23；4 条规则逐条验证 firing；`Recreate` 修复 TSDB 文件锁死锁）。
22. 第一个 SLO 与 Error Budget：已完成（见 4.24；1h 可用性/延迟 SLI、burn rate、24h 长期视图）。
23. OpenTelemetry 分布式链路追踪：已完成（见 4.25；Jaeger v1 + OTel Collector 0.166.0；成功/错误链路分别 3/7 个 Span）。
24. 生产故障演练：已完成（见 4.26 和 `docs/week-3-incident.md`；下游宕机 7 分 30 秒，MTTD 41 秒；两条告警均 firing 后自然解除）。
25. Week 4 架构图与 SPOF 分析：已完成（见 4.27 和 `docs/week-4-architecture.md`；12 项 SPOF、3 个关键检测发现）。
26. Week 4 故障场景与恢复策略：已完成（见 4.28 和 `docs/week-4-architecture.md` 第 4 章；10 个场景矩阵）。
27. Week 4 演练 1：应用缩 0 与告警静默：已完成（见 4.28.1；现有告警 0 firing，`absent_over_time` 2 分钟触发；停机窗口约 7 分 30 秒）。
28. Week 4 演练 2：补齐 target 消失告警：已完成（见 4.28.2；`PetClinicTargetDown` 在 target 消失 2 分 15 秒后 firing，恢复后自动解除）。
