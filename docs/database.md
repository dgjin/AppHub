# 数据库实现基线（MySQL 8.4）

本文件描述 `backend/apphub-core/src/main/resources/db/migration/` 中**已实现并已在隔离 MySQL 8.4 上迁移验证**的 schema。设计与约束意图见 [data-model.md](contracts/data-model.md)；本文件记录落地事实，不替代数据库测试。

## 迁移台账

| 版本 | 文件 | 内容 |
|---|---|---|
| V1 | `V1__identity_and_audit.sql` | `app_users`、`audit_events` 及 actor 外键 |
| V2 | `V2__jdbc_sessions.sql` | `SPRING_SESSION`、`SPRING_SESSION_ATTRIBUTES` |
| V3 | `V3__session_revocation.sql` | `app_users.session_version` 会话撤销列与非负约束 |
| V4 | `V4__project_execution_schema.sql` | 26 张业务表、复合外键、`audit_events.project_id` 外键、循环头后置 `ALTER` |
| V5 | `V5__immutable_version_guards.sql` | 14 个 `BEFORE UPDATE/DELETE` 触发器 |
| V6 | `V6__portal_custom_apps_and_interactions.sql` | 门户自定义应用、访问记录与点赞 3 张表 |

已应用迁移不得改写；`ddl-auto=validate`，不使用 `update`。迁移在隔离环境由**独立身份**执行（见下）。

## 通用约定

- 引擎 `InnoDB`，表默认 `utf8mb4` / `utf8mb4_0900_as_ci`。
- 路径、hash、状态、名称等以大小写敏感语义比较的列显式使用 `utf8mb4_0900_as_cs`；摘要列使用 `CHAR(64) ascii ascii_bin` 并加 `REGEXP_LIKE(..., '^[a-f0-9]{64}$', 'c')` 校验。
- 时间列 `DATETIME(6)`；Java 侧 `Instant`，连接时区 UTC。
- 主键 `BIGINT AUTO_INCREMENT`，对外 JSON 为十进制字符串。
- 布尔使用 `BIT(1)`；`AUTO_INCREMENT` 主键不加 `CHECK`（MySQL 不支持）。
- 所有外键显式命名并建立查询索引；历史关联一律 `ON DELETE RESTRICT`，不级联删除审计、任务、发布与版本证据。
- `JSON` 仅用于参数模板、任务输入快照、清理清单引用与导入摘要，不代替关系列；关系 ID 必须显式为列并受外键约束。

## 表清单（33 张）

身份与会话：`app_users`、`SPRING_SESSION`、`SPRING_SESSION_ATTRIBUTES`。

根与项目：`project_roots`、`projects`、`project_members`、`project_member_capabilities`。
- `project_roots.path_hash` 唯一；`projects` 以 `(root_id, path_hash)` 唯一并额外 `UNIQUE(id, root_id)` 供任务根归属引用。
- `project_member_capabilities` 主键 `(member_id, capability)`，取值限定六个能力，归属由 `member_id` 得出。

脚本、配置与秘密：`project_scripts`、`script_versions`、`project_configs`、`config_versions`、`project_secrets`、`secret_versions`、`config_version_secret_refs`。
- 三个"身份头 → 版本"族各自有 `UNIQUE(project_id, <identity>_id, version_no)`、`UNIQUE(project_id, id)` 与 `UNIQUE(project_id, <identity>_id, id)`，使"当前版本"只能指向同项目同身份；头的回填外键在 V4 末尾以 `ALTER` 添加以支持循环引用。
- 启用/可用的头必须有有效版本：`project_scripts` 要求 `enabled = b'0' OR current_version_id IS NOT NULL`；`project_configs`/`project_secrets` 以 `version` 与逻辑删除标记表达同一不变量。
- `config_version_secret_refs` 主键 `(project_id, config_version_id, field_key)`，以 `(project_id, secret_id, secret_version_id)` 绑定**确切**秘密版本，不引用"最新"头。

标签、收藏与门户：`tags`、`project_tags`、`user_favorites`、`portal_configs`。
- 收藏主键 `(user_id, project_id)`，强制归属用户；门户以 `project_id` 为主键，发布状态仅控制展示。

门户自定义应用与互动：`portal_custom_apps`、`portal_app_visits`、`portal_app_likes`。
- `portal_custom_apps` 以 `icon_type`（AUTO/URL/UPLOAD）驱动图标来源的**三态同位**约束（每态恰好一列有值）；`url` 以 `REGEXP_LIKE(..., '^https?://', 'c')` 限定；上传图标限白名单 MIME 且 `OCTET_LENGTH` ≤ 512 KiB。
- `portal_app_visits` 逐次追加访问记录，目标二选一（`project_id` 或 `custom_app_id`）；点赞 `portal_app_likes` 借组合唯一键中 NULL 不参与唯一性实现"每用户每目标至多一行"，取消点赞即删行。

执行与目标：`deployment_targets`、`runner_instances`、`execution_jobs`、`service_instances`。
- `deployment_targets` 以 `(project_id, environment)` 唯一，build/start 版本同项目外键，活动指针 `active_release_id` / `active_job_id` 单行管理。
- `execution_jobs` 用 `CHECK` 约束类型与引用组合：`SCAN` 时 `project_id` 为空、`root_id` 必填；其余类型 `project_id` 非空；`COMMAND`/`SERVICE` 必带同脚本身份版本；`DEPLOY`/`ROLLBACK` 必带 build/start/config；`CLEANUP` 必带计划且 `cleanup_plan_id` 唯一（单次消费）。
- `idempotency_scope` 由服务端生成，`CHECK` 强制等于 `CONCAT('root:', root_id)` 或 `CONCAT('project:', project_id)`，避免 NULL 唯一键绕过查重；唯一键为 `(requested_by, idempotency_scope, type, idempotency_key)`。
- 租约以 `lease_owner`/`lease_until` 成对出现且 `lease_generation >= 0`；`lease_owner` 引用 `runner_instances.identity_key`。
- `service_instances` 保留进程身份四元组（pid、启动时间、host boot id、进程组）成对约束，进程与健康状态独立。

发布与部署：`releases`、`deployments`。
- `releases` 以 `(target_id, version_label)` 唯一，并有 `UNIQUE(project_id, target_id, id)` 与 `UNIQUE(project_id, target_id, id, config_version_id)` 供"目标 + 确切配置"引用。
- `deployments` 的 job/target/service/release 引用同时校验同项目与同目标，`service_instance_id` 还必须与 `job_id` 属于同一实例；`job_id` 唯一；回滚以新行记录。

清理计划：`cleanup_plans`、`cleanup_plan_items`。
- `version` 为 64 位摘要令牌而非可编辑字段；`cleanup_plan_items` 主键 `(project_id, plan_id, item_no)`，测量失败允许 `error_code` 非空而身份/摘要/估算为空，成功项则三者必填。

存量导入：`legacy_imports`、`legacy_project_mappings`、`legacy_records`。
- `source_digest` 唯一保证批次幂等；`legacy_records.verified` 由 `CHECK (verified = b'0')` 恒为假。

审计：`audit_events`（`actor_id` 可空以记录匿名事件；`project_id` 在 V4 增加外键，历史项目不可删除）。

## 不可变性与触发器

V5 对 `script_versions`、`config_versions`、`secret_versions`、`config_version_secret_refs`、`cleanup_plans`、`cleanup_plan_items` 建立 `BEFORE UPDATE`/`BEFORE DELETE` 触发器，一律以 `SIGNAL SQLSTATE '45000'`（MySQL 1644）拒绝，**包括未改变值的 UPDATE**。`releases` 仅在 `OLD.verified = b'1'` 时拒绝 UPDATE/DELETE，允许未验证制品先登记摘要再转为已验证，之后冻结且不可降级回未验证。

变更语义为**追加新版本**，不就地改写。触发器是兜底，不替代生产账户授权收紧。

## 并发与一致性

- 可编辑聚合（`projects`、`project_scripts`、`project_configs`、`project_secrets`、`deployment_targets`、`service_instances`、`portal_configs`、`portal_custom_apps`）使用 `version` 乐观锁；头记录回填 `current_version_id` 用 `WHERE version = ?` 的 CAS。
- 多列 FK 立即生效，因此循环指针的操作顺序固定为：先插身份/目标，再在同一事务插版本/任务，最后 CAS 回填头；失败整体回滚。
- 目标活动指针由该目标行锁保护，不跨长构建持锁。

## 迁移身份与工具

`dev.apphub.core.SchemaMigrator` 是独立入口，只读取 `APPHUB_MIGRATION_DB_*`，仅支持 `migrate` 与 `validate`（无 `clean`/`repair`/`baseline`），拒绝 URL 中的凭据、fragment 与驱动参数，并以空日志器列表运行以免原始失败信息泄漏连接细节。API 与 Runner 不继承迁移凭据，`spring.flyway` 在应用运行账户下不承担 DDL。

## 验证状态

已在隔离 MySQL 8.4 上通过（`backend/apphub-core` Testcontainers 测试）：

- 空库 V1–V6 迁移、`validate`、重复 `migrate` 为 0；精确 33 表清单、引擎、排序规则、微秒精度与 14 个触发器。
- V3 → V6 升级保留既有用户、审计与会话字节，且迁移可重复。
- 三族身份/当前头归属、确切秘密版本引用、跨项目与同项目错身份引用拒绝。
- 任务类型与引用组合的正反例、根扫描幂等范围、租约约束、清理计划单次消费。
- 部署图跨项目、跨目标、release/config 与服务/job 不匹配拒绝。
- 不可变表的改值与不改值 UPDATE/DELETE 拒绝、已验证 release 冻结。
- 头创建与版本追加的事务回滚、陈旧 CAS 与并发 CAS 单赢家。
- `legacy_records.verified` 恒假、历史父表 `RESTRICT` 不级联。

尚未覆盖：生产环境账户最小权限与授权收紧（P6）、保留期回收流程、真实存量数据导入与对账（P2-04~P2-07）。
