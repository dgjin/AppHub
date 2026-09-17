# Runner 恢复与失租处置

本文档描述**已实现**的 Runner 失租、冻结与人工裁决流程，以及 Linux 上的恢复演练步骤。涉及的操作原语都在代码中并有真实 MySQL 测试支撑；生产 OS 最小权限与 Linux 演练证据属于部署阶段，尚未产出。

## 已实现的原语

| 原语 | 位置 | 行为 |
|---|---|---|
| 领取 | `dev.apphub.core.execution.JobLeaseService#claim` | 短事务 `FOR UPDATE SKIP LOCKED`，提交后才执行；`lease_generation` 每次领取递增 |
| 续租 | 同上 `#renew` | 仅当前 `lease_owner` + `lease_generation` 可续，使用数据库时钟 |
| 写回 | 同上 `#finish` / `#freeze` | 代次守卫：陈旧持有者或他人更新 0 行 |
| 失租对账 | `dev.apphub.core.execution.JobRecoveryService#freezeExpiredLeases` | 按数据库时钟找出过期租约，冻结为 `UNKNOWN` + `LEASE_EXPIRED`，若持有者已续租则不覆盖 |
| 人工裁决 | 同上 `#requeueAfterAdjudication` | 仅当任务为 `UNKNOWN`、**无任何持有者**、且代次等于复核的那一代时才放回队列 |
| 执行循环 | `dev.apphub.runner.execution.RunnerJobLoop` | 启动时先 `reconcile()` 冻结失租任务，再开始领取；进程无法确认停止时冻结而非标记超时 |
| 输出 | `dev.apphub.core.execution.JobLogStore` | 逐字节落盘，读取时分页与脱敏 |
| 目标锁 | `dev.apphub.core.release.TargetLeaseService` | 部署前单条条件 UPDATE 独占领取（同 job 可重入），确认终态写回后释放；启动对账回收"已终态但未释放"的锁（崩溃窗口），`UNKNOWN`/`RUNNING` 持锁阻止接管；活动指针切换为 NULL 安全 CAS |

## 处置流程

1. **检测**：Runner 启动时以及每轮领取前调用 `freezeExpiredLeases`。发现的过期租约被置为 `UNKNOWN`，`error_code = LEASE_EXPIRED`，租约清空。
2. **冻结期间**：该任务不会出现在领取队列中（`status <> 'QUEUED'`），因此**不会被自动重跑**。这一点是刻意的：副作用可能已经发生，盲目重放会重复执行。
3. **进程身份核验**：处置前必须确认旧进程确实已结束。核验对象是**受管实例记录**（`service_instances` 的 pid / 进程启动时间 / host boot id / 进程组），而不是一个可被复用的裸 PID。
4. **人工裁决**：运维通过 `JobRecoveryService#requeueAfterAdjudication(jobId, reviewedGeneration)` 显式决定继续执行；参数是运维**实际复核过的租约代次**，代次不符即拒绝。放弃执行则保持 `UNKNOWN`，不做任何状态伪装。
5. **审计**：裁决与重排应记录操作者、任务 ID、原代次与新状态；不得把 `UNKNOWN` 改写为 `SUCCEEDED`/`FAILED` 来"清理"队列。
6. **并发副作用防护**：同一项目内的构建/发布/清理互斥，目标活动指针由目标行锁保护；判定"旧进程仍在跑"时不得启动新的副作用。

## 平台差异（macOS 开发 vs Linux 生产）

- **进程身份**：Linux 上以 `host_boot_id` + 进程启动时间 + 进程组识别；macOS 无同等 boot id，本地开发只做存在性与启动时间核验，不作为生产依据。
- **进程组**：Linux 可用 `setsid` 让子孙进程同组，终止整组；macOS 行为不同，本地不承诺整树清理。
- **文件系统**：大小写敏感性与链接语义不同，路径校验以解析后的真实路径为准。
- **权限**：生产 Runner 以独立低权限 OS 用户运行，不继承管理员/API 密钥，不挂载 Docker socket（属部署阶段验证）。

## Linux 恢复演练（步骤，可复现）

1. 启动一个 Runner（身份 `runner-a`），提交一个长于其租约的一次性任务。
2. `kill -9` 该 Runner 进程。数据库时钟超过租约后，任务仍为 `RUNNING`。
3. 启动第二个 Runner（身份 `runner-b`）：启动日志应报告冻结了 1 个失租任务；该任务变为 `UNKNOWN` + `LEASE_EXPIRED`，且**未**被 `runner-b` 执行。
4. 核验旧进程确实不存在（按受管实例的 pid + 启动时间 + host boot id 判断，而非仅凭 PID）。
5. 以复核后的代次调用 `requeueAfterAdjudication`，确认任务回到 `QUEUED` 并被重新领取，新代次严格大于原代次。
6. 若进程无法确认结束，保持 `UNKNOWN` 并记录人工处置结论。

**当前状态**：步骤 1–6 中由代码保证的部分（冻结、不自动重试、代次守卫重排、代次递增）已有真实 MySQL 测试；**步骤 3–6 的整机演练尚未在 Linux 上执行**，因此 P3-09 的 `linux-runner-recovery.json` 证据尚未产出，该门禁保持 pending。
