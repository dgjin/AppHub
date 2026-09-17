# AppHub 系统功能架构图

本文以图集形式呈现 AppHub 的**功能架构**：从系统上下文、功能域地图、权限模型，到核心流程（任务执行、发布、回滚）与状态机。

**文档关系**：设计基线与不可逾越的边界以 `docs/architecture.md` 为准，接口以 `docs/contracts/` 为准，数据模型细节以 `docs/contracts/data-model.md` 为准。本文是它们的**可视化整理**，不新增或放宽任何约束。

---

## 1. 系统上下文与组件总览

```mermaid
flowchart LR
  U[使用者浏览器\nReact 19 + Vite] -->|同源 /api/v1| E[入口层\nnginx TLS / Vite dev 代理]
  E --> API[apphub-api :8081\nSpring Security + REST]
  API --> DB[(MySQL 8.4\n隔离实例)]
  API --> FS1[受控文件访问\n根目录 / 普通文件]
  FS1 --> DIRS[受控目录\nconfigs / secrets 保护区]
  API -. 脱敏+配额 .-> AI[AI 上游\nGemini / OpenAI 兼容]
  RUN[apphub-runner\n独立进程 · 低权限账户] --> DB
  RUN --> ART[制品 / 日志 / 构建工作区]
  RUN --> OS[受管进程\nLOCAL_PROCESS]
  MON[Prometheus + Alertmanager] -. 仅回环 .-> API

  style API fill:#1e3a8a,color:#fff
  style RUN fill:#78350f,color:#fff
  style DB fill:#14532d,color:#fff
```

组件职责与禁止事项：

| 组件 | 职责 | 禁止 |
|---|---|---|
| `apphub-api` | 鉴权、REST、校验、审计、受控文件/配置访问、提交任务、AI 代理 | 在 HTTP 请求线程启动 shell / 执行长构建 |
| `apphub-runner` | 独立进程：短事务领任务、执行、心跳、日志、探针、恢复对账 | 用户/授权管理、schema 迁移、挂 Docker socket |
| MySQL | 权限/项目/任务/发布/审计真源 | 存储秘密明文或主密钥 |
| 受控目录 | 日志、不可变制品、配置快照、加密秘密版本 | 被普通文件接口越界访问 |
| 入口层（nginx/Vite） | 同源 `/api/v1` 代理、TLS、静态资源 | 以入口访问控制替代 API 授权；代理旧 3000 服务 |

---

## 2. 功能域地图（界面 × API × 核心组件）

```mermaid
flowchart TB
  subgraph 使用者界面[浏览器界面]
    V1[应用门户\nPortalView]
    V2[应用管理\nProjectTable / ProjectCard / SystemResourceWidget]
    V3[项目详情\nProjectDetailModal 7 个标签]
    V4[部署管理\nDeploymentManagerView]
    V5[弹窗/抽屉\n扫描 / 清理 / AI / 终端控制台 / 门户配置 / 预览]
  end
  subgraph API面[apphub-api 资源族 /api/v1]
    A1[auth / admin/users\n身份与会话]
    A2[roots / projects / scans\n项目登记]
    A3[scripts / versions / jobs / logs / instances\n受控执行]
    A4[targets / deployments / rollbacks / health-checks\n发布与回滚]
    A5[files / config-versions / secrets\n配置与秘密]
    A6[cleanup-plans / cleanups\n清理计划]
    A7[ai/explanations · audit-events · actuator]
  end
  subgraph 核心域[apphub-core 领域组件]
    C1[身份/会话/审计\nAppUser · AuditService]
    C2[项目与根\nRootPathPolicy · ProjectPolicy]
    C3[执行契约\nJobLeaseService · HealthProbe · JobRecoveryService]
    C4[发布\nTargetLeaseService · ArtifactStore · ServiceSwitchover]
    C5[配置秘密\nConfigSnapshotStore · SecretStore]
    C6[清理\nCleanupPlan 冻结模型]
  end
  RUN[apphub-runner\nRunnerJobLoop · ProcessLauncher · ServiceLauncher]
  V1 --> A2
  V2 --> A2 & A3 & A6
  V3 --> A2 & A3 & A4 & A5 & A7
  V4 --> A4
  V5 --> A2 & A4 & A6 & A7
  A1 --> C1
  A2 --> C2
  A3 --> C3
  A4 --> C4
  A5 --> C5
  A6 --> C6
  C3 & C4 --> RUN
  style RUN fill:#78350f,color:#fff
```

功能域速查：

| 功能域 | 使用者入口 | 主要 API（相对 `/api/v1`） |
|---|---|---|
| 身份与会话 | 登录页 / 工具栏退出 | `auth/csrf` `auth/login` `auth/logout` `auth/me` `admin/users` |
| 项目登记 | 扫描弹窗（ADMIN） | `roots` `roots/{id}/scans` `projects` |
| 项目维护 | 应用管理 / 详情 | `projects/{id}` `members` `tags` `favorite` `portal` `archive` |
| 受控执行 | 项目卡片 / 终端控制台 / 详情 | `projects/{id}/scripts` `scripts/{id}/versions` `commands` `runs` `jobs` `jobs/{id}/logs` `instances` |
| 发布与回滚 | 部署管理 / 详情部署页 | `projects/{id}/targets` `deployments` `targets/{id}/rollbacks` `targets/{id}/health-checks` |
| 配置与秘密 | 详情配置文件页 | `files` `config-versions` `secrets`（`reveal` 为 ADMIN/能力面） |
| 清理 | 项目卡片清理 | `cleanup-plans` `cleanups` |
| AI | 工具栏 / 详情 | `ai/explanations` |
| 审计与观测 | 管理面 | `audit-events`（ADMIN）· `actuator/*`（回环白名单） |

---

## 3. 角色、能力与鉴权

```mermaid
flowchart LR
  subgraph 全局[全局角色]
    AD[ADMIN\n全局管理]
    US[USER\n普通账户]
  end
  subgraph 项目[项目角色（成员关系）]
    MA[MAINTAINER] --> OP[OPERATOR] --> VI[VIEWER]
  end
  subgraph 能力[敏感能力（仅 ADMIN 可授予）]
    K1[SECRET_USE]
    K2[SECRET_MANAGE]
    K3[SECRET_REVEAL]
    K4[DEPLOY_NONPROD]
    K5[DEPLOY_PROD]
    K6[CLEANUP]
  end
  MA --> K1
  MA --> K2 & K3 & K4 & K5 & K6
  OP --> K1
```

鉴权请求链（每个请求都重新校验）：

```mermaid
sequenceDiagram
  participant B as 浏览器
  participant F as TraceIdFilter
  participant S as Spring Security 过滤器链
  participant A as 控制器/服务（APPHUB 授权）
  participant D as 数据库（当前成员/能力）
  B->>F: 请求（Session Cookie；写请求携 CSRF）
  F->>S: 生成 traceId → 响应头
  S->>S: CSRF 校验 → 会话认证（本地账户）
  S->>A: 已认证请求
  A->>D: 读取当前 global_role / 成员 / 能力（不信任会话缓存）
  D-->>A: 实时授权数据
  A->>A: ProjectPolicy 校验动作（含环境相关 DEPLOY 能力）
  A-->>B: 200 / ProblemDetail（403 等，带 code+traceId）
```

要点：登录限速（10 次/60 秒/对端）；会话闲置 30 分钟、绝对 8 小时；禁用/降权/改密使 `session_version` 递增并立即使会话失效；**前端隐藏按钮不构成授权**。

---

## 4. 核心流程

### 4.1 受控任务执行（命令 / 服务启动 / 扫描）

```mermaid
sequenceDiagram
  participant U as 界面
  participant API as apphub-api
  participant J as execution_jobs
  participant R as apphub-runner
  participant P as 受管进程
  U->>API: POST .../commands（scriptId+参数；Idempotency-Key）
  API->>J: 短事务：实时授权 + 固定当前脚本版本 + 入队 QUEUED
  API-->>U: 202 {jobId, QUEUED}
  R->>J: SELECT … FOR UPDATE SKIP LOCKED 领取
  R->>J: 提交：更新租约（owner+generation+until）
  R->>P: 无 shell 启动：冻结 argv、环境清空后仅注入显式变量、输出流式落盘
  P-->>R: 退出码 / 输出
  R->>J: 按 owner+generation 守卫写回终态（旧代次拒写）
  U->>API: 轮询 GET /jobs/{id} 与游标读取 /logs
```

取消/超时：先终止子孙进程并**确认回收**才写终态；无法确认则冻结 `UNKNOWN`（不重跑）。失租：停止新副作用、启动对账恢复。

### 4.2 发布（构建 → 切换 → 真实健康）

```mermaid
sequenceDiagram
  participant U as 界面
  participant API as apphub-api
  participant DB as deployment_targets / execution_jobs
  participant R as apphub-runner
  participant FS as 制品目录
  participant P as 受管进程
  U->>API: POST deployments {targetId, versionLabel, configVersionId}（If-Match=target etag）
  API->>DB: 行锁检查 TARGET_BUSY；固定 build/start/config 版本；入队
  API-->>U: 202
  R->>DB: 领取任务 + 目标执行锁（TargetLeaseService）
  R->>R: 执行 build 脚本（冻结版本；不触碰旧实例）
  R->>FS: 制品：临时文件 → 摘要 → 同键检查 → 原子 move（同键拒绝）
  R->>DB: releases 一次写入 verified=1（触发器后不可改）
  R->>P: 停旧实例（身份核验：pid+启动时刻+boot id；TERM→宽限→KILL）
  R->>P: 启动新实例（release pin 的 start 版本）
  R->>P: 真实 HTTP 健康探针（重定向不跟随、超时报错码）
  R->>DB: 健康确认后 CAS active_release_id（目标行锁）
  R->>DB: deployment SUCCEEDED（含停机时长）
```

失败语义：构建失败不动旧实例；切换失败按 previous release 恢复并如实记 `FAILED`；健康不通过不得移动活动指针（指针 ≠ 健康）。

### 4.3 回滚（不重建）

```mermaid
sequenceDiagram
  participant U as 界面
  participant API as apphub-api
  participant DB as releases / deployments
  participant R as apphub-runner
  U->>API: POST targets/{id}/rollbacks {releaseId}（If-Match=target etag）
  API->>DB: release 必须属该目标且 verified；pin 的秘密版本必须仍可解密
  API-->>U: 202（失败在旧实例分毫未动之前：404/409/412）
  R->>R: verifyRetained：存在/非空/重新哈希（ARTIFACT_MISSING / DIGEST_MISMATCH）
  R->>R: 无构建步骤（release 行为唯一权威）
  R->>DB: 停旧 → 启旧版（release pin 的 start/config/秘密版本）→ 健康 → CAS 指针
```

回滚**不恢复**应用数据与数据库 schema；Flyway 只向前。

### 4.4 清理计划（冻结 + 单次确认）

```mermaid
flowchart LR
  A[选择允许的缓存目标\nnode_modules/.next/dist…] --> B[生成不可变计划\n清单+身份摘要+估算+到期]
  B --> C[确认：planId+version+幂等键]
  C --> D[任务入队（一个计划至多一个任务）]
  D --> E{Runner 执行面}
  E -->|当前未实现| F[冻结 UNKNOWN\nRUNNER_TYPE_UNSUPPORTED\n零删除]
```

---

## 5. 状态机

```mermaid
stateDiagram-v2
  state "任务 Job" as J {
    [*] --> QUEUED
    QUEUED --> RUNNING: Runner 领取（租约）
    RUNNING --> SUCCEEDED
    RUNNING --> FAILED
    RUNNING --> CANCELLED: 确认回收
    RUNNING --> TIMED_OUT: 确认回收
    RUNNING --> UNKNOWN: 失租/无法确认
    QUEUED --> UNKNOWN: 对账冻结
  }
  state "实例 Instance" as I {
    [*] --> STARTING
    STARTING --> RUNNING
    RUNNING --> STOPPING
    STOPPING --> STOPPED
    STARTING --> FAILED
    RUNNING --> UNKNOWN
  }
  state "发布 Deployment" as D {
    [*] --> QUEUED
    QUEUED --> BUILDING
    BUILDING --> STARTING
    STARTING --> VERIFYING
    VERIFYING --> SUCCEEDED
    BUILDING --> FAILED
    VERIFYING --> FAILED
  }
```

- 任务 `UNKNOWN` **不自动重试**；只有证明未执行或幂等才可有界重试（人工裁决，留审计）。
- 健康独立于实例状态：`UP / DOWN / UNKNOWN`，带观测时间与过期策略（未知不是健康）。

---

## 6. 数据模型域图

```mermaid
erDiagram
  app_users ||--o{ project_members : "成员"
  project_roots ||--o{ projects : "扫描来源"
  projects ||--o{ project_members : "项目成员"
  project_members ||--o{ project_member_capabilities : "能力"
  projects ||--o{ project_scripts : "登记脚本"
  project_scripts ||--o{ script_versions : "不可变版本"
  projects ||--o{ tags : "经 project_tags"
  projects ||--o{ portal_configs : "每项目唯一"
  projects ||--o{ project_configs : "项目配置"
  project_configs ||--o{ config_versions : "不可变快照"
  projects ||--o{ project_secrets : "项目秘密"
  project_secrets ||--o{ secret_versions : "加密版本"
  config_versions ||--o{ config_version_secret_refs : "钉住确切版本"
  projects ||--o{ deployment_targets : "每环境唯一"
  deployment_targets ||--o{ releases : "制品记录"
  deployment_targets ||--o{ deployments : "发布/回滚历史"
  projects ||--o{ execution_jobs : "任务"
  execution_jobs ||--o{ service_instances : "常驻实例"
  projects ||--o{ cleanup_plans : "冻结计划"
  cleanup_plans ||--o{ cleanup_plan_items : "清单项"
  app_users ||--o{ audit_events : "操作者"
```

域划分（30 表）：

| 域 | 表 |
|---|---|
| 身份与项目 | `app_users` `project_roots` `projects` `project_members` `project_member_capabilities` + Spring Session 表 |
| 项目内容 | `project_scripts` `script_versions` `tags` `project_tags` `user_favorites` `portal_configs` |
| 配置与秘密 | `project_configs` `config_versions` `project_secrets` `secret_versions` `config_version_secret_refs` |
| 执行与发布 | `deployment_targets` `execution_jobs` `runner_instances` `service_instances` `releases` `deployments` |
| 清理 | `cleanup_plans` `cleanup_plan_items` |
| 审计与迁移 | `audit_events` `legacy_imports` `legacy_project_mappings` `legacy_records` |

不可变表（触发器拒绝 UPDATE/DELETE，含未改值）：`script_versions`、`config_versions`、`secret_versions`、`config_version_secret_refs`、`cleanup_plans`、`cleanup_plan_items`、已验证的 `releases`。

---

## 7. 关键不变式（一页速记）

1. **真源分离**：MySQL = 权限/元数据/任务/发布/审计；受控目录 = 日志/制品/配置快照/加密秘密；运行进程 = 运行状态（DB 旧状态须经 Runner 对上）。
2. **权限实时**：每次请求、入队、领用与破坏性步骤前重读当前授权；撤权立即生效；不可自授予。
3. **无任意执行**：所有执行以"注册脚本/目标发布/回滚/计划确认"受控提交；参数只绑定完整 argv，不拼 shell。
4. **版本固定**：任务/发布/回滚固定确切的脚本、配置与秘密版本；不在执行时追随最新指针。
5. **不可变 + 只追加**：运行/发布历史、配置/秘密版本、清理计划不可改写；归档而非删除。
6. **未知即未知**：证据不足一律 `UNKNOWN`；不自动重试、不并发接管、不伪造健康。
7. **失败关闭**：新增配置、AI、指标白名单、路径校验均 fail-closed（未配置即拒绝）。
8. **短停切换**：先构建后切换；健康确认才移动活动指针；构建失败不影响旧实例。
