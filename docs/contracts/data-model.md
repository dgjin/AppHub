# MySQL 数据模型基线

P0 设计契约；建表与约束由版本化 Flyway migration 实现并在真实 MySQL 8.4 上验证，不以本文件替代数据库测试。P1 已有身份、审计和 JDBC Session 迁移；其余表仍需后续阶段实现与验收，不能由本文推定已存在。

## 通用约定

- InnoDB、utf8mb4；路径/hash/秘密标识采用大小写敏感比较。
- 主键 BIGINT AUTO_INCREMENT，对外 JSON 字符串；所有外键显式命名并建立查询索引。
- 时间 DATETIME(6)，Java Instant，应用/连接时区 UTC；租约/计划有效期依据 DB 时间。
- 可编辑聚合增加 version 乐观锁；版本资源以独立 ID + version_no 标识，不能混同聚合 CAS 令牌。
- 不能使用 ddl-auto=update，生产设置 validate；Flyway 执行版本化迁移。
- 项目归档不级联删除审计、任务、发布历史；关联版本引用用 RESTRICT，不能 ON DELETE CASCADE 消除证据。
- 业务关系不用无法约束的 JSON 代替模型；允许参数定义、任务输入快照、文件状态摘要及脱敏审计扩展为受校验 JSON，关系/版本 ID 必须显式列及外键。
- 密钥正文不存普通 JSON、日志、审计或配置明文字段；DB 不保存主密钥或秘密明文摘要。
- 以下为约束要求而非已执行 SQL；所有复合 FK 的父键须有精确列序的 UNIQUE，不依赖 MySQL 非标准非唯一引用。

## 身份与项目

| 表 | 关键字段与关系 | 约束与索引 |
|---|---|---|
| app_users | id, username, password_hash, display_name, global_role, enabled, version, session_version, created_at | username 唯一；ADMIN/USER；session_version 非负且默认 0；密码摘要/撤销版本不序列化 |
| project_roots | id, name, canonical_path, path_hash, enabled, created_by, version | path_hash 唯一；真实路径校验防止重复目录和越权；created_by 引用 app_users |
| projects | id, root_id, name, relative_path, path_hash, ecosystem, framework, description, detected_version, git_branch, archived, scan_status, last_scanned_at, version | (root_id,path_hash) 唯一；root_id、ecosystem、archived 查询索引；UNIQUE(id,root_id) 用于任务根归属 |
| project_members | id, project_id, user_id, project_role, version | (project_id,user_id) 唯一；VIEWER/OPERATOR/MAINTAINER；FK 项目/用户 |
| project_member_capabilities | member_id, capability | 复合主键；SECRET_USE/MANAGE/REVEAL、DEPLOY_NONPROD/PROD、CLEANUP，只有 ADMIN 可授予；归属从 member_id 得出 |
| project_scripts | id, project_id, name, display_name, current_version_id, enabled, archived, version | (project_id,name) 唯一；身份/元数据与可执行版本分离；当前版本同项目同脚本；仅 ADMIN 登记、启停用、归档 |
| script_versions | id, project_id, script_id, version_no, executable, args_template, parameter_schema, cwd_relative_path, kind, sensitive_category, timeout_seconds, source_file, manifest_digest, storage_key, created_by, created_at | (project_id,script_id,version_no) 唯一；immutable；COMMAND/SERVICE 与 GENERAL/DEPLOY/CLEANUP；定义/来源快照摘要固定，无秘密正文 |
| tags | id, name | name 唯一，长度上限 |
| project_tags | project_id, tag_id | 复合主键，外键关联 |
| user_favorites | user_id, project_id, created_at | 复合主键，不使用全局收藏；外键关联用户/项目 |
| portal_configs | project_id, title, description, category, icon_type, external_url, doc_url, published, access_level, badge, version | project_id 主键；发布只是展示设置，不是目标服务授权 |

path_hash 对规范路径计算；projects 的摘要对象为规范 relative_path，与 root_id 联合唯一，不改成仅字符串前缀唯一索引。相同摘要须比对原文并拒绝碰撞，不默认为同一路径。更名保留资源 ID；有历史引用的项目不得跨 root 重新挂接。

脚本定义只在 script_versions；project_scripts 不再存可执行 command。MAINTAINER 只改 display_name；版本、参数白名单、敏感类别、启用及归档由 ADMIN 控制。脚本版本追加和 current_version_id CAS 在同一短事务中完成；归档不删除历史。任务固定版本，修改 current_version_id 不影响旧任务；运行前仍检查脚本启用/归档与实时权限。

## 门户手工应用与互动

| 表 | 关键字段与关系 | 约束与索引 |
|---|---|---|
| portal_custom_apps | id, name, description, url, category, icon_type, icon_url, icon_content_type, icon_bytes, created_by, version, created_at, updated_at | icon_type 取 AUTO/URL/UPLOAD 且与图标数据同位：AUTO 无图标数据、URL 需 icon_url、UPLOAD 需 icon_content_type 与 icon_bytes；仅 ADMIN 登记/修改/删除；created_by 引用 app_users |
| portal_app_visits | id, project_id, custom_app_id, user_id, visited_at | CHECK 恰好一个目标非空；project_id 引用 projects（RESTRICT）、custom_app_id 引用 portal_custom_apps（删除级联）、user_id 引用 app_users；三个目标列各有查询索引 |
| portal_app_likes | id, project_id, custom_app_id, user_id, created_at | 同上的恰好一个目标 CHECK；UNIQUE(project_id,user_id) 与 UNIQUE(custom_app_id,user_id) 分别约束一种目标，借 NULL 不参与唯一性实现“每用户每目标至多一行”；user_id 建外键索引 |

- portal_configs 仍是项目级门户展示设置；portal_custom_apps 是不隶属项目的全局共享条目，所有登录用户可读、仅 ADMIN 增删改。手工应用可被物理删除并级联清理其访问与点赞明细；项目侧保持 RESTRICT 不物理删除，归档项目不删除互动历史。
- 图标三态：AUTO 由客户端从应用 url 源站尝试读取 favicon（服务端不发外呼、不承诺存在）；URL 使用登记的 icon_url；UPLOAD 的原始字节（类型白名单 PNG/JPEG/WebP/GIF/ICO、≤512 KiB、魔数校验）存 icon_bytes，经独立图标端点读写。POST/PUT 主体只能声明 AUTO/URL，UPLOAD 不可经主体设置，避免元数据与字节脱节。
- 访问为逐次追加的真实打开明细，不汇总写回；点赞是每用户布尔状态且幂等，并发重复由唯一键兜底。二者都不是授权依据：聚合查询只包含当前授权可见目标，未授权或已归档项目不出现（不泄露存在性），也不参与执行、发布或秘密流程。

## 配置、秘密与不可变版本

| 表 | 关键字段与关系 | 约束与索引 |
|---|---|---|
| project_configs | id, project_id, relative_path, path_hash, current_version_id, version | (project_id,path_hash) 唯一；配置路径稳定身份/当前头，CAS 更新；受控相对路径，拒绝碰撞 |
| config_versions | id, project_id, config_id, version_no, content_digest, storage_key, created_by, created_at | (project_id,config_id,version_no) 唯一；immutable；快照仅非秘密字段及引用清单，绝无 .env 原始秘密正文 |
| project_secrets | id, project_id, name, current_version_id, deleted, version | (project_id,name) 唯一；秘密名称稳定身份/当前头，删除为逻辑标记，CAS 更新 |
| secret_versions | id, project_id, secret_id, version_no, storage_key, ciphertext_digest, encryption_key_ref, created_by, created_at | (project_id,secret_id,version_no) 唯一；immutable；密文在受控目录，key_ref 是主密钥标识而非正文；密文摘要不能换成秘密明文摘要 |
| config_version_secret_refs | project_id, config_version_id, field_key, secret_id, secret_version_id | 主键 (project_id,config_version_id,field_key)；同项目配置/秘密/确切版本复合 FK；immutable，不引用“最新”秘密头 |

- HTTP baseVersion 对应 project_configs/project_secrets.version，首建期望 0；后续 CAS 冲突 409。config_versions.version_no 与 secret_versions.version_no 单调递增，不能更新旧版本来保存新值。
- keep 保留原值/引用，不解密；set 普通字段保存非秘密值，set 秘密经独立 secrets 接口产生版本后关联；delete 移除新配置中的引用或逻辑删除秘密头。配置变更原子完成：新快照、引用行和头 CAS 同事务登记；落盘先临时区/校验/原子落位，DB 失败的孤儿文件受保护待对账。
- SECRET_MANAGE 不隐含 REVEAL/USE；任务注入仍验 SECRET_USE，显式 reveal 仍验 SECRET_REVEAL。能力不写进不可变快照以逃避撤权。
- 删除秘密不物理删除旧版本；禁止新的 set 引用已逻辑删除的秘密，保留既有历史引用供授权任务/回滚。新引用与删除锁同一秘密头校验，防竞态。缺版本/无法解密时拒绝执行，不能追随新版本或生成替代值。
- 普通 files 不能读写 .env、.env.*、秘密登记路径/别名和保护区；结构化配置返回 SET 状态/版本，不返回星号作为值。不可把秘密键改成普通字段或写入 mask；分类和字段交叉校验由 API 与回归测试保障。

## 执行与发布

| 表 | 关键字段与关系 | 约束与索引 |
|---|---|---|
| deployment_targets | id, project_id, environment, driver, build_script_version_id, start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, active_release_id, active_job_id, version | (project_id,environment) 唯一；build/start 仅同项目获批版本，无可变 build_command/start_command；活动指针单行管理 |
| execution_jobs | id, project_id, root_id, target_id, script_id, script_version_id, build_script_version_id, start_script_version_id, config_version_id, cleanup_plan_id, type, status, payload, requested_by, idempotency_scope, idempotency_key, request_hash, lease_owner, lease_generation, lease_until, cancel_requested, started_at, finished_at, exit_code, error_code, log_key, trace_id, created_at | (requested_by,idempotency_scope,type,idempotency_key) 唯一；(status,created_at,id)、(project_id,created_at)、lease_until 索引；cleanup_plan_id 唯一；关系不得仅放 payload |
| runner_instances | id, identity_key, generation, started_at, heartbeat_at, status | identity_key 唯一，不仅依赖可复用 PID |
| service_instances | id, project_id, target_id, job_id, runner_id, execution_token, pid, process_started_at, host_boot_id, process_group_id, run_as, desired_state, status, port, observed_at, health_status, health_checked_at, version | execution_token 唯一；project_id/status 索引；退出只更新相同身份；期望/观测/健康独立 |
| releases | id, project_id, target_id, version_label, source_revision, artifact_digest, storage_key, build_script_version_id, start_script_version_id, config_version_id, verified, created_at | (target_id,version_label) 唯一；校验登记后 immutable；没有真实制品不能 verified；固定脚本/配置 |
| deployments | id, project_id, target_id, job_id, service_instance_id, release_id, config_version_id, previous_release_id, operation, status, requested_by, started_at, finished_at, error_code, created_at | job_id 唯一；(target_id,created_at) 索引；回滚创建新行，历史引用不可覆盖；阶段按状态机更新 |

展示 dev/staging/prod 映射环境 DEVELOPMENT/STAGING/PRODUCTION，与运行方式 LOCAL_PROCESS/CONTAINER 分开。CONTAINER 为模型扩展点，一期不接受未实现的容器制品发布；受控 docker compose 脚本不等同于已实现镜像发布驱动。

任务 payload 只含白名单参数和非秘密输入快照，不复制 API 进程环境。COMMAND/SERVICE 任务的 script_id/script_version_id 必填且匹配，配置可空；含秘密则要求 SECRET_USE。DEPLOY/ROLLBACK 任务在输入快照固定目标配置并以 deployments/releases 关联确切版本；构建成功前 release_id 可空，之后不能改绑别的制品。CLEANUP 的 cleanup_plan_id 必填；不相关关系列为空，用 CHECK 约束类型组合，不能借 NULL 绕过必需引用。

项目任务 project_id 非空；根扫描例外为 project_id 空、root_id 非空，目标/脚本/配置/清理引用全部为空。idempotency_scope 为服务端生成的非空规范 `project:<id>` 或 `root:<id>`，与所属 ID 校验，不能由客户端指定；这避免 MySQL NULL 唯一键允许重复扫描任务。按用户/项目（根扫描按根）/操作查重，在同一事务固定版本，不在重放时解析最新值。

## 不可变清理计划

| 表 | 关键字段与关系 | 约束与索引 |
|---|---|---|
| cleanup_plans | id, project_id, created_by, version, project_version, estimated_bytes, created_at, expires_at | version 为冻结清单摘要；immutable；(project_id,created_at) 与 expires_at 索引；创建者引用 app_users |
| cleanup_plan_items | project_id, plan_id, item_no, relative_path, object_identity, state_digest, referenced_versions, estimated_bytes | 主键 (project_id,plan_id,item_no)；同项目计划 FK；immutable，身份/摘要及只读引用版本快照是复验依据，不构成制品删除授权 |

- 计划只接受非空允许列表 targets，允许无匹配项的空计划和 0 估算；清单不可覆写，重规划产生新 planId。version 不用于原地编辑，是确认请求匹配原清单的令牌。
- 确认必须为同项目、同创建者、未过期且 version 匹配；以 execution_jobs.cleanup_plan_id UNIQUE 原子消费，换幂等键不能产生第二次执行。计划不增加可变 consumed 标志，消费状态从任务关联得出。
- 入队/执行/逐项删除前重验权限、对象身份/摘要、引用与在用状态，并持项目互斥；清单快照不是对未来路径的永久删除许可。活动/保留回滚制品、秘密及在用目录永不因计划生成时未引用而漏保。
- 实际逐项结果存任务结果日志（受控 log_key），包含失败原因和实测 removedBytes，不修改计划估算。部分失败不标整体 SUCCEEDED，无匹配目标为 0；不模拟物理回收字节，不自动停用户服务。

## 跨项目复合外键与版本固定

以下约束必须落入 P2 SQL 及真实 MySQL 测试，不能以“ID 全局唯一”或仅应用校验替代：

1. 所有项目所属父表增加 UNIQUE(project_id,id)，包括 project_scripts、script_versions、project_configs、config_versions、project_secrets、secret_versions、deployment_targets、execution_jobs、service_instances、releases、cleanup_plans；每个 project_id 同时 FK projects(id)。项目无 ID 列的关联表按其复合主键引用。
2. script_versions(project_id,script_id) → project_scripts(project_id,id)；project_scripts(project_id,id,current_version_id) → script_versions(project_id,script_id,id)，后者加相同列序 UNIQUE。config/secret 两组头与版本同理，以 (project_id,config_id,id)/(project_id,secret_id,id) UNIQUE 保证“当前版本”属于该身份，不能指向同项目另一脚本/配置/秘密。
3. config_version_secret_refs(project_id,config_version_id) → config_versions(project_id,id)，且 (project_id,secret_id,secret_version_id) → secret_versions(project_id,secret_id,id)。一个 field_key 只关联一个确切版本；行随所属配置版本一起 immutable。
4. deployment_targets/execution_jobs/releases 的 build/start_script_version_id 以 (project_id,版本列) → script_versions(project_id,id)；config_version_id 同理引用 config_versions。DEPLOY/ROLLBACK 入队即固定两脚本版本与配置，ROLLBACK 从原 release 复制，不用于重新构建；新 release 登记时必须与任务固定版本一致。kind/敏感类别、启用及 SECRET/DEPLOY 能力由事务校验与回归测试补足，复合 FK 不能单独保证权限。
5. execution_jobs(project_id,root_id) → projects(id,root_id)（项目任务两列必填）；(project_id,target_id) → deployment_targets(project_id,id)；(project_id,script_id,script_version_id) → script_versions(project_id,script_id,id)；配置/计划使用同项目复合 FK。根扫描以 root_id → project_roots(id) 约束。
6. releases 增 UNIQUE(project_id,target_id,id)，target_id 同项目 FK；deployment_targets(project_id,id,active_release_id) → releases(project_id,target_id,id)。目标唯一活动指针保持 active_release_id，不新增 active_deployment_id；deployment_targets(project_id,id,active_job_id) → execution_jobs(project_id,target_id,id)，父表加该 UNIQUE。
7. service_instances 的 target_id/job_id 及 deployments 的 target_id/job_id/release_id/previous_release_id/service_instance_id 不仅同项目，还须同目标：target_id 用 (project_id,target_id) → deployment_targets(project_id,id)，其余以 (project_id,target_id,对象ID) 引用对应 UNIQUE(project_id,target_id,id)。普通非发布服务 target_id 可空，但必须保留 (project_id,job_id) → execution_jobs(project_id,id)；target_id 非空时再加三列 FK。
8. releases 增 UNIQUE(project_id,target_id,id,config_version_id)；deployments(project_id,target_id,release_id,config_version_id) 引用该键，制品非空时配置必填，避免回滚使用同项目但错误配置。deployment 与 service 的 job_id 必须一致，service_instances 增 UNIQUE(project_id,target_id,job_id,id)，对应四列 FK 防止挂接另一发布的实例。
9. cleanup_plan_items(project_id,plan_id) → cleanup_plans(project_id,id)；execution_jobs 同项目引用计划且 cleanup_plan_id UNIQUE。确认用户与计划创建者、有效期/摘要仍须事务校验。audit target_type/target_id 为历史多态标识，不是可执行资源授权；真正执行关联不能复用该例外。
10. 所有可空循环指针先插入身份/目标，再在同事务插入版本/任务后 CAS 回填；已启用脚本/配置/秘密头必须有有效版本（逻辑删除的秘密可保留旧头）。immutable 的 script_versions、config_versions、secret_versions、config_version_secret_refs、cleanup_plans/items 与已验证 releases 禁止 UPDATE/DELETE，生产账户授权及必要迁移触发器兜底，新增版本而非改写；保留期外回收另经受控保留流程且不得破坏任何当前/回滚/备份引用。

## 审计与迁移

| 表 | 关键字段与关系 | 约束与索引 |
|---|---|---|
| audit_events | id, actor_id, project_id, action, target_type, target_id, outcome, details, trace_id, created_at | (project_id,created_at)、(actor_id,created_at)、trace_id 索引；无原始秘密；actor/project 外键与只追加授权 |
| legacy_imports | id, source_digest, requested_by, status, summary, created_at | source_digest 唯一，幂等导入；requested_by 外键 |
| legacy_project_mappings | id, import_id, source_project_id, source_path_hash, project_id | (import_id,source_project_id) 唯一；import/project 外键 |
| legacy_records | id, import_id, project_id, source_record_id, kind, verified, payload, created_at | (import_id,kind,source_record_id) 唯一；import/project 外键；verified 恒为 false，不能成为可回滚制品 |

Spring Session 使用自身的 JDBC 会话表，由 Flyway 建立，不通过运行时自动建表。idle 30 分钟、absolute 8 小时，保存登录起点/最后活动时间以服务端强制判断。登录先销毁旧会话再创建新会话；认证失败或审计失败不保留旧 Cookie 的认证。禁用、ADMIN 降为 USER 或已有密码摘要改变时，app_users.session_version 单调递增，重新启用不复原；会话固定认证读取时的版本，每请求及服务入口与当前数据库比对，拒绝撤销后迟到保存的旧认证。该撤销版本与账户编辑 version 独立且不对外序列化。注销销毁当前会话，禁用/降权同时删除已保存会话。每次请求读取当前角色/成员/能力，权限实时撤销，不依赖会话旧缓存。

## 一致性和恢复

1. 在短事务中验证当前权限/幂等键并创建任务，禁止事务包住外部构建或进程启动。
2. 领取时锁定待执行记录并更新租约/代次，提交后执行；旧代次结果条件更新失败即停止写回。
3. 项目级清理/构建/发布互斥；目标活动指针由同一目标行锁保护，不跨长构建持有 DB 锁。
4. 制品先写临时目录、校验并原子发布，再登记 verified；失败残留隔离待对账，不冒充可回滚制品。
5. 健康通过后事务 CAS 更新 active_release_id；崩溃时根据阶段、实例身份和制品摘要对账。部署配置由 release 固定，不跟随配置头；历史阶段记录不代表当前健康。
6. 任务未知结果不直接改为成功，也不对副作用命令盲重试；失租冻结新副作用，核验旧进程结束才允许接管。
7. 数据库暂时不可用时停止新任务领取，运行中的长期服务继续运行并等待对账。
8. 备份恢复同时覆盖数据库、制品、配置快照和解密密钥；保留期不得先于所需恢复点。

## 迁移规则

- 关闭旧 Express 之前导出可获取内存配置，不宣称恢复已丢失历史；停旧服务另需明确批准。
- 导入根目录映射由 ADMIN 指定；包中路径不能自动扩大服务器允许目录。
- 全局收藏必须指定归属用户；路径重命名、缺失目录、重复记录须报告并人工确认映射。
- 旧 development/staging/production 映射 DEVELOPMENT/STAGING/PRODUCTION，dev/staging/prod 仅展示缩写；旧 docker 必须明确映射环境与受控脚本意图，不能猜测或伪造 CONTAINER 发布。
- 旧记录只作 legacy-unverified 档案；真实 release 必须由新制品流程建立；导入脚本不能自动视为 ADMIN 批准的可执行版本。
- 切换前校验数量、关键配置摘要和授权范围；新系统产生写入后禁止不处理新数据就回退旧系统。
