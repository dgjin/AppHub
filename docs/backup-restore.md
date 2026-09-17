# 备份与恢复（P6-05）

本文件是 apphub 状态（数据库 + 受控目录）的备份规程、备份集格式与恢复流程：一致性点为什么有效、DB 行与磁盘文件的引用清单如何核对、加密密钥为什么必须与备份分离、摘要/保留/权限怎么落地，以及丢失密钥与备份缺口的实际后果。

**状态如实声明**：备份/恢复工具（`tools/apphub-backup.py`）与本文档已交付并通过自动化验证与开发环境真实演练（`docs/evidence/P6/backup-manifest-redacted.json`）；**隔离 Linux 恢复演练已执行**（P6-06：`tools/restore-drill.py`，证据 `docs/evidence/P6/restore-drill.json`——完全毁灭→恢复→对账→复服务 17 checks 全过、RPO 标记 provably absent、RTO 实测），RPO/RTO **目标值标定**仍待 P6-07。监控与告警的备份年龄信号见 `docs/operations.md`；生产目录/账户矩阵见 `docs/deployment.md`。

## 1. 备份对象

| 对象 | 内容 | 位置（生产） |
| --- | --- | --- |
| 数据库 | `apphub` schema 全部 33 张表（V1–V6 Flyway 迁移，含触发器） | MySQL 8.4 |
| 秘密版本 | AES-GCM 密文 `<projectId>/<secretId>/<versionNo>.enc` | `/var/lib/apphub/secrets` |
| 配置快照 | 不可变 JSON `<projectId>/<configId>/<versionNo>.json` | `/var/lib/apphub/configs` |
| 发布制品 | 不可变字节 `<projectId>/<targetId>/<版本标签>/<jobId>.bin` | `/var/lib/apphub/artifacts` |
| 作业日志 | append-only `<jobId>.log`（明文，读取时脱敏） | `/var/lib/apphub/logs` |

排除项（有意不备份）：`workspace/`（构建工作区，可再生）、`imports/`（运维暂存的导入包，是输入不是状态）、`/opt/apphub/releases` 与二进制包（重新交付，见 P6-09）。

## 2. 一致性点：先 dump，后打包

顺序本身就是契约，工具按此执行，不要重排：

1. `mysqldump --single-transaction --hex-blob --no-tablespaces --set-gtid-purged=OFF --databases apphub` → **快照点 T0**；
2. 查询引用清单（storage key、job id）→ **T1 ≥ T0**；
3. 逐目录打包 tar.gz → **T2 ≥ T1**。

为什么这个方向安全：四个受控目录对产品路径都是 **append-only 且不可覆盖**（秘密/配置/制品一次写入，冲突即拒绝；日志只追加；表行由触发器拒绝 UPDATE/DELETE）。因此 T0 时点被引用的一切文件在 T0 之前就已存在，必然出现在更晚的 T2 归档里；T0 与 T2 之间新写入的文件也会进归档，它们没有（或尚未有）DB 引用，属于**多余副本而非缺口**。反向顺序（先打包后 dump）则可能丢失"打包之后、dump 之前"写入却被 dump 引用的文件——恢复时表现为"行在、文件不在"的保留损坏。

诚实边界：备份与发布/任务并发执行时，tar 可能捕获到正在追加的 `.log` 尾部中间态或 `.apphub-artifact-*.tmp` 写入残留；引用完整性只保证"被引用的文件存在且摘要可核验"，不保证并发写入瞬间的字节一致。生产建议在低峰执行；并发写入瞬间的一致性属运营侧策略，P6-06 演练在真实负载下完成了备份/恢复全链路、但未针对"写与打包重叠的瞬间"设计判别场景（如实登记于 §11）。

## 3. 引用清单（DB 行 ↔ 磁盘文件）

备份集的权威清单是 `manifest.json`；其中的引用核对（T1 → T2）按类型执行：

| 类型 | DB 引用 | 匹配规则 | 不匹配的处置 |
| --- | --- | --- | --- |
| secrets | `secret_versions.storage_key` | 每个 key 必须命中归档成员 | 缺 = 缺口，**备份失败** |
| configs | `config_versions.storage_key` | 同上 | 缺 = 缺口，**备份失败** |
| artifacts | `releases.storage_key` | 同上 | 缺 = 缺口，**备份失败** |
| logs | `execution_jobs.id` | `<jobId>.log` 存在性（尽力而为） | 无输出任务没有文件，属正常 |
| scripts | `script_versions.storage_key` | 仅登记引用，**没有文件面**——脚本版本定义全部保存在 `script_versions` 的列中，key 不指向磁盘文件 | 只做形态校验 |

- 每个 key 必须匹配对应存储类写出的形态（如 `^\d+/\d+/\d+\.enc$`）；不匹配的 key 无法安全寻址任何归档文件，单独列为 `invalid` 并使备份失败。
- 归档中无任何 DB 引用的文件（孤儿）单独计数：制品目录里的 `.apphub-artifact-*.tmp` 残留是写入中途被杀的进程留下的，永远不能成为可回滚 release，报告里单列 `tmpResidue`。
- `manifest.json` 记录每个归档成员的路径 + 字节数 + SHA-256，以及每类的命中/缺失/孤儿计数——引用清单不是"看起来对"，是可核对的结构。

## 4. 加密密钥分离（本项的安全核心）

两把密钥都在 `/etc/apphub/api.secrets.env`（0600 root:root），**永不属于备份集**：

| 密钥 | 用途 | 丢失的后果 | 保管要求 |
| --- | --- | --- | --- |
| `APPHUB_SECRET_MASTER_KEY` | AES-GCM 解密秘密版本（AAD 绑定项目/秘密/版本三元组） | 已存全部秘密版本**不可读**；pin 这些版本的发布/回滚 fail closed（`SECRET_VERSION_UNAVAILABLE`），绝不替换为最新值 | 与备份介质**分离**的受控离线保管（密码库/保险柜/另一个信任域）；换新密钥不能解密旧密文 |
| `APPHUB_LOG_CURSOR_KEY` | HMAC-SHA256 签名日志分页游标 | 日志读取 fail closed（503 `LOG_STORE_UNAVAILABLE`）；日志文件本身是明文存档，不受影响；换新键只作废在途游标 | 随部署秘密保管；优先级低于 master key |

- "分离"是字面意义：备份与密钥存放在同一台主机或同一个保险柜里，主机被毁/介质被盗时两者同时丢失——秘密版本即全部不可读。`deployment.md` 的凭据轮换章节已声明 master key 须"与数据库备份一起受控保管"，此处明确**是并行的两处，不是同一处**。
- 工具在每个备份集上执行密钥分离校验并记录布尔结论：扫描受保护状态的**文件名形态**（任何 `*.env`）、**内容标记**（`APPHUB_SECRET_MASTER_KEY=` / `APPHUB_LOG_CURSOR_KEY=` / `PRIVATE KEY-----`），以及经 `--forbid-value-env` 传入的实际密钥值字节；任一命中即备份失败（`keySeparation.absent=false`），报告只记录标记名，从不记录值。
- 恢复语义：备份只含密文与 DB 引用，**恢复时必须另行提供 escrow 中的密钥文件**；工具从不写入密钥。缺 master key 时，恢复出的秘密版本是永远打不开的字节——P6-06 演练已把该语义验证为**明确拒绝而非静默降级**：缺 key 与错 key 下秘密读取均 503 `SECRET_STORE_UNAVAILABLE`；错 key 下回滚请求 409 `SECRET_VERSION_UNAVAILABLE` 且零回滚任务落库（`E/P6/restore-drill.json` checks `fail-closed-missing-master-key` / `fail-closed-wrong-master-key`）。

## 5. 摘要与完整性

- 备份集为 `<备份目录>/apphub-backup-<stamp>/`（stamp 为 UTC，如 `20260916T093000Z`），顶层平铺少量文件：`apphub.sql.gz`、各目录的 `secrets.tar.gz`/`configs.tar.gz`/`artifacts.tar.gz`/`logs.tar.gz`（源目录不存在的类别记 `absent`）、`manifest.json`。
- 摘要：dump 与每个 tar.gz 有整体 SHA-256；tar 内每个成员也有独立 SHA-256。`verify` 重算整体摘要并核对成员名单；`restore` 在解开每个成员时逐字节重算成员摘要——**摘要不符即中止，不恢复可疑字节**（恢复前强制先 `verify`，没有跳过开关）。
- 备份集**未做静态加密**：`.enc` 内容本身是密文，但 dump 含口令哈希、审计与全部业务数据，属敏感材料。保护依赖目录权限、介质管理与 escrow 分离（未覆盖项见 §11）。

## 6. 保留

已确认预算（P6-07：RPO ≤24h、维护窗口 ≤15 min；调整须留档并同步 `docs/evidence/P6/nfr-budgets.json`）：

- 频率：每日 ≥1 次；建议系统 timer 执行，低峰时段。
- 保留：日备 ≥7 份、周备 ≥4 份（与 `docs/operations.md` 的 26h 备份年龄告警相容——24h RPO 加 2h 宽限，容忍一次漏跑）。
- 清理只经 `prune`：默认 dry-run（只列候选），`--apply` 才删除；保留策略为"每日最新 + 每周最新"的并集，不认识的目录不动；`keep-daily=0` 且 `keep-weekly=0` 被拒绝（不许删光）。绝不为腾空间手工删最新一份。

## 7. 权限

| 路径/文件 | 权限 | 说明 |
| --- | --- | --- |
| `/var/lib/apphub/backups` | 0750 root:apphub | 安装脚本创建；API 账户只读（组） |
| 备份集目录 `<stamp>/` | 0750 | 工具默认 `--dir-mode 750` |
| 备份集文件（含 dump） | 0600 | 工具默认 `--file-mode 600`；组仅可遍历目录，不能读文件 |

与监控的关系（`OperationsSnapshotService.readBackup`）：它用 `Files.walk(root, 2)` 扫备份目录的**最新文件**得出"存在 + 年龄"，并且只 `stat` 不读内容。因此备份集必须是**两层以内**的扁平结构（本设计满足：stamp 目录 + 顶层文件），且 `stamp/` 目录对 apphub 组可读可遍历（0750 满足）——目录不可遍历会让扫描失败，`apphub_backup_present` 变 NaN（UNKNOWN）而不是 0。工具在写入前即以 `--file-mode` **预创建**文件（dump 与各 tar.gz 同 manifest 一样从第一字节起就是 0600，不存在先 0644 再收紧的窗口）。恢复侧注意：`extract` 后文件属主是执行恢复的账户（生产为 root），必须按 `deploy/bin/apphub-install.sh` 的矩阵逐目录 `chown` 回位（secrets → apphub_api 0700，configs → apphub_api 0750，artifacts/logs → apphub_runner 0750/2750）。

## 8. 备份操作

工具：`tools/apphub-backup.py`（仅标准库；密码经 `MYSQL_PWD` 环境变量注入，不出现在命令行/清单/证据里）。

生产（root 执行；DB 账户建议用具备全表 SELECT 的最小权限账户，如 `apphub_api`）：

```sh
# 备份（权限与保留遵循上文；目录以交付包内路径为准）
python3 tools/apphub-backup.py create \
  --backup-dir /var/lib/apphub/backups \
  --secrets-dir /var/lib/apphub/secrets --configs-dir /var/lib/apphub/configs \
  --artifacts-dir /var/lib/apphub/artifacts --logs-dir /var/lib/apphub/logs \
  --db-user apphub_api --forbid-value-env APPHUB_SECRET_MASTER_KEY --forbid-value-env APPHUB_LOG_CURSOR_KEY
# 校验（恢复前强制执行；也可在备份后自检）
python3 tools/apphub-backup.py verify --backup /var/lib/apphub/backups/apphub-backup-<stamp>
# 保留（默认 dry-run）
python3 tools/apphub-backup.py prune --backup-dir /var/lib/apphub/backups --keep-daily 7 --keep-weekly 4
```

开发环境（经 `docker exec` 走隔离 MySQL 容器，不触碰其他资源）：

```sh
DOCKER_HOST="unix://$HOME/.colima/apphub/docker.sock" \
MYSQL_PWD="$(从 .local/mysql.env 读取，勿回显)" \
python3 tools/apphub-backup.py create --backup-dir .local/p605-backups \
  --dump-via docker:apphub-dev-mysql --db-user root \
  --secrets-dir .local/api-state/secrets --configs-dir .local/api-state/configs \
  --logs-dir .local/api-state/logs
```

- 退出码 0 = 引用完整且密钥扫描通过；非 0 时读 stdout 的 JSON 摘要与 `manifest.json` 的 `problems`，**不要**把 `status=failed` 的备份集当作可恢复备份（监控的"存在"只看文件，不判断状态）——处理缺口后重跑，并保留失败集供核对或按保留策略淘汰。
- 与告警联动：`ApphubBackupMissing`（目录无文件）先跑一次 `create`；`ApphubBackupStale`（>26h）检查失败原因后补跑；`ApphubBackupUnknown`（NaN）修权限/配置。恢复确认以指标回到正常且告警 resolved 为准。

## 9. 恢复流程（已由 P6-06 `tools/restore-drill.py` 在隔离 Linux 栈真实执行）

本节步骤是演练工具 `tools/restore-drill.py` 的 disaster/restore/reconcile 阶段所执行的工作骨架，产物为 `docs/evidence/P6/restore-drill.json`（17 checks：逐成员摘要、空库导入、SchemaMigrator validate、缺/错 key fail-closed、escrow 钥 reveal、对账冻结与不重跑、复服务）。

1. **隔离**：在独立实例/主机上进行（不触碰生产与旧服务）；停写并暂停 Runner（生产上按维护窗口规程）。
2. **校验**：`verify` 通过（不许跳过）；摘要不符即停止并调查。
3. **恢复 DB**：向**空库**导入——工具在导入前探测目标库，非空即拒绝；导入失败时如实记录并停止。
4. **恢复文件**：解入空状态根（非空目标目录被拒绝），成员级摘要逐一核验。
5. **提供密钥**：从 escrow 取回 `api.secrets.env`（含 master key 与游标键），按矩阵放置权限；**没有 master key 就没有秘密版本**——这一步失败即恢复失败，不尝试降级。
6. **验证**：Flyway 版本校验与 `ddl-auto=validate`（迁移账户 `SchemaMigrator` 入口）；抽样核验秘密版本可解密、制品摘要一致（`releases` 行 vs 文件）、日志可读；权限与属主按 §7 矩阵回位。
7. **对账后再放开**：进程/租约/实例对账完成后才恢复写入与 Runner；RPO/RTO 已由 P6-06 实测（RPO 标记恢复后 provably absent；RTO 读服务 27s/对账 33s/服务恢复 38s），目标值对照待 P6-07。

失败分支：任一步失败保持对应服务停机，回滚到"继续用备份、修因再试"，不以部分恢复的状态启动 API/Runner。

## 10. 缺口与后果（矩阵）

| 情况 | 后果 |
| --- | --- |
| 有备份、丢 master key | 秘密版本永久不可读；pin 这些版本的发布/回滚 fail closed；应用其余数据可恢复 |
| 有备份、丢游标键 | 日志读取 503 直到配回新键；日志文件与其余恢复不受影响 |
| 无备份、有密钥 | 无历史可恢复；只能从当前运行态重建（且当前态损坏时无可退路） |
| 备份缺被引用文件 | 对应的秘密版本/配置版本/release 不可用；回滚前置校验拒绝（`ARTIFACT_MISSING` 等）；备份集如实标记 failed |
| 备份与密钥同地保管 | 主机/介质单点故障即同时失去两者 = 上两行的叠加，属配置错误而非不可避免 |

## 11. 未覆盖（如实登记）

- **隔离 Linux 恢复演练已由 P6-06 执行**（`tools/restore-drill.py`，`E/P6/restore-drill.json`）：隔离栈完全毁灭→恢复→对账→复服务，17 checks 全过、RPO 标记 provably absent、RTO 实测（读服务 27s/对账 33s/服务恢复 38s）；本项（P6-05）此前的恢复侧仅覆盖拒绝路径与 files-only 提取。剩余未覆盖（证据 notCovered 原样）：生产主机本身、异地/离线备份副本、nginx TLS、MySQL binlog 时点恢复。
- 备份集静态加密未实现（依赖权限与介质管理）；异地/离线介质轮换与备份作业的 systemd timer 单元仍未落地（P6-06 演练未含，属运营侧补齐）。
- 并发写入瞬间的日志尾部/临时残留一致性（§2 边界）未在真实负载下演练。

## 12. 交叉引用

- 监控信号与告警处置：`docs/operations.md`（`apphub_backup_present/age_seconds`、`ApphubBackupMissing/Stale/Unknown`）。
- 生产账户/目录/权限矩阵与密钥轮换：`docs/deployment.md`。
- 密钥与回滚边界的发布侧语义：`docs/deployment.md` 发布/回滚章节与 §4 后果表。
- 工具与测试：`tools/apphub-backup.py`、`tools/test_apphub_backup.py`（21 项，含一致性点顺序、引用缺口与 invalid 形态、密钥扫描、整体/成员摘要篡改、恢复拒绝与零落盘、保留策略、默认 stamp 与目录/文件权限位）；隔离恢复演练：`tools/restore-drill.py`（十阶段可恢复执行）与 `tools/test_restore_drill.py`（29 项）。真实演练记录见 `docs/evidence/P6/backup-manifest-redacted.json` 与 `docs/evidence/P6/restore-drill.json`。
