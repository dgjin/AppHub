# 维护窗口操作清单（本机 macOS 就地替换）

本文件是**窗口操作清单**，不是执行记录：不预填任何审批结论，不改变任何门禁状态。计划的权威版本是 `docs/cutover.md`（受控修订版，sha256 `d14f0e04…`）；本文件只把该计划与既有演练证据展开成**可逐条执行的命令序列**，供维护窗口按序执行并留证。

- 目标环境：本机 macOS 就地替换（用户自有单机；旧 `127.0.0.1:3000` 与新栈同宿主，不经 Linux 生产主机）。P6-03 的 systemd/nginx/TLS 素材保留为未来生产化选项，本窗口不使用。
- 彩排基线（2026-09-17 受控修订后全量重生成，均已通过）：`E/P7/cutover-checklist.json`（checker `f4facee0…`）、`E/P7/trial-observation.json`、`E/P7/final-import-reconciliation-drill.json`、`E/P7/cutover-abort-and-recovery.json`（`c86ae96f…`）、`E/P7/single-writer-service-inventory-drill.json`、`E/P7/scope-consistency-review.json`。
- **边界（每一条都不得越线）**：不得双写（同一时间只允许一个系统接受写入）；未经明确批准不得停止旧服务、不得隔离旧写入口；不触碰共享 `127.0.0.1:3306`；不重启/不停服/不改配置旧 `127.0.0.1:3000`（导出工具也不允许）。五个角色的承担人已登记为「用户」（2026-09-17）；**批准与批准时间对全部角色保持「待定」**——未落位即不得执行对应动作。

## 0. 审批矩阵（每格须真实批准与时间后，才可执行对应段落）

| 动作 | 前置审批（cutover.md「负责人/审批」） | 本文件对应段落 |
|---|---|---|
| 进入维护窗口 | 业务负责人 + 运维负责人 | 第 2 节 A–E |
| 冻结旧写入 | 运维负责人（先确认可安全冻结，不得擅停用户服务） | 第 2 节 C |
| 切入口切换 | 切入口操作人 + 业务负责人 | 第 2 节 F |
| 旧服务停止/退役 | 运维负责人单独明确批准，与切换审批分离（P7-05） | 本窗口**不执行**（另案） |

## 1. 窗口前（G1 彩排与门禁收口）

### 1.1 G1 全流程彩排（本机目标环境；当前状态：待执行）

目的：在本机目标环境把第 2 节的全部命令真实走一遍（**不做切入口动作、不触碰旧 3000**），把以下「目标环境固定项」确定并记录，彩排通过后登记 G1 完成：

1. **目标库实例**：本机专用 MySQL 8.4 实例（形态与端口在彩排时固定并记录；沿用隔离边界——专用容器/端口，不碰共享 `3306`）。参考形态（P7-02 演练已实证）：colima 引擎 + `mysql:8.4` 专用容器 + 专用回环端口，凭据文件 0600。
2. **新栈运行方式**（本机 host 进程，P7-02/03/04/05 演练形态）：
   ```sh
   # API（127.0.0.1:8081；环境从专用 api.env 注入，不传引导口令）
   set -a; . <本机 api.env>; set +a
   "$JAVA_HOME/bin/java" -jar backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar
   # Runner（身份与注册行一致；不得继承 API/迁移账户）
   "$JAVA_HOME/bin/java" -jar backend/apphub-runner/target/apphub-runner-0.1.0-SNAPSHOT.jar
   # Web（新入口；同源代理 /api/v1 → 8081，API 侧不开放 CORS）
   APPHUB_API_PROXY_TARGET=http://127.0.0.1:8081 DISABLE_HMR=true \
     npm run dev -- --port <新入口端口> --strictPort --host 127.0.0.1
   ```
3. **本机入口形式**：新入口 = web 同源地址（浏览器只访问相对 `/api/v1`）；旧入口 = `127.0.0.1:3000` 原样不动。「切换」= 用户与自动化改为访问新入口。
4. **发布目录预检**：`deploy/bin/apphub-preflight.sh <RELEASE_DIR>`（检查 VERSION/SHA256SUMS/jar manifest/Java 21）。注意：脚本用 `sha256sum`，macOS 默认无此命令——彩排时确定等价做法（gnu coreutils 或 `shasum -a 256` 比对）并记录。
5. **彩排命令序列**（逐条执行并留输出）：构建（`./backend/mvnw -B -ntp -f backend/pom.xml -pl apphub-api,apphub-runner -am package -DskipTests` + `npm run build`）→ 迁移（`SchemaMigrator migrate`/`validate`，同 deployment.md 形式）→ 启动 API/Runner/Web → 冒烟 6 项（登录、项目列表、项目详情、任务提交、发布面板、`curl /actuator/health`）→ 备份 `create` + `verify` → 停止全部进程。
6. 彩排不产生任何旧服务交互；导出命令只做只读 GET（第 2 节 B）。
7. 若需先重演隔离演练：`python3 tools/trial-observation.py run`（30 分钟观察窗含在内，属演练、不是本窗口执行）。

### 1.2 门禁收口核对（执行前逐项确认，未满足即不排期 B1）

- G4：真实导入包做 dry-run（第 2 节 D 的预览命令），归属映射由 ADMIN 显式给出，逐项人工确认。
- G5：窗口前备份新鲜（≤ RPO 24h）+ `verify` 通过；escrow（master key）受控保管就位。
- G6：监控与告警送达（本机最小面：`/actuator/health` 轮询 + 结构化日志 + 备份年龄；完整生产接入 pending，如实登记）。
- G10：审批矩阵（第 0 节）逐格真实批准与时间登记。

## 2. 窗口执行（按审批门分段；每段留证）

### A. 进入维护窗口（批准后）

通知用户；确认 Runner 装载与心跳正常、无在飞任务（避免冻结期产生新写入）；记录窗口起止时间（UTC）。

### B. 旧存量「窗口内最后导出」

冻结前先跑一次基线导出（或沿用 P2-04 已执行导出），冻结后立即再跑一次作为最后快照：

```sh
node tools/legacy-export.ts --base-url http://127.0.0.1:3000 --out <导出目录>
```

产出 `legacy-export.json` 与 `legacy-export-manifest.json`（逐端点 SHA-256/字节/截断标记）。只发允许清单 GET；`manifest.gaps` 区域按「待人工确认」处理，不视为空。

### C. 冻结旧写入（批准后）

1. 与运维负责人确认冻结方式（**停止受理写入 ≠ 停止旧服务**）；记录冻结标记时间（UTC）。
2. 冻结后立即启动写入监测：旧系统不得再接受任何写入；发现双写迹象立即按 B5 处理。
3. 冻结后若旧系统仍产生新写入（绕过、脚本直写等）→ 进入 B5：冻结、对账、以新系统恢复/审核回迁，**不能简单切回 Express**。

### D. 只读对比（dry-run，不落库）

以 ADMIN 会话（CSRF 流程：先 `GET /api/v1/auth/csrf`）对真实包执行预览：

```
POST /api/v1/admin/imports/preview
{ "packageId": "<包名>", "sourceDigest": "<摘要>",
  "rootMappings": [{ "sourceRoot": "<旧来源根>", "rootId": <已登记新根> }] }
```

核对逐类计数与问题列表；归属映射不自动推断；未处置差异是阻断项（写入只读对账记录）。

### E. 差量导入与对账

1. 冻结后「最后导出」与初次导出做差量（按 `source_digest` 与逐条记录）。
2. 差量包导入（幂等；同摘要重跑返回原批次；失败用 `resumeAfter` 续跑）：

```
POST /api/v1/admin/imports
{ "packageId": "<包名>", "sourceDigest": "<摘要>",
  "rootMappings": [{ "sourceRoot": "<旧来源根>", "rootId": <已登记新根> }] }
```

3. 核对记录/差异、`legacy-unverified` 清单、不可恢复项与不能确认归属的条目；产出 `E/P7/final-import-reconciliation.json`（P7-03）。任一项未确认即不切入口。
4. 演练版已由 `E/P7/final-import-reconciliation-drill.json`（22/22）覆盖；真实窗口按同序列执行。

### F. 切入口（批准后，一次授权动作）

1. 前置：`deploy/bin/apphub-preflight.sh <RELEASE_DIR>` 通过、API 健康门通过、备份新鲜、观察窗职责人到位。
2. 由切入口操作人把用户/自动化访问切到新入口（第 1.1 节固定项 3）；**旧 `127.0.0.1:3000` 保持原样不动**。
3. 切换后立即执行冒烟清单（逐项留证）：登录、项目列表、项目详情、任务提交、发布面板、监控抓取（`curl http://127.0.0.1:8081/actuator/health`）。
4. 旧服务在窗口内意外中断（非我方操作）→ 不视为切换完成，按 B6 处理。

### G. 观察窗

观测项（来源 `docs/operations.md`）：HTTP 5xx 与延迟、队列深度与最老排队年龄、失租/冻结、Runner 心跳、DB 可达、磁盘压力、备份年龄、告警送达。建议先按演练节奏起步（30 分钟 / 每分钟 1 样本），最终时长与退出标准由审批确定（模板：连续一个完整业务周期无 P1、关键流程实测通过、告警无未解释噪声）。退出结论由观察窗负责人记录；未达标准即进入失败分支。

### H. 收尾

- 切入口后按 P7-05 方案做单写入者核验（进程归属/健康/活动目标/审计），产出生产版记录（方案已验证：`E/P7/single-writer-service-inventory-drill.json`）。
- 备份 `create` + `verify`；冻结期写入监测记录归档；本窗口全部输出纳入运维台账。
- **旧服务停止/退役不在本窗口**：单独批准后另行执行。

## 3. 失败分支速查（定义见 cutover.md「失败分支」）

| 分支 | 触发 | 立即动作 | 关键约束 |
|---|---|---|---|
| B1 | 任一前置门禁未满足 | 不进入窗口、零动作 | — |
| B2 | 冻结前失败 | 旧系统照常服务 | 新系统须零写入 |
| B3 | 冻结后、切入口前失败 | 经批准恢复旧写入，或确认新系统零写入后撤回 | 新系统不得残留写入 |
| B4 | 切入口后、新系统无新写入且故障 | 撤入口回旧系统（须批准） | 核对零写入/零副作用 |
| B5 | 切入口后已有新写入 | 冻结 → 对账 → 以新系统恢复/审核回迁 | 不得简单切回 Express |
| B6 | 旧服务意外中断（非我方操作） | 按运维流程处置；旧无鉴权入口隔离须另行批准 | 不擅自停/启用户服务 |

撤回/恢复判定的可复现依据：`E/P7/cutover-abort-and-recovery.json`（`references.reproduce`）。

## 4. 备份/恢复命令（窗口内就位）

```sh
python3 tools/apphub-backup.py create --backup-dir <目录> \
  --secrets-dir <秘密目录> --configs-dir <配置目录> --logs-dir <日志目录> \
  --db-user <最小权限账户>
python3 tools/apphub-backup.py verify --backup <目录>/apphub-backup-<stamp>
```

恢复流程按 `docs/backup-restore.md` §9（隔离/校验/空库导入/文件/密钥/验证/对账后才放开）；细节与 RPO/RTO 引用 `E/P6/restore-drill.json`。

## 5. 证据落点

| 段落 | 证据 |
|---|---|
| B 导出 | `E/P2/legacy-export/legacy-export-manifest.json`（窗口内最后导出另存） |
| C 冻结 | 窗口记录（冻结时刻 + 写入监测）；B5 判定引用 `E/P7/cutover-abort-and-recovery.json` |
| D/E 导入对账 | `E/P7/final-import-reconciliation.json`（真实版） |
| F 切入口 | 冒烟清单逐项输出；preflight 输出 |
| G 观察窗 | 观察记录（真实版 `E/P7/trial-observation.json` 同结构） |
| H 单写入核验 | 生产版单写入者记录（方案 `E/P7/single-writer-service-inventory-drill.json`） |

## 6. 边界与未覆盖（如实声明）

- 本清单不构成任何授权；不双写、不停旧服务、不隔离旧写入口、不触碰共享 3306。
- 生产监控完整接入、Linux 生产主机部署、旧服务退役均不在本窗口（分别属 G6/未来生产化/另案批准）。
- 真实导入的验收（人类结论）与上线授权须由负责人批准后登记；`humanApproval`/`externalAcceptance` 在本窗口前保持 `null`。
