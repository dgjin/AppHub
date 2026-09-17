# 运维监控与告警（P6-04）

本文件是监控面（`/actuator/prometheus`）、告警规则（`deploy/monitoring/`）与结构化日志的操作手册：指标含义、未知语义、每条告警的处理步骤与恢复确认方式。生产部署（账户、目录、systemd）见 `docs/deployment.md`；备份与恢复流程见 `docs/backup-restore.md`（备份侧 P6-05 已交付；隔离 Linux 恢复演练 P6-06 已执行，证据 `docs/evidence/P6/restore-drill.json`）。

受控演练记录：`docs/evidence/P6/monitor-alert-drill.json`（真实 Prometheus 3.0.1 + Alertmanager 0.28.1 + 本仓配置：告警触发→送达→按本文件处理步骤执行→恢复确认）。生产 Linux 主机上的监控栈（Prometheus/Alertmanager）实机部署未做（P6-03 实机演练为 apphub 本体安装/升级〔隔离 colima Ubuntu guest〕，不含监控栈）；真实 pager/邮件外送通道由部署方替换接收端后自行验证。

## 信号总览

所有 `apphub_*` 指标来自同一份"观测快照"（`apphub.operations`，默认每 5s 刷新、60s 过期）：一次采集同时读取队列、租约、Runner 心跳、健康时效与文件系统信号，因此同一抓取内的各指标互相一致，抓取本身永不触碰数据库。

| 指标 | 含义 | 正常取值 | 未知（NaN）的场合 |
| --- | --- | --- | --- |
| `apphub_jobs_queued` | 等待领取的执行任务数 | 接近 0 | 观测过期或 DB 读取从未成功 |
| `apphub_jobs_oldest_queued_age_seconds` | 最老排队任务的年龄（秒） | 队列空时为 0 | 同上 |
| `apphub_jobs_expired_leases` | 租约已过期仍 RUNNING 的任务数（失租） | 0 | 同上 |
| `apphub_jobs_frozen_unknown` | 冻结在 UNKNOWN 的任务数 | 0 | 同上 |
| `apphub_runners_registered` | STARTING/RUNNING 的 Runner 实例数 | 生产 ≥ 1 | 同上 |
| `apphub_runner_heartbeat_age_seconds{identity}` | 每个注册 Runner 的心跳年龄 | 秒级（心跳间隔默认 10s） | 观测过期；无注册 Runner 时无该行 |
| `apphub_runner_max_heartbeat_age_seconds` | 最老注册 Runner 的心跳年龄 | 秒级 | 观测过期 |
| `apphub_service_instances_health_unknown` | 非 STOPPED 且健康证据未知/超期的实例数 | 0 | 观测过期 |
| `apphub_db_up` | 最近一次观测是否到达数据库 | 1 | 从不 NaN：失败时保持上次读数并报 0 |
| `apphub_observation_age_seconds` | 当前观测的年龄 | < 过期窗口（60s） | 从未成功时 NaN |
| `apphub_observation_fresh` | 观测是否在过期窗口内 | 1 | 从不 NaN：过期即 0 |
| `apphub_disk_used_ratio{path}` | 配置磁盘路径所在文件系统的已用比例 | < 0.85（P6-07 预算） | 路径不可测量；未配置路径时无该行 |
| `apphub_backup_present` | 备份目录中是否存在备份文件 | 1 | 备份目录未配置 |
| `apphub_backup_age_seconds` | 最新备份的年龄（秒） | < 26h（P6-07 预算：RPO 24h + 2h 宽限） | 无备份文件或目录未配置 |

实例健康时效与实例视图共用 `apphub.health.stale-after-seconds`（默认 120s，P6-07 预算）：超过窗口的探测结果一律呈现为 UNKNOWN，过期证据不会继续声称 UP。

## 未知语义（未知不是健康）

- **过期即未知**：读数超过 `apphub.operations.staleness-seconds`（默认 60s）后，所有数据面指标按 NaN 输出，同时 `apphub_observation_fresh` 变为 0、`apphub_observation_age_seconds` 继续计数——"过期"本身可见，且 `ApphubObservationStale` 告警兜底。
- **失败不编造**：DB 读取失败时保留最后一次成功读数（按同一过期规则老化），`apphub_db_up` 报 0。恢复后下一次刷新回到当前值。
- **抓取不被数据库拖垮**：数据库读取在刷新线程执行，一次抓取最多等待 `apphub.operations.refresh-wait-seconds`（默认 5s）即按当前观测应答；窗口属于刷新尝试本身（一次抓取的多次读数共享同一剩余窗口，不会逐个叠加），慢拒绝的连接不会把指标端点拖过采集方的 scrape 超时，`up{job="apphub-api"}` 在数据库故障期间保持 1，描述故障的信号不会先死于故障本身。
- **未配置不冒充 0**：未配置的备份目录/磁盘路径输出 NaN，绝不输出 0（0 表示"已测量且没有备份"，两者必须可区分）。
- **告警无法把 NaN 当健康**：PromQL 中 NaN 不满足任何阈值比较；对"未知"本身设防的规则使用 `x != x`（NaN 自比）或 `apphub_observation_fresh == 0`。

## 告警规则

规则文件 `deploy/monitoring/apphub-alerts.yml`（15 条，promtool 校验通过）；路由与抑制 `deploy/monitoring/alertmanager.yml`（amtool 校验通过）。阈值已按 P6-07 确认的容量/延迟预算标定（磁盘 85%、备份 26h、排队 p95 60s）；调整必须留档并同步 `docs/evidence/P6/nfr-budgets.json`，不得为消除告警而删除规则。

| 告警 | 条件（for） | 级别 | 处理 |
| --- | --- | --- | --- |
| `ApphubMetricsMissing` | `up{job="apphub-api"} == 0`（5m） | critical | [ApphubMetricsMissing](#apphubmetricsmissing) |
| `ApphubObservationStale` | `apphub_observation_fresh == 0`（1m） | critical | [ApphubObservationStale](#apphubobservationstale) |
| `ApphubDatabaseUnreachable` | `apphub_db_up == 0`（2m） | critical | [ApphubDatabaseUnreachable](#apphubdatabaseunreachable) |
| `ApphubQueuedBacklog` | `apphub_jobs_queued > 20`（15m） | warning | [ApphubQueuedBacklog](#apphubqueuedbacklog) |
| `ApphubQueuedJobAged` | `apphub_jobs_oldest_queued_age_seconds > 1800`（5m） | warning | [ApphubQueuedJobAged](#apphubqueuedjobaged) |
| `ApphubExpiredLeases` | `apphub_jobs_expired_leases > 0`（5m） | warning | [ApphubExpiredLeases](#apphubexpiredleases) |
| `ApphubFrozenJobs` | `apphub_jobs_frozen_unknown > 0`（5m） | critical | [ApphubFrozenJobs](#apphubfrozenjobs) |
| `ApphubNoRunners` | `apphub_runners_registered == 0`（10m） | warning | [ApphubNoRunners](#apphubnorunners) |
| `ApphubRunnerHeartbeatStale` | `apphub_runner_max_heartbeat_age_seconds > 300`（5m） | warning | [ApphubRunnerHeartbeatStale](#apphubrunnerheartbeatstale) |
| `ApphubHealthEvidenceStale` | `apphub_service_instances_health_unknown > 0`（10m） | warning | [ApphubHealthEvidenceStale](#apphubhealthevidencestale) |
| `ApphubDiskPressure` | `apphub_disk_used_ratio > 0.85`（15m） | warning | [ApphubDiskPressure](#apphubdiskpressure) |
| `ApphubDiskUnknown` | `apphub_disk_used_ratio != apphub_disk_used_ratio`（15m） | warning | [ApphubDiskUnknown](#apphubdiskunknown) |
| `ApphubBackupMissing` | `apphub_backup_present == 0`（2m） | critical | [ApphubBackupMissing](#apphubbackupmissing) |
| `ApphubBackupStale` | `apphub_backup_age_seconds > 93600`（15m） | critical | [ApphubBackupStale](#apphubbackupstale) |
| `ApphubBackupUnknown` | `apphub_backup_present != apphub_backup_present`（15m） | warning | [ApphubBackupUnknown](#apphubbackupunknown) |

抑制规则：观测面三条 critical（MetricsMissing/ObservationStale/DatabaseUnreachable）触发期间抑制全部 warning（读数不可核验时预警没有行动价值）；`ApphubBackupMissing` 抑制备份年龄类告警（目录为空时年龄无意义）。恢复通知（resolved）与触发走同一通道（`send_resolved: true`）。

## 处理步骤（Runbook）

每条告警的"恢复确认"都以指标回到正常且告警 resolved 为准，不以"进程还在"为准。常用核验命令：

```sh
# 当前观测（无需登录，采集器白名单之外的对等方需要 admin 会话）
curl -s http://127.0.0.1:8081/actuator/prometheus | grep -E 'apphub_(db_up|observation_fresh|backup_present|jobs_queued)'
# 服务日志（结构化，一个 JSON 一行）
journalctl -u apphub-api -o cat --since '30 min ago'
```

### ApphubMetricsMissing

- 处理：确认 `systemctl status apphub-api`；进程不在则 `journalctl -u apphub-api` 找退出原因（OOM、配置、端口占用），按 `docs/deployment.md` 的启动顺序恢复；进程在但 scrape 失败时确认 API 仍监听 `127.0.0.1:8081`（`ss -ltnp | grep 8081`）且 `deploy/monitoring/prometheus.yml` 的 target 未被改动。
- 恢复确认：Prometheus 中 `up{job="apphub-api"}` 回到 1，`apphub_observation_fresh` 为 1，告警 resolved。

### ApphubObservationStale

- 处理：说明观测刷新连续失败。先看 `apphub_db_up`：为 0 按 DatabaseUnreachable 处理；为 1 时检查 API 日志中观测刷新线程（`grep OperationsSnapshotService journalctl` 输出）是否被长时间阻塞（GC、慢查询、磁盘 IO），并核对 `apphub.operations.refresh-seconds` 配置未被改大。
- 恢复确认：`apphub_observation_fresh` 回到 1、`apphub_observation_age_seconds` 回到刷新间隔量级，告警 resolved。

### ApphubDatabaseUnreachable

- 处理：确认 MySQL 服务 `systemctl status mysql`；连接数/磁盘满（`df -h`）是常见根因；核对 `/etc/apphub/api.env` 中 DB 连接参数未被改动；用 `deploy/sql` 的只读账户手工连通性验证（凭据经 secret 文件，勿置于命令行）。数据库侧故障先按数据库手册恢复。
- 恢复确认：`apphub_db_up` 回到 1；随后 `apphub_jobs_queued` 等恢复为数值（不再是 NaN），告警 resolved。

### ApphubQueuedBacklog

- 处理：确认 Runner 是否在线（`apphub_runners_registered`、`ApphubNoRunners`）；在线但队列不降时检查 Runner 日志与租约状态（`apphub_jobs_expired_leases`），按容量评估增开 Runner（多 Runner 共享同一租约表）。若为一次性批量提交，属预期负载，登记后调整告警阈值（已确认的排队预算为 p95 60s，见 `docs/evidence/P6/nfr-budgets.json`）。
- 恢复确认：`apphub_jobs_queued` 回落至阈值内且 `ApphubQueuedJobAged` 不触发。

### ApphubQueuedJobAged

- 处理：取最老排队任务（`SELECT id, status, created_at FROM execution_jobs WHERE status='QUEUED' ORDER BY created_at LIMIT 5;`），判断是否被卡住：无 Runner、类型不支持、依赖目标不可用。按任务类型处理或取消。30 分钟的阈值远超已确认的排队预算（p95 60s），触发即说明存在被卡住的任务或 Runner 容量不足，而不是正常波动。
- 恢复确认：`apphub_jobs_oldest_queued_age_seconds` 回落到预算内，告警 resolved。

### ApphubExpiredLeases

- 处理：失租意味着执行方（Runner）停止续租且未收尾。正常路径由恢复服务在 Runner 退出后回收（见 P4 恢复语义与 `E/P4` 证据）；先确认该 Runner 实例状态（`apphub_runner_heartbeat_age_seconds`、Runner 主机状态）。若恢复服务未在合理窗口内回收，检查恢复开关/日志，并按数据库手册处置异常 `RUNNING` 任务（先取证：任务 id、Runner、时间线）。
- 恢复确认：`apphub_jobs_expired_leases` 回到 0，且队列中不再有租约过期的 RUNNING 任务。

### ApphubFrozenJobs

- 处理：UNKNOWN 任务不自动重试也不能完成，需人工对账：确认远端进程是否仍在（进程身份/端口）、产物是否已落地，然后按运维流程转为失败重排或标记完成（数据库手册中的对账语句；无对账语句前不得直接改状态）。取证后再动。
- 恢复确认：`apphub_jobs_frozen_unknown` 回到 0 且不再新增。

### ApphubNoRunners

- 处理：`systemctl status apphub-runner`；确认 `runner_instances` 有 STARTING/RUNNING 行且 identity 与 `/etc/apphub/runner.env` 一致；Runner 启动需要 DB 凭据与注册行（见 `docs/deployment.md` 与 `deploy/sql/runner-registration.sql.template`）。
- 恢复确认：`apphub_runners_registered ≥ 1`，对应心跳秒级刷新。

### ApphubRunnerHeartbeatStale

- 处理：Runner 进程活着但不写心跳：检查 Runner 日志（`journalctl -u apphub-runner`）、DB 写白名单（`runner_instances` 心跳 UPDATE）与主机负载；心跳间隔配置 `APPHUB_RUNNER_HEARTBEAT_INTERVAL_SECONDS` 应远小于阈值 300s。
- 恢复确认：`apphub_runner_max_heartbeat_age_seconds` 回到秒级，告警 resolved。

### ApphubHealthEvidenceStale

- 处理：说明有实例的健康探测未在执行或结果未落库。检查探测调度进程（API 侧）日志与实例状态；对 UNKNOWN 实例按 P3 实例视图的处置流程重新探测；确认 `apphub.health.stale-after-seconds` 未被误调大到掩盖探测停摆。
- 恢复确认：`apphub_service_instances_health_unknown` 回到 0；相关实例健康证据时间刷新。

### ApphubDiskPressure

- 处理：定位路径（`df -h <path>`），清理日志/旧制品按 `docs/deployment.md` 保留策略执行；备份清理只用 `tools/apphub-backup.py prune`（默认 dry-run，绝不手工删最新一份，见 `docs/backup-restore.md` §6）；日志单任务 50 MiB 上限与制品 5 GiB 配额只拒绝新的超额写入（日志截断并标记、制品 409 拒绝），已有字节不会自动回收，扩展文件系统属容量工程。数据库所在盘接近满需优先处理（写入失败会级联为 DatabaseUnreachable）。
- 恢复确认：`apphub_disk_used_ratio{path}` 回落至 0.85 以下，告警 resolved。

### ApphubDiskUnknown

- 处理：确认路径存在、属主/权限允许 `apphub-api` 账户 `stat`（`sudo -u apphub-api stat <path>`）、挂载未丢失；`/etc/apphub/api.env` 中 `APPHUB_OPS_DISK_PATHS` 与实际路径一致。不可测量不得当作健康——要么修复测量，要么移除误配路径并把决定留档。
- 恢复确认：`apphub_disk_used_ratio{path}` 为数值（非 NaN），告警 resolved。

### ApphubBackupMissing

- 处理：备份目录为空即"无备份可恢复"。以工具入口补跑：`python3 tools/apphub-backup.py create …`（生产命令与目录见 `docs/backup-restore.md` §8）；确认备份作业 cron/systemd timer 与写入权限（目录为 root:apphub 0750，API 只读）。注意监控的"存在"只看文件、不判断状态——**只有 `verify` 通过且 `manifest.json` 的 `status=passed` 的集才算可恢复备份**（`docs/backup-restore.md` §5/§8）。
- 恢复确认：`apphub_backup_present` 为 1、`apphub_backup_age_seconds` 为新鲜值、最新集 `verify` 通过，告警 resolved。

### ApphubBackupStale

- 处理：最新备份超过 26h（P6-07 预算，对应 24h RPO；保留按 `docs/backup-restore.md` §6 日 7/周 4）：检查备份作业近期退出码与日志、目标目录空间、备份源（DB/受控目录）可读性；补跑一次 `create`。若上次 `status=failed`，按 `manifest.json` 的 `problems` 处理缺口（缺失/形态不符的引用）后重跑；失败集不得当作可恢复备份。
- 恢复确认：`apphub_backup_age_seconds` 回到预算内、最新集 `verify` 通过，告警 resolved。

### ApphubBackupUnknown

- 处理：`apphub_backup_present` 为 NaN：备份目录未配置或 API 账户不可读（目录不可遍历/无文件都返回未知，见 `docs/backup-restore.md` §7 的 walk 深度 2 约束）。补齐 `APPHUB_OPS_BACKUP_DIRECTORY`，或按 §7 修复 stamp 目录权限（0750、组可遍历）并确认备份集保持两层扁平结构。监控自身缺口不因"暂未上线备份"而豁免——若决定不监控备份，必须留档为已批准例外。
- 恢复确认：`apphub_backup_present` 为 0 或 1（不再是 NaN）。

## 结构化日志

生产 profile（API 与 Runner 的 systemd 单元均显式启用 `--spring.profiles.active=production`）输出 ECS 结构化控制台日志：一行一个 JSON 对象，journald 原样收集，按字段过滤/聚合，不再解析散文。字段按 ECS 命名（JSON 中按 ECS 惯例嵌套，如 `log.level` 即 `{"log":{"level":...}}`）：`@timestamp`、`ecs.version`、`log.level`、`log.logger`、`message`、`process.pid`、`process.thread.name`、`service.name`（服务名，取自 `spring.application.name`）、`service.environment`（production）；请求内携带 `traceId`（顶层字段，MDC，与响应头 `X-Trace-Id` 同值），异常附 `error.type`/`error.stack_trace`。

```sh
journalctl -u apphub-api -o cat -n 20 | jq -c '{t:."@timestamp",level:.log.level,msg:.message}'
journalctl -u apphub-api -o cat | jq -c 'select(.log.level=="ERROR")'
# 按请求追溯
journalctl -u apphub-api -o cat | jq -c 'select(.traceId=="<X-Trace-Id>")'
```

作业输出（任务 stdout/stderr）不进入结构化日志：它按 `apphub.logs.directory` 以纯文件保存，由任务控制台的日志接口读取（见 P5 日志面语义）。Runner 服务日志同为 ECS 结构化；其子进程输出仍为普通字节流。

## 采集与部署

`deploy/monitoring/` 三份文件安装到目标主机同一目录（示例 `/etc/apphub/monitoring/`）：

```sh
# 校验（随发行版包提供 promtool/amtool；本仓受控演练用官方 3.0.1/0.28.1 二进制）
promtool check config /etc/apphub/monitoring/prometheus.yml
promtool check rules /etc/apphub/monitoring/apphub-alerts.yml
amtool check-config /etc/apphub/monitoring/alertmanager.yml
# 启动（默认端口：Prometheus 9090、Alertmanager 9093；prometheus.yml 的
# alerting 目标与 alertmanager 默认监听一致）
prometheus --config.file=/etc/apphub/monitoring/prometheus.yml \
  --storage.tsdb.path=/var/lib/apphub/prometheus
alertmanager --config.file=/etc/apphub/monitoring/alertmanager.yml \
  --storage.path=/var/lib/apphub/alertmanager
```

- 采集只走回环：API 只绑定 `127.0.0.1:8081`，nginx 对 `/actuator/` 恒 404（见 `deploy/nginx/apphub.conf`），因此 collector 必须与 API 同主机、直连回环地址；不得为监控把 actuator 暴露到 TLS 前端。
- 指标端点是对等地址白名单（`apphub.security.metrics-allow`，默认 `127.0.0.1,::1`）：同主机 collector 用默认值即可；容器化/远程 collector 必须把其来源地址以字面 IP 加入 `APPHUB_SECURITY_METRICS_ALLOW`（启动时拒绝域名/CIDR/通配符，配置错误直接失败而非放宽）。其余对等方仍需 admin 会话。
- 路由接收端：`alertmanager.yml` 出货指向回环 relay（`127.0.0.1:9095`）。部署方把该地址替换为实际 pager/聊天通道（凭据放 relay 或接收端，不入本文件）。

## 未覆盖（如实登记）

- 生产 Linux 主机上的 Prometheus/Alertmanager 实机部署（P6-03 实机演练范围为 apphub 本体安装/升级〔隔离 colima Ubuntu guest〕，不含监控栈）。
- 真实 pager/邮件/聊天外送通道的送达验证：演练使用本机 webhook relay 接收（送达语义与真实通道相同，但运营商侧未纳入）。
- 容量阈值确认：`ApphubQueuedBacklog` 等起始阈值为保守默认，P6-07 确认后调整。
- 备份内容/保留策略：备份侧已交付（P6-05，`docs/backup-restore.md`）；本文件只覆盖"备份年龄"信号；恢复侧演练已由 P6-06 在隔离 Linux 栈真实执行（`docs/backup-restore.md` §9/§11、`docs/evidence/P6/restore-drill.json`）。
