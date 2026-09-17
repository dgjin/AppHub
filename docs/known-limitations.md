# 已知限制与能力边界（P7-06）

本文件是**已知限制与能力边界的唯一汇总声明**，不是审批记录：以下每一条都是有意的边界或尚未实现的能力，任何读者不得把本文读成「没有限制」或能力可用的暗示。本文由 `tools/check-known-limitations.py` 静态校验，机器可读投影为 `E/P7/limitations-acknowledgement.json`；自动化结论**不等于人类审批或上线授权**，正式切换仍需 `docs/cutover.md` 的审批矩阵与另行明确授权。

整理时点：2026-09-16（覆盖至 P7-02 试运行观察完成）。权威从属：安全与隔离边界以 `docs/architecture.md`（ADR-03/05/06/08）为准；迁移不可恢复声明以 `docs/migration.md` 为准；回滚与密钥边界以 `docs/deployment.md`、`docs/backup-restore.md` 为准；切换回退边界以 `docs/cutover.md` 为准；界面级限制以 `docs/manual/user-guide.md` 第 14 节为准。本文不新立标准，只逐项登记边界、来源与复核关系。

## 限制清单

以下是全部已知限制的机器可读摘要；每个编号的详细边界见后续对应章节，来源与证据可在表中直接追溯。

| 编号 | 限制领域 | 事实边界 | 用户可观察行为 | 来源 |
|---|---|---|---|---|
| L1 | 受信同机非恶意沙箱 | 受信脚本、依赖安装和 compose 仍可执行代码；同机低权限进程不是恶意租户沙箱 | 不得宣称隔离不可信项目或抵御宿主 root；Docker socket 不能默认授予 Runner | `docs/architecture.md`、`docs/runner-recovery.md`、P6-05 |
| L2 | LOCAL_PROCESS/短停机 | 一期仅实现 LOCAL_PROCESS 制品发布；CONTAINER 调用明确拒绝；切换先停旧后起新 | 切换期目标应用短暂不可用（演练实测 0<停机<15s）；不承诺蓝绿零停机 | `docs/architecture.md`（ADR-05）、`E/P4/switchover-failure-drill.json`、`E/P4/environment-driver-tests.json` |
| L3 | 旧历史不可恢复 | 旧系统仅存在于内存的历史（未被读取过的活动与日志）不可恢复 | 缺失如实报告，不通过伪造补齐；导入记录恒为 legacy-unverified 档案 | `docs/migration.md`、`E/P2/data-loss-register.json` |
| L4 | legacy 不可回滚 | 切换后新系统已有写入时，不能简单切回 Express | 冻结写入 → 对账 → 以新系统恢复/审核回迁；不满足「零写入」不得撤销切入口 | `docs/cutover.md`（失败分支 B5）、`E/P7/cutover-checklist.json` |
| L5 | 制品不回滚业务 DB | 回滚只恢复制品与固定引用；不恢复应用数据，也不恢复数据库 schema | 回滚前由人确认旧版本兼容当前 schema 与数据；不提供 down migration | `docs/deployment.md`、`E/P4/immutable-rollback-tests.json`、P4-06 |
| L6 | 密钥缺失限制 | 主密钥丢失使已存秘密版本不可读；被 pin 的密钥版本缺失时发布/回滚 fail closed | 秘密明文永不回显/导出；主密钥须与数据库备份分离、受控保管 | `docs/backup-restore.md`、`E/P6/restore-drill.json`、`E/P6/backup-manifest-redacted.json` |

L1–L6 之外的两类声明：身份边界「OIDC 待企业 IdP」与「一期外能力」清单分别见后续专节。

## 受信同机非恶意沙箱

- 一期运行模型是**受信同机**：Runner 与 API 为本机上受控进程，执行对象是组织内受信项目与受信脚本；受信脚本、依赖安装和 compose 仍可执行代码。同机低权限进程不是恶意租户沙箱——**不得宣称隔离不可信项目或抵御宿主 root**；Docker socket 常接近宿主高权限，不能默认授予 Runner（`docs/architecture.md` 安全与隔离）。
- 纵深防御（生产以独立低权限 OS 用户运行、不继承管理员/API 密钥、不挂载 Docker socket、最小权限单元与目录矩阵）降低误操作与横向移动面，但不改变上述边界；生产 OS 最小权限的实机验证属 P6-03（当前 pending，见 `docs/cutover.md` 门禁 G1）。
- 推论：不要把不可信来源的脚本或项目登记进受控根，也不要把 Runner 主机当作多租户执行平台；权限目录不是恶意代码沙箱（ADR-06）。
- 安全面的自动化证据为 P6 安全复核（`E/P6/restore-drill.json` 的 fail-closed 语义、`E/P6/backup-manifest-redacted.json` 的密钥分离校验），它们不扩展上述边界。

## LOCAL_PROCESS/短停机

- 一期仅实现 LOCAL_PROCESS 制品发布；CONTAINER 只是扩展枚举，调用须明确拒绝（`docs/architecture.md`；P4-01）。
- 发布与回滚共用「先构建、后短停切换」：准备完成（制品校验、脚本/配置解析、目标锁）之后才获准停止旧受管实例并启动新版本；切换期目标应用**短暂不可用**——P4-05/P4-06 演练实测 0<停机<15s（`E/P4/switchover-failure-drill.json`、`E/P4/immutable-rollback-tests.json`）。
- 维护窗口与预算已登记（P6-07；`E/P6/nfr-budgets.json`）：维护窗口 ≤15 min、RPO ≤24h、RTO 实测服务恢复 38s；健康超时尝试恢复原制品/配置并记录结果，失败或身份不明冻结目标并告警，不能返回假 healthy。
- **不承诺蓝绿零停机**，也不做滚动升级、多主机替换与流量编排（ADR-05）；多 Runner 场景未验证。

## 旧历史不可恢复

- 旧系统仅存在于内存的历史（如未被读取过的活动与日志）**不可恢复**，**不通过伪造补齐**（`docs/migration.md`，P2-06）：旧 `/api/projects/activity` 在内存为空时会伪造并写入基线记录，原始值从未持久化，已丢失；未被读取过的日志随进程消失。
- 导入器把旧记录写入 `legacy_records` 且 `verified` 恒为 `false`，仅作档案：不能充当可回滚制品、健康状态或真实历史；legacy PID 一律要求重新核验（`PID_REQUIRES_VERIFICATION`；`E/P2/data-loss-register.json`）。
- 导出工具 `tools/legacy-export.ts` 只读：不写入、不重启旧服务；真实只读导出已于 2026-09-17 获准执行（P2-04，仅允许清单 2 个 GET）；真实导入仍需运维批准。

## legacy 不可回滚

- 切换后若新系统已有新写入，**不能简单切回 Express**：必须冻结写入 → 对账 → 以新系统恢复/审核回迁（`docs/cutover.md` 失败分支 B5；`E/P7/cutover-checklist.json`）。
- 不满足「新系统零写入/零副作用」即不得撤销切入口；不得双写，也不以裁剪或改写的旧数据制造一致性（ADR-08 拒绝双写与无损恢复承诺）。
- 回退判定、观察窗与 B1–B6 失败分支的职责划分见 `docs/cutover.md`「观察窗」「失败分支」节；相关演练（P7-04 撤回与恢复）需维护窗口与明确授权后才能执行。

## 制品不回滚业务 DB

- 回滚恢复的是**制品与固定引用**：确切 release 的字节（重新校验摘要）、它 pin 定的 build/start/config 版本与密钥版本（必须仍存在且可解密，绝不替换为最新值）；活动指针经真实健康门回到该 release（`docs/deployment.md` 回滚覆盖与不覆盖）。
- 回滚**不恢复应用数据，也不恢复数据库 schema**：Flyway 只向前执行、已应用迁移不改写，系统**不提供 down migration**；新版应用写入的数据与迁移改变的结构不会因回滚撤销。
- 执行回滚前必须由人确认旧版本仍兼容当前 schema 与数据（例如先扩后收的兼容迁移）；平台不替操作者做判断，也不承诺数据库随代码回退。制品缺失/篡改或密钥版本缺失时，回滚在旧实例分毫未动之前拒绝（`ARTIFACT_MISSING`/`ARTIFACT_DIGEST_MISMATCH`/`SECRET_VERSION_UNAVAILABLE`；P4-06 `E/P4/immutable-rollback-tests.json`）。

## 密钥缺失限制

- 主密钥（`APPHUB_SECRET_MASTER_KEY`）丢失使已存秘密版本不可读：pin 这些版本的发布/回滚 fail closed（`SECRET_VERSION_UNAVAILABLE`），绝不替换为最新值；换新密钥不能解密旧密文（`docs/backup-restore.md`）。
- 主密钥与备份介质**分离**，须与数据库备份一起受控保管（密码库/保险柜/另一信任域）；恢复时须另行提供 escrow 中的密钥文件，工具从不写入密钥——没有主密钥就没有秘密版本，恢复不得降级（P6-05 `E/P6/backup-manifest-redacted.json`、P6-06 `E/P6/restore-drill.json`）。
- 缺 key / 错 key 的语义已被 P6-06 演练验证为**明确拒绝而非静默降级**：秘密读取 503 `SECRET_STORE_UNAVAILABLE`、错 key 下回滚 409 `SECRET_VERSION_UNAVAILABLE` 且零回滚任务落库（`E/P6/restore-drill.json` checks `fail-closed-missing-master-key`/`fail-closed-wrong-master-key`）。
- 秘密明文永不回显/导出：界面与 API 只暴露引用与版本，审计与日志按设计脱敏。

## OIDC 待企业 IdP

- **OIDC 留作身份适配边界**；只有未来企业 IdP、账户映射及会话策略明确后才替换，**本期不宣称支持企业 SSO**（`docs/architecture.md` ADR-03）。
- 本期身份能力为本地账户 + 服务端 Session（Spring Session JDBC，idle 30 分钟/absolute 8 小时）+ CSRF + 项目角色与六项敏感能力（仅 ADMIN 授予）；不使用无鉴权或浏览器长效凭据。
- 企业 SSO 接入时的账户映射、会话策略与审计方案未定，本期不预置假设，也不提前落地 OIDC 代码路径。

## 一期外能力

范围外（不做，防能力冒领），与 `docs/cutover.md`「范围外」声明逐项一致；前端/文档/API 的表述一致性由 P7-07 复核（`E/P7/scope-consistency-review.json`）。

| 能力 | 一期状态 | 当前真实载体 | 边界说明 |
|---|---|---|---|
| 自动 git 推送部署 | 不做 | 发布由人工提交 DEPLOY 任务触发，Runner 执行已登记脚本 | 不监听代码仓库、不接 webhook、不自动触发发布 |
| 多租户 | 不做 | 单组织部署；隔离维度仅为项目与成员/能力 | 无租户实体与租户级配额；账户不跨组织复用 |
| 多主机 | 不做 | 单主机 LOCAL_PROCESS 发布、单 Runner 心跳注册 | 无调度、漂移收敛与滚动升级；多 Runner 场景未验证 |
| PTY | 不做 | 受控脚本执行 + 任务日志流（`GET /jobs/{id}/logs`） | 无交互式终端与自由 shell；界面如实说明而非伪造 |
| 蓝绿零停机 | 不做 | 先构建后短停切换 + 健康门 + 失败恢复原制品 | 接受切换期短暂停机（见「LOCAL_PROCESS/短停机」） |
| 容器制品发布 | 不做 | CONTAINER 仅为扩展枚举，调用明确拒绝（400）；compose 仅作为受控脚本保留 | 受控脚本须评估 daemon 权限，不构成容器制品发布/镜像回滚能力 |

- **compose 不作能力冒领**：Docker compose 可作为审批后的受控脚本保留，须评估 daemon 权限；它不是容器制品发布或镜像回滚能力，Docker socket 不能默认授予 Runner（ADR-06/ADR-08）。
- 范围外能力如需启用，须先改契约与本文、再实现与复核；不得以「受控脚本可行」推断能力已支持。

## 界面级限制索引与复核关系

- 界面级限制（无项目创建/删除入口、无交互式终端、停止实例未实现、清理执行未实现、发布仅本机进程、系统资源指标不可用、任务取消未接入界面、审计无界面入口、门户预览依赖应用、AI 需服务端配置）逐条见 `docs/manual/user-guide.md` 第 14 节；本文不重复细节，两者表述必须一致。
- 获准试运行（P7-02）已确认界面如实展示拒绝原因而非伪造成功（`E/P7/trial-observation.json`）；本文声明不构成对界面行为的豁免。
- 复核关系：本文单项由 `tools/check-known-limitations.py` 静态校验（10 章节、6 条限制 L1–L6、6 项范围外能力、必需声明片段与禁止冒领片段），机器可读投影为 `E/P7/limitations-acknowledgement.json`；P7-07 以其证据核对前端/文档/API 与本清单一致。
- 增删改纪律：限制清单必须先改本文、再同步实现与表述，并在 `docs/acceptance.md` 更新状态；历史阶段的证据不得用来给新代码背书。
