# AppHub 架构与实现基线（P0）

## 1. 约束、现状与适用范围
- 本文冻结一期实现约束，不代表功能已实现、测试已通过或外部审查已完成；验收见 `acceptance.md`。P0 仅在文档条件有真实证据时标 implementation-reviewed，P1–P7 仍为 pending。
- 保留 `src/` React/Vite 前端；Java 21 target、Spring Boot 4.0.8、MySQL 8.4 LTS、Maven 三模块、JPA + Flyway 为既定方案，不擅自换版本或技术路线。
- 一期为同机、受信项目、多用户；macOS 开发、Linux 验收。展示环境 `dev/staging/prod` 分别映射 API/DB 枚举 `DEVELOPMENT/STAGING/PRODUCTION`；执行 driver 为 `LOCAL_PROCESS/CONTAINER`，两者不得混为一个枚举。
- API 仅监听 `127.0.0.1:8081`；前端通过同源 `/api/v1` 代理访问。开发新端口先查冲突；不得占用、停止或修改现有 3000 旧服务及 3306 共享数据库。
- 新 MySQL 使用隔离实例、独立端口、账户、库与数据卷；不能因同机而连接共享库。Java 21 已在 macOS（Zulu 21.0.12.1）和隔离 Linux（Temurin 21.0.12）实际运行；三模块分别完成 verify 与 clean verify。不能以高版本编译 target 21 替代运行验证；P1 尚待全部契约及打包运行证据齐备。
- 隔离 Colima apphub profile 的开发 MySQL 已启动，容器 `apphub-dev-mysql` 实测 8.4.11，仅绑定 `127.0.0.1:33306`，独立卷 `apphub-dev-mysql-data`。新 API 已以打包 JAR 在 `127.0.0.1:8081` 启动并通过登录/注销 HTTP 检查。`evidence/P0/environment-readiness.json` 是早于启动的历史快照，当前测试见 `evidence/P1/`；默认 context、旧 3000 和共享 3306 未改变。
- 旧 `server.ts` 无鉴权，接受任意 path 与 shell；状态依赖 Map/Set（21–36、79–81），无持久化。源码存在任意运行/终端命令（719–792、1347–1371）、未受控文件读写（1135–1168）、假 healthy、非制品回滚、模拟清理字节数及构建前停旧服务（835–1040、1257–1343）。旧 GET `/api/projects` 和 `/api/system/info` 会进入扫描/播种逻辑（554–555、634–646、684–688），不得视为无副作用的取证接口。
- `src/components/ProjectDetailModal.tsx:173–203,779–785` 将 mask 文本回写草稿；结合该文件 128–138 的重新取文件逻辑，`src/App.tsx:72–106` 的轮询与详情刷新可能覆盖未保存内容。后续 P2–P5 修复/回归映射见 `evidence/P0/legacy-risk-trace.csv`，不能沿用演示语义。
- 用户已授权按 P0–P7 顺序实施；P0 文档审阅仅完成设计门禁，不替代 P1–P7 的测试证据，也不授权停止旧服务、接管现有进程或正式切换。

## 2. 组件与信任边界
```mermaid
flowchart LR
  UI[React / Vite] --> Proxy[同源代理 /api/v1]
  Proxy --> API[apphub-api 127.0.0.1:8081]
  API --> DB[(隔离 MySQL 8.4)]
  Runner[独立低权限 apphub-runner] --> DB
  Runner --> FS[受控日志 / 制品 / 配置目录]
  Runner --> Process[本机受管进程]
  API --> Files[受控文件访问与密钥代理]
  Files --> FS
  API --> AI[脱敏与配额后的 AI 请求]
```
| 组件 | 职责与禁止事项 |
| --- | --- |
| `backend/pom.xml` | Maven 聚合与版本锁定；子模块仅 `apphub-core`、`apphub-api`、`apphub-runner`。 |
| `backend/apphub-core` | 领域模型、状态迁移、权限策略、JPA 映射/仓储、执行契约；不依赖 Web 控制器或具体进程启动器。 |
| `backend/apphub-api` | Spring Security、REST、校验、审计、受控文件/配置访问、提交任务、AI；不在 HTTP 请求线程启动 shell 或执行长构建。 |
| `backend/apphub-runner` | 独立进程、独立低权限 OS 账户；短事务领任务，执行、心跳、日志、探针和恢复对账；不能管理用户、授权或迁移 schema。 |
| 同源代理与前端 | 开发 Vite 代理、Linux 入口代理负责 `/api/v1` 和静态资源；生产 TLS，入口访问控制不能替代 API 授权。 |
| MySQL / 受控目录 | DB 保存关系、状态和文件元数据；日志、不可变制品、加密密钥版本存目录。API/Runner/迁移账户最小授权，不将业务长操作包在事务中。 |
- 业务结构由 JPA 映射，schema 只经 Flyway 迁移；开发环境可明确授权 API 执行迁移，生产由单一受控发布步骤执行，生产 API/Runner 只校验兼容版本。JPA 不自动修改 schema，Runner 不执行迁移。

## 3. 身份、权限与密钥
- Spring Security 本地账户 + 服务端 Session + CSRF；密码使用强 PasswordEncoder，不存明文、不设共享默认密码。初始化管理员需一次性受控流程，禁用账户立即使其全部会话失效。
- Session 采用 Spring Session JDBC，表亦由 Flyway 管理；登录轮换会话 ID，登出销毁；idle 30 分钟、absolute 8 小时（自登录起，不因轮换/活动延长）。Cookie 为 HttpOnly、SameSite=Lax，生产 Secure；仅回环 HTTP 开发允许明确的 Secure 例外。
- 登录及所有改变状态的请求遵循 CSRF 契约；只开放必要的会话引导端点。读操作不产生执行副作用；禁止通配跨域，登录限速，401/403 不冒充成功。
| 权限主体 | 基础范围 | 敏感操作边界 |
| --- | --- | --- |
| ADMIN | 全局账户、根目录登记、项目、成员与授权管理；登记/版本化脚本命令 | 全局权限仍需显式确认、审计、路径限制与状态约束，无通用任意 shell 接口，不能绕过恢复门禁。 |
| VIEWER | 本项目元数据、脱敏日志、门户与真实状态；自己的收藏 | 不执行、不写文件、不读明文密钥；无成员关系不得获得项目数据。 |
| OPERATOR | VIEWER + 运行获批脚本、管理本项目受管服务 | 不改脚本定义或授权；发布、清理、密钥操作不能借普通执行入口绕过。 |
| MAINTAINER | OPERATOR + 项目/脚本展示元数据/普通配置与门户维护 | 可执行定义、参数白名单、敏感类别和版本启用仅 ADMIN 维护；不能通过构建命令或普通文件修改受保护脚本来绕过，不能自提权。 |
- ADMIN 授予项目范围能力：`SECRET_USE`（OPERATOR 及以上仅注入获批任务）、`SECRET_MANAGE`（MAINTAINER 设置/轮换/删除）、`SECRET_REVEAL`（MAINTAINER 显式审计读取）、`DEPLOY_NONPROD`、`DEPLOY_PROD`、`CLEANUP`（均要求 MAINTAINER）；发布按目标环境校验。默认拒绝，不能自授予；ADMIN 的全局授权仍须按相同敏感动作审计。
- 角色与能力共同校验，脚本固定敏感类别；每次请求、入队、领用和破坏性步骤前读取当前授权，权限实时撤销，不信任 Session 中旧角色缓存。全局降权使会话失效，成员/能力撤销从下一次校验起拒绝；运行中任务按安全取消/对账处理，不宣称回收已经发生的 OS 副作用。
- 普通 `/files` 对 `.env`、`.env.*`、密钥登记路径/别名和内部保护区完全拒绝读写，即使 ADMIN 或带 reveal 参数也不例外。`/config-versions` 只返回非秘密值和结构化占位/版本引用；`/secrets` 独立设置、删除和显式 reveal；修改用 `keep/set/delete`，服务端合并及版本冲突检查，mask 不是可写的秘密值。普通字段修改可 keep 旧秘密引用，不得隐式读取/轮换秘密。
- 密钥正文加密存受控目录，DB 只存不可变版本引用；加密主密钥置于独立 OS 保护位置，不进仓库、DB、镜像或日志。运行时按需注入并重验 SECRET_USE，禁止继承 API/Runner 的全量环境变量；任务/发布固定 config_version 与 secret_versions，不在执行时追随最新值。
- OIDC 留作身份适配边界；只有未来企业 IdP、账户映射及会话策略明确后才替换，本期不宣称支持企业 SSO。

## 4. API 契约与数据真源
- 所有业务 API 使用 `/api/v1` 和稳定资源 ID；项目路径由登记的 root/project 解析，不能信任客户端绝对路径。操作返回资源或任务 ID，长操作返回 202，前端查询结果而非猜测完成。
| API 资源族（相对 `/api/v1`） | 契约职责 |
| --- | --- |
| `/auth/csrf`、`/auth/login`、`/auth/logout`、`/auth/me`、`/admin/users`、`/projects/{id}/members` | CSRF 引导、会话、账户与成员；管理员操作独立授权。 |
| `/roots`、`/projects`、项目下 `/scripts` 及其 `/versions`、`/tags`、`/favorite`、`/portal` | 登记/扫描、项目维护、脚本 CRUD/不可变版本、用户收藏、门户配置；扫描不执行项目代码，也不自动批准扫描到的命令。 |
| 项目下 `/files`、`/config-versions`、`/secrets`、`/cache`、`/cleanup-plans`、`/cleanups` | 普通文件与配置/密钥接口严格分离；生成不可变清理计划后才携 planId/version 确认；不暴露通用文件系统写入口。 |
| `/jobs`、`/instances/{id}/stop`、项目下 `/runs`、`/commands`、`/targets`、`/deployments`、目标下 `/rollbacks` | 按 scriptId/parameters 提交获批任务，服务端固定 script_version；无任意 command/shell 载荷。发布目标仅引用获批 build/start 脚本版本；停止、日志与回滚显式鉴权。 |
| `/audit-events`、`/system/info`、`/ai/explanations` | 授权审计查询、真实系统观测、只读 AI 建议；明细受项目或管理员范围约束。 |
- OpenAPI 必须补全字段/方法/示例/错误/授权；统一 UTC 时间、分页、请求关联 ID，错误采用 Problem Details，不泄露路径或密钥。并发修改使用版本/ETag，冲突返回 409/412。
- 提交执行、发布、回滚、清理需幂等键：按用户/项目/操作范围绑定请求摘要与结果；相同键不同载荷拒绝。网络超时先查原请求，不能无条件重复执行；相同请求重放不能重新解析最新脚本/配置版本。
| 实体 | 真源、关系与主要约束 |
| --- | --- |
| `app_users`、`project_members`、`project_member_capabilities`、Session 表 | DB 为身份/成员真源；用户名唯一，成员 `(project_id,user_id)` 唯一，角色/能力/会话撤销可追溯；保留已开始的 AppUser 接口。 |
| `project_roots`、`projects` | 受控根目录登记及项目元数据；规范根路径摘要唯一，项目 `(root_id,path_hash)` 唯一，摘要对应规范相对路径且校验碰撞；改路径不能改变历史资源身份。 |
| `project_scripts`、`script_versions`、`tags`、`project_tags`、`user_favorites` | 脚本身份与不可变可执行版本分离；标签关联外键；收藏 `(user_id,project_id)` 唯一，不将旧全局收藏误当所有人的私有收藏。 |
| `portal_configs`、`deployment_targets` | 门户每项目唯一；目标 `(project_id,environment)` 唯一，environment 与 driver 独立字段，目标持有唯一 active_release_id 指针。 |
| `execution_jobs`、`service_instances` | 任务保存输入快照、固定脚本/配置版本、幂等键、租约 owner/expiry/generation；服务保存期望状态、观测状态、进程身份、健康观测时间。 |
| `releases`、`project_configs`、`config_versions`、`project_secrets`、`secret_versions`、`config_version_secret_refs` | 配置/秘密稳定身份与当前指针可 CAS 修改；制品/脚本/配置/秘密历史版本 immutable，配置只关联确切秘密版本，不追随 current 指针，不保存大文件或明文密钥。 |
| `cleanup_plans`、`cleanup_plan_items` | 不可变目标清单、对象身份/摘要、估算、版本、创建者和到期时间；确认仅引用 planId/version，一个计划至多关联一个执行任务，执行结果不改写计划。 |
| `deployments` | 绑定 target/release/config/service/job，记录阶段、前一版本与失败原因；历史固定引用且状态按状态机推进，不用多个无约束 `isActive` 标记制造多活动版本。 |
| `audit_events` | 记录操作者、授权范围、对象、动作、结果、关联任务和脱敏差异；受限追加，不记录秘密正文；本机管理员仍在信任边界内。 |
- 项目所属资源通过含 project_id 的复合外键禁止跨项目关联，目标所属引用同时固定 target_id；不能只依赖单列 ID 外键或应用校验。任务按 `(status,created_at,id)`、租约到期检索建索引，部署按目标/时间、审计按项目/时间索引。唯一约束兜底并发；可编辑行乐观锁，删除优先归档以保留引用。
- Flyway `V<n>__description.sql` 单调版本管理，已应用迁移不改写；JPA 不用 `ddl-auto=update`。DB 管理状态不等于实时事实：文件摘要、受管进程身份与带时间的健康探针必须重新验证。上述补表仅支撑既有脚本/配置/清理基线，不引入额外功能。

## 5. 执行、真实健康与发布
- 单次命令：`QUEUED → RUNNING → SUCCEEDED/FAILED/CANCELLED/TIMED_OUT`；领取阶段由租约字段表示。证据不足为 `UNKNOWN`，取消请求不等于进程已停止，只有确认进程树终结才进入已取消/超时终态。
- 常驻服务独立保存期望状态及 `STARTING/RUNNING/STOPPING/STOPPED/FAILED/UNKNOWN`；启动任务成功不代表服务持续存活。健康另列 `UNKNOWN/UP/DOWN`，必须有探针结果、时间和过期策略。
- Runner 使用 MySQL 短事务 `SELECT … FOR UPDATE SKIP LOCKED` 领取可运行任务，更新租约及递增代次后提交，再执行 OS 操作；心跳、进度、完成均按 owner + generation 条件更新，以 DB 时间判断租约。
- 不承诺 exactly-once：租约到期和“进程已启动但未写回”进入对账，不盲目重发；只有证明未执行或操作确实幂等，才以有界策略重试并记录原因。
- DB 代次无法撤销已经发出的 OS 副作用；Runner 失租停止新副作用，本机目标互斥锁保护执行交接，新持有者须先核验旧实例退出。无法确认时冻结目标并标 UNKNOWN，不并发接管。
- 进程身份至少含 PID、启动时间/主机启动标识、运行账户、受管实例标记和进程组；防 PID 重用。停止只针对已核验的受管进程树，先 TERM、宽限后 KILL，禁止按端口或模糊进程名杀用户服务。
- 发布阶段为准备/构建/校验/切换/健康确认/完成或失败。先在隔离构建目录固定源快照、构建依赖与日志，构建成功生成不可变 release 清单及摘要；构建失败保留旧版本运行。
- 切换前固定 release、config_version、密钥版本、脚本版本与目标；目标串行化，短事务 CAS 更新活动指针，不能跨构建持有 DB 锁。只有真实健康通过才确认新活动版本；切换中/失败时指针不表示健康。
- 一期允许短停机：准备完成后才获准停止旧受管实例并启动新版本；健康超时尝试恢复原制品/配置，记录恢复结果，失败或身份不明则冻结目标并告警，不能返回假 healthy。
- 回滚创建新 deployment，引用已校验的旧 release/config，不重新构建、不从变化中的源码启动。缺制品、缺密钥版本、摘要错误或 legacy-unverified 均拒绝；应用数据/schema 变化不随代码自动回滚。
- 一期仅实现 LOCAL_PROCESS 制品发布；CONTAINER 只是扩展枚举，调用须明确拒绝。Docker compose 可作为审批后的受控脚本保留，须评估 daemon 权限，不等于支持容器制品发布/镜像回滚。

## 6. 文件边界、威胁与非功能要求
- Linux 目录基线：`/var/lib/apphub` 下分离 workspace/artifacts/logs/configs，密钥保护区与其主密钥分离；macOS 使用单独开发目录，不自动接管用户现有路径。路径只由服务器按 ID 生成。
- 文件操作限定登记根及相对路径，拒绝绝对路径、`..`、符号链接逃逸、硬链接秘密别名和特殊文件；创建时验证父目录，打开/删除时锚定受控目录并拒绝跟随链接，防检查后替换。读写限大小，配置原子替换并做版本检查；普通文件不能覆盖受保护脚本快照或含秘密配置。
- 清理先生成带目标清单/对象身份/摘要/版本/估算/有效期的不可变计划，再携 planId/version 确认；不能直接提交 targets 执行、修改计划或空列表代表全部。绑定项目及创建者，一个计划只创建一个任务；入队/执行/逐项删除前重验授权、版本和引用，过期或目标变化拒绝并重新规划。不删除活动制品、保留回滚版本、密钥或在用目录。不自动停服务；逐项报告成功/失败，按实际删除结果统计，无匹配目标返回 0，不模拟释放空间。
- 日志按项目鉴权、流式限量、脱敏、轮转与保留；制品发布前校验路径/摘要并原子落位，之后只读。磁盘配额和保留策略必须保护当前/回滚引用，不能以清理掩盖存储不足。
- 防范越权/IDOR、CSRF、路径穿越、命令注入、SSRF、日志泄密与资源耗尽：默认拒绝、参数类型/长度白名单、固定脚本版本和参数、目标限定探针 URL/端口并限制重定向、超时与并发配额。ADMIN 登记可执行定义后，所有角色都按 scriptId/parameters 提交；禁止通用任意 shell 接口以及参数拼接 shell 文本。
- 受信脚本、依赖安装和 compose 仍可执行代码；同机低权限进程不是恶意租户沙箱。不得宣称隔离不可信项目或抵御宿主 root；Docker socket 常接近宿主高权限，不能默认授予 Runner。
- AI 后端迁移 `/ai/explanations`，仅发送授权项目且经脱敏的上下文，限制大小、频率、用户/项目配额与外部超时；凭据仅在后端。提示/输出均不可信，不自动执行、推送 git 或部署。
- 指标覆盖任务排队/失租、Runner 心跳、服务/探针、DB、磁盘与备份；状态携带观测时间，过期显示 UNKNOWN。P6 固定容量、延迟、RPO/RTO 和告警阈值并演练，未测不能声称达标。

## 7. 失败恢复与迁移边界
| 失败点 | 恢复准则 |
| --- | --- |
| API/DB 不可用 | 拒绝新写入；Runner 停止领取和无法确认的副作用，已有服务不被擅自杀死；恢复后对账租约/进程/文件，过期健康变 UNKNOWN。 |
| Runner 崩溃或宿主重启 | 不按 DB 的 RUNNING 直接认领；核验进程身份、代次和步骤日志，有歧义冻结任务/目标，人工裁决留审计。 |
| 文件已落地、事务未提交 | 临时区 + 摘要 + 原子落位；对账完整文件与 DB 引用，未引用文件隔离待保留期后清理，不假定发布成功。 |
| 制品/密钥丢失或磁盘满 | 停止新增构建/发布，保护在用版本并告警；按校验清单恢复。没有所需密钥不能回滚，不编造替代配置。 |
| 发布失败/停止失败 | 构建失败不影响旧实例；切换失败按已固定旧版本恢复。未证实旧进程终结不得启动竞争实例或误杀端口占用者。 |
| schema 迁移或灾难恢复 | 先备份并检查兼容，优先向前修复；恢复须协调 DB、制品、配置及独立密钥备份，隔离验证后启用 Runner，不自动倒跑生产迁移。 |
- 迁移先导出仍存活旧进程的可读内存存量及可导出的浏览器本地数据，保存字段、时间、来源与校验和；接口未覆盖的 Map 字段记录缺口，另行批准只读取证方案，不为取数重启旧进程。
- 旧数据映射稳定 ID、根目录/项目、标签、收藏归属、门户/部署配置；旧 development/staging/production 映射 DEVELOPMENT/STAGING/PRODUCTION，旧 docker 必须人工拆分环境/脚本意图，不伪造 CONTAINER 发布。
- 所有旧模拟部署/健康/清理历史标记 `legacy-unverified`、只读留存、不可回滚；运行进程只登记待核验，不因旧 PID 自动接管。已丢失的内存历史不能恢复，缺失和冲突必须报告。
- 导入器先 dry-run，校验根目录、归属、重复、引用和摘要，再按批次幂等导入；备份原始导出，拒绝无依据补数据。只读对比完成后，在获准维护窗口冻结旧写入、最终导出/导入并切换，不双写。
- 不擅自停用户服务；服务接管/重启逐项确认。新系统写入前可在确认无新副作用后撤回入口；一旦有新写入/执行，不能简单切回 Express，必须冻结写入、对账并走新系统恢复或经审核的数据回迁。

## 8. 关键 ADR
以下 ADR 状态统一为 **accepted by implementation baseline**：表示按既定方案实施，不表示已实现或外部审查完成。
| ADR | 背景、决策与取舍 |
| --- | --- |
| ADR-01 技术与组件 | 以持久化和可维护性替代 Express 内存演示；保留 React/Vite，固定 Java 21、Boot 4.0.8、三模块与独立 Runner。接受 JVM 运维成本，不拆微服务或改前端框架。 |
| ADR-02 数据与队列 | JPA + MySQL 8.4 + Flyway，DB 短事务领取及代次防陈旧写；不用内存队列或新增消息中间件。接受轮询与对账成本，不宣称执行恰好一次。 |
| ADR-03 身份与权限 | 本地账户、服务端 Session、CSRF、项目角色与敏感能力；不采用无鉴权或浏览器长效凭据。企业 IdP 未明确前不提前落地 OIDC。 |
| ADR-04 执行可信度 | 单次任务/常驻服务/健康分离，未知必须对账；不用 spawn 成功冒充健康。ADMIN 登记不可变脚本版本，运行入口只接受 ID/白名单参数，清理只确认不可变计划；接受登记、失效重规划及人工恢复成本，不开放通用任意 shell。 |
| ADR-05 发布与回滚 | 固定不可变制品和配置版本、活动目标唯一、先构建后短停切换；拒绝“重跑旧命令”回滚。接受磁盘保留成本及短停机，不承诺蓝绿零停机。 |
| ADR-06 存储与秘密 | 元数据在 DB，日志/制品/加密密钥版本在受控目录；普通文件与结构化配置/秘密接口分离，配置固定秘密版本。接受复合外键、版本头 CAS 与 DB/文件备份协调成本，不把权限目录当恶意代码沙箱。 |
| ADR-07 环境与 driver | 展示 dev/staging/prod 映射 API/DB DEVELOPMENT/STAGING/PRODUCTION，与 LOCAL_PROCESS/CONTAINER 解耦；先本机发布，compose 仅受控脚本。拒绝把 docker 伪装成环境或已支持的容器发布能力。 |
| ADR-08 迁移与范围 | 导出、只读对比、维护窗口单写切换，旧记录不可信标注；拒绝双写和无损恢复承诺。多租户、多主机、PTY、自动 git 推送部署、蓝绿零停机不在一期。 |
