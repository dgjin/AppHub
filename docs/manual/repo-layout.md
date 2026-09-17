# AppHub 文件夹与文件说明书

本文逐目录、逐文件说明 AppHub 仓库的用途与归属：**哪些是活跃代码、哪些是权威文档、哪些是生成物、哪些是历史遗留（不要被误导）**。新人接手或排查问题时应先读本文，再读 `AGENTS.md` 与 `docs/handoff.md`。

**文档关系与边界**

- 本文描述的是**仓库快照**（P7-02 完成时点）。文件会随开发演进，如与仓库现状不一致，以仓库现状为准；权威文档清单见 `AGENTS.md`。
- **历史遗留物如实标注**：根目录仍有旧 AI Studio 样板文件（`README.md`、`server.ts`、`.env.example`、`metadata.json`、`bun.lock`、空 `assets/`），它们**不参与**新架构运行，不要以它们推断系统行为。
- 生成物（`dist/`、`**/target/`、`node_modules/`）与本地状态（`.local/`）不入库；证据文件（`docs/evidence/`）只允许追加，不允许手改。

---

## 1. 顶层总览

```
apphub/
├── backend/         Java 21 后端（Maven 三模块：core / api / runner）
├── src/             前端应用（React 19 + Vite，含契约测试）
├── docs/            工程文档（权威）+ 契约 + 阶段证据 + 本手册集
├── deploy/          生产部署素材（systemd / nginx / env 模板 / SQL / 监控）
├── tools/           验证、演练、证据采集与 CI 辅助脚本（Python/TS）
├── e2e/             Playwright 冒烟测试（CI 门禁）
├── e2e-trial/       Playwright 试运行演练（P7-02，本地驱动）
├── .github/         CI 工作流（五 job，含聚合门禁）
├── .local/          本地运行状态与凭据（gitignore，勿提交）
├── .tools/          本地工具链（Java 21 JDK、contract-venv、监控工具）
├── .mvn/            Maven Wrapper 配置
├── assets/          空目录（旧样板遗留）
├── dist/            前端构建产物（生成物）
├── node_modules/    前端依赖（生成物）
└──（根配置文件见 §2）
```

一句话职责：**`src/` 是界面，`backend/apphub-api` 是服务面，`backend/apphub-core` 是领域规则，`backend/apphub-runner` 是执行进程，`docs/` 是权威与证据，`tools/` 是验证手段。**

---

## 2. 根目录文件

| 文件 | 用途 | 备注 |
|---|---|---|
| `AGENTS.md` | 项目工作约定（任何 agent/新人必读）：权威来源、不可逾越边界、证据纪律、复现命令、模块边界、编码约定、已知陷阱 | **活跃**；行为规范以它为准 |
| `package.json` | 前端工具链：scripts（`dev` `build` `preview` `clean` `lint` `test` `test:watch` `test:evidence` `e2e`）与依赖（React 19、Vite 6、Tailwind 4、lucide-react、motion、recharts、vitest、Playwright 1.60） | `express`、`@google/genai` 为旧栈残留依赖，新链路不使用 |
| `package-lock.json` | npm 锁文件（**前端依赖的权威锁定**） | 用 `npm ci` 安装 |
| `bun.lock` | 旧样板遗留的 bun 锁文件 | **历史遗留**，当前工具链不用 |
| `vite.config.ts` | Vite 配置：React + Tailwind 插件；`/api/v1` 同源代理到 `http://127.0.0.1:8081`（可用 `APPHUB_API_PROXY_TARGET` 覆盖，供 CI/演练栈指向自己的 API 端口）；`DISABLE_HMR` 控制 HMR 与文件监听 | 代理 `changeOrigin: false`，不开放 CORS |
| `vitest.config.ts` | 前端测试配置：包含 `src/**/*.test.{ts,tsx}`，默认 node 环境（渲染类文件用 `@vitest-environment` 行内声明 jsdom），`restoreMocks: true` | CI 以精确计数校验 |
| `tsconfig.json` | TypeScript 配置（`tsc --noEmit` 即 `npm run lint`） | |
| `playwright.config.ts` | CI 冒烟 E2E：`testDir ./e2e`，**retries 0**（抖动即发现，不掩盖）；JUnit 落 `.local/ci-e2e/`；baseURL 由 `APPHUB_E2E_BASE_URL` 注入 | 与 trial 配置刻意分离 |
| `playwright.trial.config.ts` | 试运行演练 E2E：`testDir ./e2e-trial`，状态目录 `.local/p702-trial`，默认 baseURL `127.0.0.1:5181`；由 `tools/trial-observation.py` 驱动 | 同样 retries 0 |
| `index.html` | Vite 入口 HTML（挂载 `#root`，引入 `src/main.tsx`） | |
| `server.ts` | **旧 Express 单体遗留源码**（1431 行，AI Studio 时代产物） | 不编译、不运行、不修改；历史参考；旧服务 `127.0.0.1:3000` 严禁触碰 |
| `metadata.json` | AI Studio 平台元数据（名称与描述仍可参考；`majorCapabilities` 为旧平台字段） | **历史遗留** |
| `.env.example` | AI Studio 样板的 `GEMINI_API_KEY` / `APP_URL` 占位 | **历史遗留**；后端环境变量见 `.local/api.env` 与 `deploy/env/*.template` |
| `.gitignore` | 忽略 `node_modules/` `dist/` `.env*`（白名单 `.env.example`）`.local/` `.tools/` `**/target/` `test-results/` `playwright-report/` 等 | |

> **溯源提示**：判断"新架构行为"时，只看 `src/`、`backend/`、`deploy/`、`docs/`、`tools/`；根目录的 `server.ts` / `README.md` / `.env.example` / `metadata.json` / `bun.lock` 均不代表当前系统。

---

## 3. `src/` —— 前端应用

### 3.1 入口与全局

| 文件 | 说明 |
|---|---|
| `src/main.tsx` | React 挂载入口 |
| `src/App.tsx` | **总装件**：会话门（加载 → `LoginView` → 三主视图）、15 秒轮询与 `createLatestGuard` 防过期响应、各模态/抽屉接线、`handleStopProcess`（停止未实现时如实提示） |
| `src/types.ts` | 共享视图类型 |
| `src/utils.ts` | 通用工具函数 |
| `src/index.css` | 全局样式（Tailwind 4 入口） |

### 3.2 `src/api/` —— 契约访问层（只允许访问新后端）

| 文件 | 说明 |
|---|---|
| `client.ts` | HTTP 客户端：同源 `/api/v1`、CSRF 令牌获取与自动携带、ProblemDetail 错误解析、一次自动换令牌重试 |
| `session.ts` | 会话状态：`auth/me` 探测、登录、登出、失效跳转 |
| `endpoints.ts` | **端点封装白名单**：仅包含后端已实现的端点（注释明示 "Only endpoints that exist in the backend today"）；未实现的接口（停止实例、任务取消、system/info 等）刻意不封装 |
| `types.ts` | 服务端 DTO 类型（十进制字符串 ID、UTC 时间字符串） |
| `adapters.ts` | DTO → 视图模型适配 |
| `configDraft.ts` | 结构化配置草稿：keep/set/delete 语义、掩码（`••••••`）永不被回写为值、秘密引用钉版本 |
| `draftGuard.ts` | 轮询期间的草稿保护守卫（服务端值到达时不清除用户未保存修改） |
| `scriptRun.ts` | 脚本运行提交辅助（解析当前版本 → 提交受控任务） |
| `client.test.ts` `endpoints.test.ts` `session.test.ts` | 契约测试（进入 `npm run test:evidence` 证据套件） |
| `legacy-api-guard.test.ts` | **防回归守卫**：断言前端代码不调用旧 API 路径（旧栈残留检测） |
| `configDraft.test.ts` `draftGuard.test.ts` | 草稿语义与保护逻辑测试 |

### 3.3 `src/components/` —— 视图与组件

| 文件 | 说明 |
|---|---|
| `LoginView.tsx` | 登录页 |
| `Navbar.tsx` | 顶部工具栏：三视图导航、退出、刷新、扫描（ADMIN）、网格/表格切换、「终端」、「AI 助手」 |
| `PortalView.tsx` | **应用门户**主视图：统计、欢迎引导、访问记录、分类筛选、搜索、收藏、拖拽排序 |
| `PortalWelcomeGuide.tsx` | 门户新手引导卡（一键收藏热门推荐） |
| `PortalConfigModal.tsx` | 门户配置弹窗（标题/描述/分类/外链/徽标/发布开关，版本前置校验） |
| `AccessHistoryPanel.tsx` | 访问记录面板（本浏览器 localStorage 累计，可清除） |
| `StatsOverview.tsx` | 门户顶部统计卡（已收录应用 / 服务在线 / 我的收藏） |
| `ProjectTable.tsx` | 应用管理表格视图 |
| `ProjectCard.tsx` | 应用管理网格卡片 |
| `ProjectDetailModal.tsx` | **项目详情弹窗（7 标签）**：概览与文档 / 脚本与运行器 / 配置文件 (.env / package.json) / 任务日志 / 终端说明 / 部署与发布 / 成员与权限；含 `CONFIG_FILES`、`RELEASE_ID_PATTERN`、`VERSION_LABEL_PATTERN`、`CAPABILITY_LABELS`、`CAPABILITIES_BY_ROLE` 等常量 |
| `SystemResourceWidget.tsx` | 宿主资源部件（后端 `system/info` 未实现，当前不可用并如实提示） |
| `DeploymentManagerView.tsx` | **部署管理**主视图：发布提交、健康检查、回滚、发布历史 |
| `ConfigVersionEditor.tsx` | 配置文件编辑器（普通文件 + `.env` 结构化编辑器：掩码、钉版本、keep/set/delete） |
| `JobStatusPanel.tsx` | 任务状态面板（阶段、退出码、错误码、traceId） |
| `TerminalDrawer.tsx` | **受控任务控制台**（非交互式 shell）：脚本选择、参数提交、日志游标读取 |
| `CleanCacheModal.tsx` | 清理缓存弹窗（两步确认；"本阶段不会删除任何文件"如实警告） |
| `ScanRootsModal.tsx` | 根目录扫描弹窗（注册/触发扫描/403 忠实面板） |
| `AppWebPreviewModal.tsx` | 应用 Web 预览（未运行/未配置地址如实提示） |
| `AiAssistantModal.tsx` | AI 助手面板（脱敏、配额、失败关闭） |
| `ai-assistant.test.tsx` `ai-no-execution.test.tsx` | AI 面板渲染与"无执行面"守卫测试 |
| `draft-protection.test.tsx` `draft-protection-wiring.test.ts` | 草稿保护行为与接线测试 |
| `overlay-layers.test.ts` | 弹窗层级测试（toast 不被模态遮挡等） |
| `task-log-wiring.test.ts` | 任务日志接线测试 |

> 组件测试与 `src/api/` 测试共同组成 CI `frontend` job 的 12 个 suite / 137 个用例（精确计数）。

---

## 4. `backend/` —— Java 后端（Maven 三模块）

### 4.1 顶层

| 文件 | 说明 |
|---|---|
| `backend/pom.xml` | 聚合 POM：Java 21、Spring Boot 4.0.8、三模块（`apphub-core` → `apphub-api` / `apphub-runner`）、Surefire 报告配置 |
| `backend/mvnw` / `mvnw.cmd` / `.mvn/wrapper/maven-wrapper.properties` | Maven Wrapper（3.9.12）；所有构建统一用 `./backend/mvnw` |
| `backend/**/target/` | 构建产物与 surefire 报告（**生成物**，不入库；报告是证据采集的输入） |

### 4.2 `apphub-core` —— 领域层（不写 Web 层）

领域模型、迁移入口、策略与可复用原语（租约、恢复、日志、秘密存储、快照存储）。

| 包 | 关键类与职责 |
|---|---|
| （根）`SchemaMigrator.java` | Flyway `migrate` / `validate` 的编程入口，数据库迁移的唯一执行者 |
| `audit/` | `AuditEvent`、`AuditRepository`、`AuditService`：审计事件的写入与读取原语 |
| `authorization/` | `Capability`（六个敏感能力）、`ProjectAction`、`ProjectRole`、`ProjectAccess`、`ProjectPolicy`（动作判定规则）、`ProjectAuthorizationService`（按请求实时读取成员与能力） |
| `cleanup/` | `CleanupPlan`、`CleanupPlanItem` + 两个 Repository：不可变清理计划模型 |
| `config/` | `ConfigSnapshotStore`（不可变配置快照）、`ConfigVersion`、`ConfigVersionSecretRef`（配置对秘密版本的钉定）、`ProjectConfig`、`ProjectSecret`、`SecretVersion` 及各 Repository |
| `error/` | `DomainException`：领域异常基类（由 API 层映射为 ProblemDetail） |
| `execution/` | `DeploymentTarget`、`Environment`、`ExecutionDriver`、`ExecutionJob`、`HealthProbe`、`JobLeaseService`（SKIP LOCKED 租约 + generation 写回守卫）、`JobLogStore`、`JobRecoveryService`（恢复对账）、`ManagedProcessStopper` / `ManagedProcessVerifier`（进程身份核验）、`RunnerInstance`、`ServiceInstance` 及 Repository |
| `file/` | `ControlledFilePolicy`：受控文件可访问边界策略 |
| `identity/` | `AppUser`、`UserRepository`：本地账户模型 |
| `legacy/` | `LegacyImport`、`LegacyProjectMapping`、`LegacyRecord` 及 Repository：旧数据迁移模型 |
| `project/` | `Project`、`ProjectMember`、`ProjectMemberCapability`、`ProjectRoot`、`PortalConfig`、`Tag`/`ProjectTag`、`UserFavorite` 及 Repository；`RootPathPolicy`（根目录白名单判定） |
| `release/` | `ArtifactStore`（临时文件 → 哈希摘要 → 原子 move）、`Release`（一次写 `verified=1` 后不可变）、`Deployment`、`TargetLeaseService`（目标执行锁） |
| `script/` | `ProjectScript`、`ScriptVersion` 及 Repository：脚本与不可变版本 |
| `secret/` | `SecretStore`：加密秘密版本的存储原语 |
| `resources/db/migration/` | Flyway 迁移 V1–V6（见 4.5） |

### 4.3 `apphub-api` —— Web 层（Spring MVC + Security）

| 包 | 关键类与职责 |
|---|---|
| （根）`AppHubApiApplication.java` | 启动类（`@ConfigurationPropertiesScan`） |
| `ai/` | `AiController`、`AiExplanationService`、`AiQuotaLimiter`（配额）、`AiUpstreamClient`（Gemini/OpenAI 兼容上游）、`AiProperties`、`AiConfiguration`、`ExplanationRequest` |
| `audit/` | `AuditController`、`AuditQueryService`：`audit-events` 只读查询（ADMIN） |
| `cleanup/` | `CleanupPlanController`、`CleanupPlanService`、`CleanupProperties` |
| `config/` | `BootstrapAdmin`（首次空库引导管理员）、`SecurityConfiguration`（过滤器链）、`SessionConfiguration`（JDBC 会话）、`ConfigVersionService`/`ConfigVersionsController`、`ConfigSnapshotConfiguration`、`MetricsScrapePeers`（actuator 回环白名单）、`ConfigProperties` |
| `execution/` | `JobSubmissionController`/`Service`、`JobsController`、`JobQueryService`、`JobLogsController`/`Service`、`InstancesController`/`InstanceQueryService`、`HealthCheckController`/`Service` 及各 `*Properties`（含日志游标签名配置） |
| `file/` | `ControlledFileService`、`ProjectFilesController`（受控文件读写） |
| `identity/` | `AuthController`（csrf/login/logout/me）、`AdminUsersController`、`UserManagementService`、`AdminUser`、`CreateUserRequest`、`UpdateUserRequest`、`UserSummary` |
| `legacy/` | `LegacyImportsController`、`LegacyImportService`、`LegacyPackageStore`、`ImportProperties` |
| `operations/` | `OperationsSnapshotService`（宿主观测快照）、`OperationsConfiguration`、`OperationsProperties` |
| `project/` | 最大家族的资源面：`ProjectsController`、`RootsController`/`RootService`、`ScanService`、`ScriptsController`/`ScriptService`、`MembersController`/`MemberService`、`PortalController`、`TargetsController`/`TargetService`、`DeploymentsController`/`DeploymentService`、`RollbacksController`/`RollbackService` + 四个请求策略（`DeployRequestPolicy`、`RollbackRequestPolicy`、`TargetSettingsPolicy`、`ScriptDefinitionPolicy`）+ 查询服务与 `RootProperties` |
| `secret/` | `SecretsController`、`SecretService`、`SecretConfiguration`、`SecretProperties`（含 `reveal` 能力面） |
| `security/` | `ActiveUserFilter`（每请求复核账户状态与角色）、`LocalAuthenticationProvider`、`LoginRateLimitFilter`/`LoginRateLimiter`（10 次/60 秒/对端）、`PasswordPolicy`（16–72 UTF-8 字节）、`ActorService`、`AppPrincipal` |
| `web/` | `ApiExceptionHandler`（统一 ProblemDetail）、`ApiErrorController`、`Problems`（构造器）、`TraceIdFilter`（traceId 注入） |
| `resources/application.yml` | API 配置（端口 127.0.0.1:8081、JDBC、会话、日志游标键等） |
| `src/test/.../dev/apphub/apitest/` | **共享测试助手**：`HttpBrowser`（会话/CSRF 感知的 HTTP 浏览器）、`FailureProbeConfiguration`（故障探针） |
| `src/test/.../api/**` | 各域 `*HttpIntegrationTest` 真库集成测试（23 个，覆盖安全 / AI / 清理 / 配置 / 执行 / 文件 / 迁移 / 项目 / 发布 / 秘密）+ 域内 MySql 直测与单元测试（如 `BootstrapStartupIntegrationTest`、`SecurityPolicyTest`） |

### 4.4 `apphub-runner` —— 执行进程

只装配裸 JDBC + core 原语；**不创建仓储、Web 或账户管理 Bean**；Flyway 关闭、`ddl-auto=validate`。

| 位置 | 关键类与职责 |
|---|---|
| （根） | `AppHubRunnerApplication`、`RunnerConfiguration`（装配）、`RunnerStartup`（启动对账）、`RunnerHeartbeat`（心跳）、`RunnerProperties` |
| `execution/` | `RunnerJobLoop`（任务主循环：领取 → 执行 → 写回）、`JobExecutionPlan`（冻结计划解析）、`ProcessLauncher` / `ProcessRunner`（无 shell 启动与输出流式落盘）、`ServiceLauncher`（服务启动）、`ServiceSwitchover`（停旧启新切换）、`InstanceObservations`（实例观测上报） |
| `resources/application.yml` | Runner 配置（Flyway 关闭、ddl-auto=validate、轮询与租约参数） |
| `src/test/` | `RunnerFoundationTest`、`RunnerDriveLoopMySqlTest`（闭环驱动）+ `execution/` 8 个测试（构建、健康、计划、进程、回滚、授权复核、循环、切换）与 `TestHealthServer`（真实健康服务夹具） |

### 4.5 Flyway 迁移（`apphub-core/src/main/resources/db/migration/`）

| 版本 | 内容 |
|---|---|
| `V1__identity_and_audit.sql` | 身份、审计基础表 |
| `V2__jdbc_sessions.sql` | Spring Session JDBC 表 |
| `V3__session_revocation.sql` | 会话撤销（`session_version`） |
| `V4__project_execution_schema.sql` | 项目、配置、秘密、执行、发布全量表 |
| `V5__immutable_version_guards.sql` | 不可变版本守卫触发器（拒绝 UPDATE/DELETE） |
| `V6__portal_custom_apps_and_interactions.sql` | 门户自定义应用、访问记录与点赞表 |

> **纪律**：已应用的迁移**不可改写**（校验和会失败）；任何 schema 变更新增 `V7__…` 并走 `SchemaMigrator`。schema 现状权威见 `docs/database.md` 与 `docs/contracts/data-model.md`。

---

## 5. `docs/` —— 工程文档、契约与证据

### 5.1 根级文档（权威）

| 文件 | 定位 |
|---|---|
| `acceptance.md` | **门禁唯一权威**：所有验收条目的口径与当前证据状态 |
| `architecture.md` | P0 冻结架构基线（含组件图与不可逾越边界） |
| `database.md` | 数据库设计说明（现状权威） |
| `deployment.md` | 开发部署与验证（部署的工程权威） |
| `migration.md` | 旧系统迁移方案与记录 |
| `backup-restore.md` | 备份与恢复预案（P6/P7） |
| `cutover.md` | 正式切换手册（需用户明确授权才可执行） |
| `known-limitations.md` | 已知限制与能力边界唯一声明（P7-06；六类限制 + OIDC 待企业 IdP + 一期外能力，由 `tools/check-known-limitations.py` 静态校验） |
| `operations.md` | 日常运维与观测 |
| `runner-recovery.md` | Runner 失租/崩溃恢复语义 |
| `handoff.md` | **当前状态与下一步**（每次演练/阶段完成后更新；接手第一入口） |

### 5.2 `docs/contracts/` —— 冻结契约

| 文件 | 定位 |
|---|---|
| `openapi.yaml` | 机器可读契约（Redocly lint + 结构检查纳入 CI） |
| `http-api.md` | 端点清单、权限表、状态与幂等规则 |
| `data-model.md` | 数据模型（表、约束、不可变表清单） |

> 改契约的流程：**先改契约文件，再对齐实现**；`tools/test_api_contract.py` 与 `tools/verify-api-contract.py` 校验一致性。

### 5.3 `docs/evidence/` —— 阶段证据

- 组织：`P0/` … `P7/` 按阶段分目录，`index.json` 为证据索引。
- 每份分项证据由 `tools/collect-test-evidence.py` 生成（XML/JSON 双份，内嵌原始文件 SHA-256）；**不允许手改**，修复实现后重新采集。
- `P5/shots/` 存 UI 走查截图（p503/p504/p505/p507 等系列，对应各轮验收）。
- 收录纪律：部分完成必须登记为部分；历史阶段证据不得背书新代码；`passed-automated` ≠ 人类审批或上线授权。

### 5.4 `docs/manual/` —— 本手册集（本次交付）

| 文件 | 内容 |
|---|---|
| `user-guide.md` | 用户操作手册（界面逐功能说明、错误语义、已知限制） |
| `deployment-guide.md` | 部署手册（本地/演练/生产三环境、验证命令、故障速查） |
| `functional-architecture.md` | 系统功能架构图（上下文、功能域、流程与状态机、数据模型） |
| `repo-layout.md` | 本文：文件夹与文件说明书 |

---

## 6. `deploy/` —— 生产部署素材（20 文件）

| 文件 | 说明 |
|---|---|
| `README.md` | 素材总说明与使用顺序 |
| `bin/apphub-lib.sh` | 脚本公共库（日志、失败关闭辅助） |
| `bin/apphub-preflight.sh` | 发布前校验：SHA256SUMS 逐条重算、VERSION、Java 21、迁移入口 |
| `bin/apphub-provision-db.sh` | 数据库供给：建库 + 三账户 + 授权模板（**空库需两阶段**，见部署手册 4.2） |
| `bin/apphub-install.sh` | 安装：账户/目录/发布冻结/`current` 指向/单元落位；不写秘密、不启动服务 |
| `bin/apphub-upgrade.sh` | 升级 6 步失败关闭 |
| `env/api.env.template` | API 非秘密环境（占位符 `__REPLACE…__`） |
| `env/api.secrets.env.template` / `env/migrate.secrets.env.template` / `env/runner.secrets.env.template` | 各组件秘密文件模板（0600） |
| `env/runner.env.template` | Runner 非秘密环境 |
| `systemd/apphub-api.service` / `apphub-runner.service` | 加固 systemd 单元（最小权限、`ReadWritePaths` 与目录矩阵一致） |
| `nginx/apphub.conf` | TLS 同源入口（`/api/v1` → 127.0.0.1:8081） |
| `sql/grants.sql.template` | 三账户按表授权（随写路径演进必须同步模板） |
| `sql/runner-registration.sql.template` | Runner 注册引导 |
| `monitoring/prometheus.yml` | 抓取配置（仅回环 `/actuator`） |
| `monitoring/apphub-alerts.yml` | 告警规则 |
| `monitoring/alertmanager.yml` | 告警路由 |
| `monitoring/tests/apphub-thresholds.test.yml` | promtool 规则测试（阈值不可静默放宽） |

> 状态如实声明：素材已通过静态校验（`tools/check-deploy-config.py`、`tools/check-monitoring-config.py`），**Linux 实机安装/升级演练已在隔离 guest 完成**（P6-03，一次 run 全绿 20/20，见 `docs/evidence/P6/linux-install-upgrade-drill.json`）；生产主机执行仍待运维。

---

## 7. `tools/` —— 验证、演练与证据工具

全部工具均为"可复现验证手段"：检查器都配负例测试（`test_*.py`），防止把通过结论造假。

| 分类 | 文件 | 说明 |
|---|---|---|
| 本地开发 | `dev-db.py` | 隔离开发数据库（`apphub-dev-mysql` @ 33306，独立卷；拒绝误重置） |
| 本地开发 | `pull-image.py` | 经宿主代理拉取镜像（记录实际 image ID） |
| 本地开发 | `trial-observation.py` | P7-02 演练栈驱动：`up` / `drill` / `observe` / `evidence` / `run` |
| 证据采集 | `collect-test-evidence.py` | 分项证据采集（按 suite 精确筛选；计数不符或缺 suite 时拒绝生成通过结论） |
| 证据采集 | `collect-foundation-evidence.py` | P1 基础证据采集（隔离 Docker env） |
| 证据采集 | `delivery-manifest.py` | 交付清单生成 |
| 检查器 | `check-openapi.py` | OpenAPI 结构检查 |
| 检查器 | `check-deploy-config.py` | 部署素材静态校验（含 runner 源码 SQL 表引用交叉校验） |
| 检查器 | `check-monitoring-config.py` | 监控配置校验（promtool/amtool） |
| 检查器 | `check-cutover-plan.py` | 切换手册完整性检查 |
| 检查器 | `verify-api-contract.py` | 契约与实现的交叉验证 |
| 检查器 | `verify-ci-gates.py` | CI 计数门禁（`backend`/`frontend`/`e2e`/`needs`/`workflow` 五种模式） |
| 检查器 | `verify-linux-packages.py` | Linux 包清单验证 |
| 检查器 | `security-scan.py` | 依赖/秘密泄露扫描 |
| 演练 | `apphub-backup.py` | 备份演练（密钥分离 escrow） |
| 演练 | `restore-drill.py` / `rebuild-drill.py` | 恢复/重建演练 |
| 演练 | `load-drill.py` | 负载演练 |
| 演练 | `monitor-alert-drill.py` | 告警链路演练 |
| CI/冒烟 | `ci-e2e-stack.py` | CI 与本地镜像模式栈驱动（`preflight` / `up` / `down`） |
| CI/冒烟 | `ci-e2e-seed.py` | E2E 夹具种子 |
| CI/冒烟 | `smoke-api.py` | 打包 API 冒烟（NoRedirect、不记录凭据/cookie） |
| 迁移 | `legacy-export.ts` | 旧库导出（只读；导入需运维批准） |
| 依赖 | `requirements-verification.txt` | Python 校验依赖（CI contracts job 使用） |
| 负例测试 | `test_*.py`（15 个，如 `test_check_deploy_config.py`、`test_ci_gates.py`、`test_api_contract.py`） | 每个工具的负例/边界测试，统一由 `python3 -m unittest discover -s tools` 运行 |
| 缓存 | `__pycache__/` | Python 字节码缓存（生成物） |

---

## 8. `e2e/` 与 `e2e-trial/`

| 文件 | 说明 |
|---|---|
| `e2e/apphub-smoke.spec.ts` | CI 冒烟套件（6 用例，零重试零跳过）：真实 chromium 对"mysql:8.4 + apphub-api jar + vite"种子栈执行 |
| `e2e-trial/trial-tour.spec.ts` | P7-02 试运行巡礼（本地演练栈，Dedicated 端口 5181，由 `trial-observation.py` 驱动并判定） |

两套配置刻意分离：CI 冒烟（`playwright.config.ts`）不得拾取演练夹具，反之亦然。

---

## 9. `.github/workflows/ci.yml` —— CI 五 job（门禁不可软化）

| Job | 内容 | 通过条件（精确计数） |
|---|---|---|
| `backend` | Java 21 + `mvnw test`（真 MySQL 8.4 Testcontainers）；Docker preflight 失败关闭 | 60 份报告 / **12815** 个用例，零跳过，且 9 个必需 suite 全部出现（SchemaMigrator、ProjectSchema、JobLease、JobRecovery、TargetLease、RunnerJobLoop、Security、AiNoExecution、DeploymentConcurrency） |
| `frontend` | Node 22；`tsc --noEmit`；vitest JUnit；`vite build` | **12** 个 suite / **137** 个用例，零跳过；`dist/index.html` 存在 |
| `contracts` | Python 3.12；`tools` unittest 全量；`check-openapi.py`；Redocly lint（钉 2.52.1） | 全部退出码 0 |
| `e2e` | Playwright chromium 对种子栈 | **6** 个用例零失败零跳过 |
| `gate` | 聚合：`verify-ci-gates.py needs` 拒绝任何非 success 的必需 job；`workflow` 模式校验工作流结构 | 必需 job 全绿 + 结构未软化 |

本地镜像模式：`tools/ci-e2e-stack.py`；受控本地运行记录在 `docs/evidence/P6/ci-run-manifest.json`。

---

## 10. 本地状态与生成物（不入库）

### 10.1 `.local/` —— 本地运行状态与凭据（0700）

| 条目 | 说明 |
|---|---|
| `api.env` / `api-runtime.env` | 开发 API 环境变量（数据库凭据、允许根等）；**含凭据，勿提交** |
| `api.log` / `api.log.*` | API 运行日志 |
| `p502-*` … `p507-*`、`vitest-junit/`、`ci-e2e/`、`ci-gates/` | 各轮验证的报告与工作区（证据采集输入） |
| `p702-trial/creds.env` | 演练栈随机凭据（0600，**只写一次永不覆盖**；不得修改或删除） |
| `*.log` 系列 | 各阶段全量测试日志（如 `p507-full-tests.log`） |

纪律：`.local/` 已被 gitignore；报告可重新生成，**凭据文件不可覆盖**；不要把 `.local/` 内容当作证据提交（证据走 `docs/evidence/`）。

### 10.2 `.tools/` —— 本地工具链

| 条目 | 说明 |
|---|---|
| `zulu21.52.203-ca-jdk21.0.12.1-macosx_aarch64/`（`java21` 为其符号链接） | 钉住的 Java 21 JDK；运行栈组件必须显式 `JAVA_HOME=$PWD/.tools/java21` |
| `contract-venv/` | Python 虚拟环境（契约工具依赖） |
| `monitoring/` | promtool / amtool 等监控校验工具 |

### 10.3 其他生成物

- `node_modules/`、`dist/`、`backend/**/target/`、`tools/__pycache__/`、`e2e` 运行输出：均可再生，不入库。

---

## 11. 改动导航（"我想改 X，去哪找"）

| 目的 | 位置 |
|---|---|
| 改界面/交互 | `src/components/`（主装 `src/App.tsx`） |
| 改接口封装/会话/CSRF | `src/api/`（端点白名单 `endpoints.ts`） |
| 新增/修改 REST 端点 | 先改 `docs/contracts/openapi.yaml` + `http-api.md`，再改 `backend/apphub-api/.../api/<域>/` |
| 改领域规则（权限/租约/发布/秘密） | `backend/apphub-core/.../core/<域>/` |
| 改执行行为（启动/停止/探针/切换） | `backend/apphub-runner/.../runner/execution/` |
| 改数据库 schema | 新增 `V7__…`（**不改 V1–V6**），同步 `docs/database.md` 与 `data-model.md` |
| 改部署素材 | `deploy/`，并用 `tools/check-deploy-config.py` 复验 |
| 改环境变量 | `deploy/env/*.template`（生产）与 `.local/api.env`（本地）；新增一律失败关闭 |
| 改监控/告警阈值 | `deploy/monitoring/*`，并用 `tools/check-monitoring-config.py` 与 promtool 测试复验 |
| 改 CI 门禁 | `.github/workflows/ci.yml` + `tools/verify-ci-gates.py`（结构校验防止软化） |
| 更新验收状态 | `docs/acceptance.md`（只按真实证据更新） |
| 采集新证据 | `tools/collect-test-evidence.py` → `docs/evidence/P<阶段>/` |
| 更新当前进度 | `docs/handoff.md` |
| 更新手册 | `docs/manual/`（本集） |

**红线回顾**（完整清单见 `AGENTS.md`）：不触碰旧服务 `127.0.0.1:3000` 与共享 MySQL `:3306`；本工作区不是 git 仓库，不提交；修复实现不放宽断言；部分完成登记为部分；已应用的 Flyway 迁移与不可变表（触发器守护）不可改写。
