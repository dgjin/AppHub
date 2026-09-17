# AppHub v1 实现契约

状态：P0 设计基线；接口的实际交付阶段以 OpenAPI 与验收证据为准，完整端点清单不是全部已实现声明，不替代契约测试或后续集成回归。

## 通用规则

- 基础路径 `/api/v1`，API 默认只监听 `127.0.0.1:8081`；前端同源代理，不开放任意 CORS。
- 身份：本地账户、Spring Session JDBC 服务端会话，Cookie HttpOnly、SameSite=Lax；生产 HTTPS 下 Secure。idle 30 分钟、absolute 8 小时（自登录起，不因活动/轮换延长）。
- 先 GET `/auth/csrf` 获取 `{token, headerName}`；所有写请求携带令牌，登录后重新获取令牌。
- POST `/auth/login` 使用 URL 编码的 username/password；成功返回用户摘要并轮换会话。登出、账户禁用或全局降权使相应会话立即失效；每次请求读取当前成员/能力，权限实时撤销，不等 Session 超时。SSE 重连及输出前同样重验，撤权中断订阅。
- ID 在 JSON 中是字符串；日期为 UTC ISO 8601；绝对服务器路径不作为业务操作的授权依据。
- 展示环境 `dev/staging/prod` 分别映射 API/DB `DEVELOPMENT/STAGING/PRODUCTION`，不得向 API 传展示缩写；driver 独立为 `LOCAL_PROCESS/CONTAINER`。
- 错误使用 ProblemDetail：`type,title,status,detail,instance,code,traceId`。详情不泄露堆栈、凭据、SQL。
- 400 参数错误/缺少必填版本，401 未登录/会话失效，403 权限不足/秘密路径禁止，404 不存在或无权知晓项目，409 状态/请求体版本/幂等冲突，412 If-Match 不匹配，429 配额限制。
- 任务提交返回 202 `{jobId,status:"QUEUED"}`；只有任务终态 SUCCEEDED 表示该任务成功，不表示常驻服务持续健康。资源创建为 201，读取/更新为 200，归档/登出为 204。
- 分页返回 `{items,page,size,total}`，page 从 0 开始，size 默认 20、最大 100。排序字段允许列表。
- 所有异步任务提交必须携带 `Idempotency-Key`；以用户/项目/操作为范围，绑定规范化请求摘要及固定版本的结果。同键同请求返回原 jobId（可能已非 QUEUED），不同请求为 409；查重仍先验当前权限，不能重放时改用最新版本。
- 可编辑聚合 PUT/DELETE 带 If-Match；配置/秘密正文的 baseVersion、计划确认的 version 为显式前置条件。缺少前置条件 400，冲突不能 last-write-wins。错误细分 code 由 P1 OpenAPI 固化。
- 请求 ID 为服务端生成的 traceId；客户端提供的跟踪值不能冒充身份或审计来源。

## 权限

| 能力 | 全局 ADMIN | 项目 MAINTAINER | 项目 OPERATOR | 项目 VIEWER |
|---|---|---|---|---|
| 项目列表、状态、脱敏日志、门户、配置/秘密元数据 | 是 | 是 | 是 | 是 |
| 自己的收藏 | 是 | 是 | 是 | 是 |
| 门户访问记录与点赞（本人） | 是 | 是 | 是 | 是 |
| 运行已登记普通脚本、停止实例 | 是 | 是 | 是 | 否 |
| SECRET_USE：向获批任务注入固定秘密版本 | 是 | 需 SECRET_USE | 需 SECRET_USE | 否 |
| 标签、门户、目标配置、脚本展示元数据 | 是 | 是 | 否 | 否 |
| 脚本登记、可执行版本、启停用、归档 | 是 | 否 | 否 | 否 |
| 发布、回滚 | 是 | 需对应环境 DEPLOY 能力 | 否 | 否 |
| 普通文件/非秘密配置写入 | 是 | 是 | 否 | 否 |
| 清理计划生成与确认 | 是 | 需 CLEANUP 能力 | 否 | 否 |
| 显式读取/修改秘密 | 是 | 分别需 SECRET_REVEAL / SECRET_MANAGE | 否 | 否 |
| 根目录、账户与成员管理、导入 | 是 | 否 | 否 | 否 |
| 门户手工应用登记、修改、删除与图标上传 | 是 | 否 | 否 | 否 |
| 通用任意 shell / command 载荷 | 禁止 | 禁止 | 禁止 | 禁止 |

所有项目端点校验当前成员及能力（ADMIN 按全局授权校验），前端隐藏按钮不构成授权。脚本展示元数据维护不包含 command、可执行文件、工作目录、参数白名单、敏感类别或版本指针；这些只能由 ADMIN 登记。门户发布不意味着目标应用匿名可访问。

敏感能力由 ADMIN 显式授予项目成员，不能自授权：SECRET_USE、SECRET_MANAGE、SECRET_REVEAL、DEPLOY_NONPROD、DEPLOY_PROD、CLEANUP；成员 PUT 包含 userId、projectRole、capabilities。发布按目标 environment 检查 DEPLOY_NONPROD/PROD。每次请求、入队、领用及破坏性步骤前重验；运行中撤权安全取消/对账，不声称撤回已发生副作用。ADMIN 仍受路径、状态、版本和确认约束，敏感操作均审计。

## 端点清单

| 方法 | 路径 | 契约 |
|---|---|---|
| GET | /auth/csrf | 可匿名获取会话 CSRF 令牌 |
| POST | /auth/login | 登录，失败不枚举账户 |
| POST | /auth/logout | 销毁会话，204 |
| GET | /auth/me | 当前用户摘要，匿名 401 |
| GET, POST | /admin/users | 账户列表、创建；不返回密码摘要 |
| PUT | /admin/users/{userId} | 修改启用状态/全局角色；If-Match 为账户 version 的单个带引号非负整数；缺失/无效 400，过期 412 PRECONDITION_FAILED；成功返回新 ETag；不能禁用最后一个管理员 |
| GET, POST | /roots | 查询/登记受控项目根目录；ADMIN |
| POST | /roots/{rootId}/scans | 异步扫描，202；不执行项目脚本、不自动播种示例 |
| GET | /projects | 过滤 q、ecosystem、status、favorite、rootId；只返回授权项目 |
| GET | /projects/{projectId} | 项目详情，路径仅用于展示 |
| POST | /projects/{projectId}/archive | 归档而非级联删除历史；活动任务须先处理 |
| GET, PUT | /projects/{projectId}/members | 项目成员与项目角色；ADMIN |
| PUT | /projects/{projectId}/tags | `{tags:[string]}`，数量和长度限制 |
| PUT | /projects/{projectId}/favorite | `{favorite:boolean}`，按当前用户保存；幂等布尔赋值不要求 If-Match |
| GET, POST | /projects/{projectId}/scripts | 列表；ADMIN 登记稳定脚本身份及首个不可变版本，201 |
| GET, PUT, DELETE | /projects/{projectId}/scripts/{scriptId} | 详情；带 If-Match 更新元数据或由 ADMIN 归档，不删除历史版本 |
| GET, POST | /projects/{projectId}/scripts/{scriptId}/versions | 版本列表；仅 ADMIN 带 If-Match 追加版本并 CAS 更新脚本头，201 |
| GET | /projects/{projectId}/scripts/{scriptId}/versions/{scriptVersionId} | 读取确切不可变定义/摘要；不返回秘密，禁止 PUT/DELETE 版本 |
| GET, PUT | /projects/{projectId}/portal | 门户配置，带 version/If-Match 防止覆盖 |
| GET, PUT | /projects/{projectId}/targets | 目标配置；环境与 driver 独立，只接受获批 build/start 脚本版本引用 |
| GET | /projects/{projectId}/files | query relativePath；仅普通受控文件，秘密路径一律 403，不支持 reveal |
| PUT | /projects/{projectId}/files | `{relativePath,content}` + If-Match；普通文件原子写，412 冲突；秘密/受保护脚本路径拒绝 |
| GET, POST | /projects/{projectId}/config-versions | 列表 query relativePath；POST 结构化变更生成不可变配置版本，201，见下文 |
| GET | /projects/{projectId}/config-versions/{configVersionId} | 非秘密字段及秘密占位/确切版本引用；无正文 reveal，禁止修改历史版本 |
| GET | /projects/{projectId}/secrets | 名称、状态、版本等元数据；不返回秘密正文 |
| PUT | /projects/{projectId}/secrets/{secretName} | `{baseVersion,op:keep/set/delete,value?}`；SECRET_MANAGE，set 首建/轮换，delete 逻辑删除 |
| POST | /projects/{projectId}/secrets/{secretName}/reveal | `{secretVersionId,reason}`；SECRET_REVEAL，CSRF，审计后显式读取；no-store |
| GET | /projects/{projectId}/cache | 允许列表中的缓存清单和实测字节，不扫描根目录之外 |
| POST | /projects/{projectId}/cleanup-plans | `{targets:[string]}` 仅预览并保存不可变计划，201；不得删除/停止进程 |
| GET | /projects/{projectId}/cleanup-plans/{planId} | 原始计划、version、估算、到期时间；不重扫/更改目标 |
| POST | /projects/{projectId}/cleanups | `{planId,version}` + Idempotency-Key，确认原计划，202；不接受 targets |
| POST | /projects/{projectId}/runs | `{scriptId,parameters,scriptVersionId?,configVersionId?}`，仅获批 SERVICE，202 |
| POST | /projects/{projectId}/commands | `{scriptId,parameters,scriptVersionId?,configVersionId?}`，仅获批 COMMAND 非交互任务，202；无任意 shell |
| GET | /projects/{projectId}/instances | 真实实例状态、启动身份与健康信息 |
| POST | /instances/{instanceId}/stop | 校验项目权限、实例身份；异步停止，202 |
| GET | /jobs | 授权范围内任务列表，支持 projectId/status |
| GET | /jobs/{jobId} | 任务状态、固定版本、时间、退出码、错误摘要；清理任务含逐项实际结果 |
| POST | /jobs/{jobId}/cancel | 请求取消；终态不重复执行副作用 |
| GET | /jobs/{jobId}/logs | 游标分页、脱敏、每次输出字节上限 |
| GET | /jobs/{jobId}/events | SSE，事件 id 可恢复；Cookie 鉴权，URL 不放令牌 |
| GET | /projects/{projectId}/deployments | 分页发布历史；legacy-unverified 不可回滚 |
| POST | /projects/{projectId}/deployments | `{targetId,version,configVersionId}`，version 为制品标签，If-Match 校验目标版本，固定 build/start 版本，202；同一目标已有进行中部署时 409 TARGET_BUSY，幂等重放不受影响 |
| POST | /targets/{targetId}/rollbacks | `{releaseId}`，If-Match 校验目标；恢复该制品及其固定配置/秘密版本，202 |
| GET | /portal/apps | 仅授权且已发布项目；所有入口遵循相同过滤规则 |
| GET, POST | /portal/custom-apps | 手工登记的应用；授权用户可读、ADMIN 创建，201；固定创建时间倒序 |
| GET, PUT, DELETE | /portal/custom-apps/{customAppId} | 详情；带 body version + If-Match 更新，切回 AUTO/URL 清空上传字节；带 If-Match 物理删除并级联清理互动明细 |
| GET, PUT | /portal/custom-apps/{customAppId}/icon | 读取上传图标（no-store、nosniff，非 UPLOAD 404）；ADMIN 带 If-Match 以图片原始字节上传，≤512 KiB、类型与魔数校验 |
| POST | /portal/visits/projects/{projectId} | 记录一次真实打开，204；不可见或已归档项目 404 |
| POST | /portal/visits/custom-apps/{customAppId} | 记录一次真实打开，204；不存在 404 |
| GET | /portal/interactions | 当前可见目标的点赞/访问聚合，含自己的访问次数与最后时间 |
| PUT | /portal/likes/projects/{projectId} | `{liked:boolean}` 幂等点赞赋值，返回最新计数；与收藏同类不要求 If-Match |
| PUT | /portal/likes/custom-apps/{customAppId} | `{liked:boolean}` 幂等点赞赋值，返回最新计数；与收藏同类不要求 If-Match |
| POST | /targets/{targetId}/health-checks | 注册目标的真实探测，禁止任意 URL；202 |
| GET | /system/info | 实测系统资源、工具链信息；无法获得则 null/unknown |
| GET | /audit-events | ADMIN 查询审计；无密钥、无原始环境文件 |
| POST | /ai/explanations | `{projectId,prompt,jobId?}`，服务端取最少脱敏上下文、超时与配额 |
| POST | /admin/imports/preview | 校验受控旧数据包，返回错误和导入统计，不产生业务写入 |
| POST | /admin/imports | 指定已登记根目录映射，幂等导入；未知旧发布不生成可执行制品 |

## 脚本 CRUD、版本与执行提交

- POST scripts：`{name,displayName,definition}`，definition 含 executable、argsTemplate、parameterSchema、cwdRelativePath、kind(COMMAND/SERVICE)、sensitiveCategory(GENERAL/DEPLOY/CLEANUP)、timeoutSeconds、sourceFile?。ADMIN 登记固定命令并审核允许参数；源文件仅识别来源，服务端保存受控快照、manifestDigest，不在执行时重读可变源码作为获批命令。
- PUT scripts/{id}：MAINTAINER 只可更新 displayName；ADMIN 可改 name、enabled。DELETE 仅 ADMIN 归档/禁用；有活动任务返回 409，不能物理删除已引用版本。版本内容变更只能 POST versions `{definition}`；每版有独立 ID、递增 versionNo、创建者及摘要；脚本聚合 version 是 If-Match CAS 令牌，不是历史版本号。
- 扫描识别的脚本只是待登记候选。运行只接受 scriptId/parameters；若省略 scriptVersionId，在入队事务中解析该脚本当前版本并固定，传入时必须属于该脚本且可用。修改脚本头不改变已排队任务；禁用/归档则阻止新的副作用，运行中按安全取消/对账处理。
- 参数按定义中的类型、长度、枚举/范围、必需键允许列表验证，未知键拒绝；port/timeout 不再是自由顶层覆盖值。参数只绑定完整 argv 项，不拼接 shell 文本，不能传 command、cwd、任意 env 或 `sh -c` 字符串。固定受信脚本本身可以执行代码，不宣称恶意代码沙箱。
- `/commands` 与 `/runs` 只允 GENERAL；DEPLOY/CLEANUP 类别须走对应发布/计划确认权限与状态机，不能借普通执行绕过。目标不接收 buildCommand/startCommand；只接受同项目获批的 buildScriptVersionId/startScriptVersionId，入队时连同 configVersionId 固定，之后不跟随 current 指针。
- 携秘密配置时要求 SECRET_USE，payload 仅存参数与确切版本引用，不存明文秘密。ADMIN 同样不能绕过登记直接运行任意 shell。白名单校验、权限与版本固定必须在 API 和 Runner 两端实施；本节仅设计，后续 P2/P3/P4 测试验证。

## 配置与秘密的结构化版本契约

- 普通 `/files` 完全拒绝 `.env`、`.env.*`、登记为秘密的路径/别名、密钥存储区与内部状态路径；ADMIN、SECRET_REVEAL 或 query reveal 均不能改变此边界。硬链接、符号链接、路径替换不能绕过。受保护脚本快照不可写；普通源码中的潜在秘密也不得泄漏，无法安全分类时拒绝普通文件访问，转结构化配置流程。
- 配置按项目 + 规范 relativePath 维护稳定 configId、currentVersionId 和聚合 version；`.env` 只能走此结构化流程，不能返回整个原始环境文件。POST config-versions：`{relativePath,baseVersion,fields:{key:{op,value?}},secrets:{key:{op,secretVersionId?}}}`。首建 baseVersion=0，此后与当前聚合 version CAS，不匹配 409；缺失 400，任何失败均不部分保存。
- fields 的 keep 不带 value、set 必须带非秘密 value、delete 不带 value；secrets 的 keep 不带值/引用、set 只带同项目确切 secretVersionId、delete 不带引用。省略键等价于 keep；不存在的键不能 keep。服务端禁止同键同时出现在 fields/secrets，禁止把已标秘密字段转为普通字段或把 mask/占位对象作为 set 值。
- 配置普通字段需 MAINTAINER；保留既有秘密引用不要求 reveal/use 权限。变更秘密引用（set/delete）另需 SECRET_MANAGE；set 引用须可用且同项目。秘密正文先经 `/secrets` 单独 set，配置提交只引用返回的 secretVersionId；配置失败不会覆盖当前配置，未引用秘密版本按受保护保留策略处理。
- GET config-version：`{id,configId,versionNo,relativePath,fields,secrets:{key:{state:"SET",secretVersionId}},contentDigest,createdAt}`，无秘密 value；列表另给 currentVersionId/version。占位状态是结构化元数据，不使用可被当值回传的星号字符串。客户端维护 dirty 草稿，轮询仅更新观测状态，409/412 必须保留草稿并提示冲突。
- PUT secrets/{secretName}：SECRET_MANAGE；`baseVersion` 校验秘密聚合 version，首次 set 为 0。keep 不带 value 且不生成新版本；set 带真实 value，生成新 secretVersionId 并 CAS 更新头；delete 不带 value，逻辑删除头并递增聚合 version，不抹除被历史配置/制品引用的密文版本。缺失前置条件 400、冲突 409，历史版本不能覆写。
- 秘密响应仅 `{id,name,version,currentVersionId,state}`；删除后不能作为新的 set 引用。已固定历史引用按当前 SECRET_USE 授权使用，缺失/不可解密即拒绝，不自动替换最新值。新引用与删除并发必须串行校验；物理保留不得破坏当前/回滚/备份引用。
- POST reveal 要求 SECRET_REVEAL、确切版本属于该项目/秘密、非空 reason；写入脱敏审计后返回 `{secretVersionId,value}`，Cache-Control:no-store，禁止日志/错误/审计记录正文；该操作不生成执行任务。SECRET_MANAGE 不隐含 REVEAL，REVEAL 不隐含 USE。
- config_versions、secret_versions、config_version_secret_refs 为 immutable；加密正文只在受控目录，DB 保存不透明 storage_key/加密元数据（不保存主密钥或秘密明文摘要）。配置/任务/制品固定版本不等于固定权限，每次使用仍校验当前权限。

## 清理计划与确认

- POST cleanup-plans 需 CLEANUP（ADMIN 或 MAINTAINER + 能力）、CSRF；targets 为非空允许列表标识，不允许任意路径或空列表代表全部。只测量/建计划，未找到匹配项可生成空计划，估算为 0；读取/统计失败如实列错，不冒充 0。
- 返回 `{planId,projectId,version,createdBy,createdAt,expiresAt,items,estimatedBytes}`；version 为冻结清单摘要令牌，items 固定目标相对路径、文件身份/状态摘要、引用版本与估算。计划和条目不可修改，GET 不重新生成；重新规划生成新 planId。估算不等于已释放空间。
- POST cleanups 仅 `{planId,version}`；必须为本项目且由当前用户创建、未过期、版本匹配。相同幂等键返回原任务；换键重复消费同一计划 409，一个 planId 至多一个 jobId。不能追加/替换 targets，不能自动停服务。
- 入队、领取和逐项删除前重验 CLEANUP、对象身份/摘要、项目/目标版本、当前/回滚制品引用、秘密与在用目录保护。过期/目标变化/运行冲突返回 409（若已入队则任务如实失败），必须重新规划；持项目互斥与锚定目录操作，不能按旧路径删除替换后的文件。
- 任务结果保存每项实际成功/失败、实测删除字节及原因；部分失败不得整体 SUCCEEDED。无匹配目标为 0，不能填随机数；removedBytes 表示确认删除的文件字节统计，不冒称文件系统实际回收物理块数。计划摘要保持不变，结果记在任务，不改写原计划。

## 门户手工应用、访问与点赞

- POST /portal/custom-apps：ADMIN 登记 `{name,description,url,category?,iconType?,iconUrl?}`，201；url 为绝对 http(s) 且无内嵌凭据，是展示与浏览器跳转地址，服务端不代理、抓取或校验可达性。iconType 只接受 AUTO/URL；iconType=URL 必须带 iconUrl，AUTO 不得带。手工应用不隶属项目，所有登录用户可读，不因项目成员变化而消失。
- PUT /portal/custom-apps/{customAppId}：body 含 version 且与 If-Match 一致；缺失前置条件 400，头部过期 412，body 版本与头部不符 409。切回 AUTO/URL 会清除既有上传字节与 iconUrl；UPLOAD 不可经主体声明（400）。DELETE 带 If-Match：物理删除该展示条目并级联清理其访问/点赞明细，204；不触碰任何项目、进程或历史任务。
- PUT /portal/custom-apps/{customAppId}/icon：ADMIN 以图片原始字节上传，Content-Type 限 image/png、image/jpeg、image/webp、image/gif、image/x-icon；≤512 KiB，魔数校验，拒绝 SVG 与可脚本化格式。成功后 iconType 变为 UPLOAD、清空 iconUrl、version 递增并返回新条目与 ETag；超限 413，类型不支持 415。GET 返回存储字节（Cache-Control:no-store、X-Content-Type-Options:nosniff），非 UPLOAD 状态 404。列表与详情只返回 iconType/iconUrl，不内联字节。
- 图标三态：AUTO 由客户端从应用 url 源站尝试读取 favicon，服务端不做外呼也不保证存在；URL 使用登记链接；UPLOAD 从图标端点读取。三类都只是展示素材，与目标应用授权无关。
- POST /portal/visits/projects/{projectId}、POST /portal/visits/custom-apps/{customAppId}：无 body，记录一次真实打开，204。目标不存在或当前不可见（含已归档项目）返回 404，不泄露存在性；重复调用各自追加明细行，不做去重，也不伪造测试计数。
- PUT /portal/likes/projects/{projectId}、PUT /portal/likes/custom-apps/{customAppId}：`{liked:boolean}` 幂等赋值，与收藏同类不要求 If-Match；重复 true/false 不产生额外副作用，返回操作后的 `{targetKind,targetId,likeCount,likedByMe}`。每用户每目标至多一个赞，并发由唯一键兜底。
- GET /portal/interactions：返回当前授权可见目标的聚合 `{items:[{targetKind,targetId,likeCount,likedByMe,visitCount,myVisitCount,myLastVisitedAt}]}`；likeCount/visitCount 为全量真实计数，myVisitCount/myLastVisitedAt 为当前用户自己的访问；无互动的目标可以缺失或计数为 0，未授权与已归档项目不出现。互动数据只用于展示，任何端点不得以其作为授权或排序特权依据。

## 核心响应模型

- User：id、username、displayName、globalRole；不包含密码、会话标识，维持现有身份接口。
- Project：id、rootId、name、relativePath、ecosystem、framework、description、version、gitBranch、tags、scripts、isFavorite、archived、scanStatus、portalConfig、deploymentTargets、process。
- Script：id、name、displayName、displayCommand（只读、脱敏）、enabled、archived、version、currentVersionId；ScriptVersion：id、scriptId、versionNo、definition、manifestDigest、createdAt。
- Job：id、projectId、type、status、scriptVersionId、configVersionId、cleanupPlanId、requestedBy、requestedAt、startedAt、finishedAt、exitCode、errorCode、traceId；按 type 仅相关版本字段非空。
- Process：instanceId、status、desiredState、startedAt、port、lastObservedAt；UNKNOWN 不自动映射为停止或健康。
- DeploymentTarget：id、projectId、environment(DEVELOPMENT/STAGING/PRODUCTION)、driver(LOCAL_PROCESS/CONTAINER)、buildScriptVersionId、startScriptVersionId、artifactPath、port、healthPath、healthTimeoutSeconds、version、activeReleaseId。
- Deployment：id、targetId、jobId、serviceInstanceId、releaseId、configVersionId、status、requestedBy、createdAt、finishedAt、errorCode；执行结果与当前健康独立。
- Release：id、version、sourceRevision、artifactDigest、buildScriptVersionId、startScriptVersionId、configVersionId、createdAt、verified；制品路径不直接暴露。
- File：relativePath、content、etag、editable；只限普通文件，不存在 redacted/reveal 模式，秘密路径不返回 File。
- CustomApp：id、name、description、url、category、iconType(AUTO/URL/UPLOAD)、iconUrl、version、createdBy、createdAt、updatedAt；不内联图标字节。
- LikeState：targetKind(PROJECT/CUSTOM_APP)、targetId、likeCount、likedByMe。
- PortalInteraction：targetKind、targetId、likeCount、likedByMe、visitCount、myVisitCount、myLastVisitedAt。
- ConfigVersion、Secret、CleanupPlan：见上文结构化契约；Page：items、page、size、total。

## 状态与执行规则

- Job：QUEUED、RUNNING、SUCCEEDED、FAILED、CANCELLED、TIMED_OUT、UNKNOWN。
- Instance：STARTING、RUNNING、STOPPING、STOPPED、FAILED、UNKNOWN；desiredState 独立为 RUNNING/STOPPED。
- Deployment：QUEUED、BUILDING、STARTING、VERIFYING、SUCCEEDED、FAILED、CANCELLED、TIMED_OUT、UNKNOWN。
- Health：UP、DOWN、UNKNOWN；真实探测时间与延迟，不生成随机值。
- 并发领取使用短事务与租约代次；旧代次结果不得覆盖新任务状态。
- 一次性命令依据退出码完成，长期服务依据实例状态和真实健康检查管理；取消/超时只有核验进程树结束才能确认终态。
- 构建失败不停止旧实例、不启动候选版本；创建候选制品不破坏旧制品；回滚使用真实历史制品、原配置/秘密/脚本版本，不重新构建。
- 唯一活动指针仍为 deployment_targets.active_release_id（HTTP activeReleaseId），不替换成 active_deployment_id；健康确认后在目标行锁/CAS 下更新，切换中指针不代表健康。文件、进程与 DB 无共同事务，必须保存阶段并支持重启对账。
- 同一目标的发布串行化：入队与领取均以 deployment_targets 行锁推进，该目标存在 QUEUED/BUILDING/STARTING/VERIFYING 部署时新提交 409 TARGET_BUSY（同幂等键重放仍返回原 jobId）；执行租约 active_job_id 与活动指针 CAS 均为带前值的条件 UPDATE，陈旧持有者写入 0 行即拒绝，不静默覆盖；无法确认旧实例退出时冻结目标（UNKNOWN），不释放执行租约、不并发接管。
- 未知执行结果禁止盲目重试；不承诺 Shell 副作用 exactly-once。失租停止新副作用，目标互斥及旧进程核验阻止并发接管，不按端口杀进程。
- 新建任务发生数据库故障时失败关闭；已运行服务不因数据库短暂不可用而被主动终止。
- 一期仅 LOCAL_PROCESS；CONTAINER 请求明确拒绝，compose 仅 ADMIN 登记的受控脚本，不是容器制品发布。

## 文件、秘密与存储边界

- 根目录仅 ADMIN 登记；操作按项目 ID 从数据库定位，不接受客户端绝对工作目录。
- 拒绝越界路径、链接绕过和受保护的运行制品/内部状态路径；验证后使用锚定目录的受控文件操作，防检查后替换。
- 支持文件大小上限、If-Match 冲突校验、同目录临时文件与原子替换。
- 文件系统是项目源码/普通文件真源；受控不可变目录与 DB 引用共同标识配置/秘密版本，不能以可变 .env 覆盖历史快照。MySQL 是用户权限/项目元数据/任务/发布/审计真源。
- 运行进程是运行状态真源；数据库旧状态须经 Runner 核对。
- 制品、配置快照与日志有独立受控目录和保留策略；MySQL 保存索引，不存未经保护的秘密正文。
- 启动环境采用允许列表，不把 API 数据库口令或管理员凭据传给项目；SECRET_USE 只注入任务固定版本。

## 迁移兼容范围

- 不实现旧版任意 path/command 接口的兼容通道；前端按新契约迁移。
- 旧项目路径与散列 ID 建立显式映射；全局收藏需要指定导入归属人。
- 旧 development/staging/production 分别映射 DEVELOPMENT/STAGING/PRODUCTION；dev/staging/prod 仅展示缩写。旧 docker 需显式映射运行方式及环境，不猜测。
- 所有无法验证的历史作为 legacy-unverified 只读存档，不是回滚依据。
- 不自动恢复已丢失的内存历史；新系统写入后的回退需处理新数据，不简单切回 Express。
