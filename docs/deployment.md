# 开发部署与验证

本文件覆盖开发环境、Runner 执行、发布/回滚的制品保留规则与生产部署（Linux）规程。生产部署素材（`deploy/`）已产出并通过静态校验；Linux 实机安装/升级已在隔离 colima Ubuntu guest 完成演练（P6-03，一次 run 全绿 20/20，见 `docs/evidence/P6/linux-install-upgrade-drill.json`），备份恢复已交付并完成隔离恢复演练（P6-05/P6-06）；P3-09 按用户决策暂缓、最终切换（P7）尚未执行——生产主机本身仍待运维，不能直接将开发数据库权限用于生产。

## 隔离边界

- 不停止、不接管旧 `127.0.0.1:3000` 服务，不连接共享 `3306`。
- 独立 Colima profile 为 `apphub`，Docker socket 为 `$HOME/.colima/apphub/docker.sock`；不修改默认 Docker context 或系统代理。
- 开发 MySQL 容器 `apphub-dev-mysql`，数据卷 `apphub-dev-mysql-data`，只发布 `127.0.0.1:33306`。容器持久数据不能当作可丢弃测试数据清理。
- Testcontainers 使用该独立 Docker daemon，创建独立短期数据库和随机端口；Ryuk 只清理它所属测试资源。测试镜像/构建容器持有 Docker socket，不代表 API 或 Runner 应获得 Docker socket。
- `.local/` 为 0700，生成的口令文件为 0600，已忽略；不得将原件、完整环境或 Docker inspect 中的 Env 上传到证据或日志。

## 工具链

固定 Spring Boot 4.0.8、Java 21、Maven Wrapper 3.9.12、MySQL 8.4。宿主 JDK 17/25 不能替代 Java 21 运行验证。

本机 Java 安装于 `.tools/java21`，开发构建：

```sh
export JAVA_HOME="$PWD/.tools/java21"
export PATH="$JAVA_HOME/bin:$PATH"
unset DOCKER_CONTEXT
export DOCKER_HOST="unix://$HOME/.colima/apphub/docker.sock"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
java -version
./backend/mvnw -B -ntp -f backend/pom.xml verify
```

必须保留数据库集成测试；缺 Docker、镜像或网络时失败，不使用跳过测试、H2 或 `disabledWithoutDocker` 伪造通过。Testcontainers 的随机端口需能通过 Colima 回环转发访问。

隔离虚拟机无法直连 Docker Hub 时，可以用 `tools/pull-image.py` 经已存在的宿主代理下载官方公共镜像。它检查 manifest、config、压缩层和解压层摘要，不把镜像解压到宿主文件系统；跨域重定向不转发认证头。

```sh
DOCKER_HOST="unix://$HOME/.colima/apphub/docker.sock" \
  python3 tools/pull-image.py mysql:8.4 --proxy http://127.0.0.1:7890
DOCKER_HOST="unix://$HOME/.colima/apphub/docker.sock" \
  python3 tools/pull-image.py testcontainers/ryuk:0.14.0 --proxy http://127.0.0.1:7890
```

代理地址只适用于当前宿主已有代理，不要求安装或修改系统代理。镜像标签可能变化，证据需记录实际 image ID 和测试数据库版本，不能把 docker load 生成的 RepoDigest 冒充上游 manifest digest。

## 开发数据库与 API

```sh
python3 tools/dev-db.py
```

该脚本只操作上述专用 Docker socket、容器和卷；生成独立随机数据库及引导管理员口令。已有未知卷、冲突端口或丢失凭据时拒绝重置，保留现场。

开发 API 允许 Flyway 在启动时迁移 `apphub`，因此本地 `apphub_api` 用户拥有该专用开发 schema 的迁移权限。生产必须改为单独迁移账户，关闭 API Flyway，按表授予 API DML 和审计追加权限；Runner 不得继承此开发账户。

构建出 API 包后，在项目根启动：

```sh
set -a
. .local/api.env
set +a
"$JAVA_HOME/bin/java" -jar backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar
```

只监听 `127.0.0.1:8081`。首次空库启动从 `APPHUB_BOOTSTRAP_ADMIN_PASSWORD` 创建管理员；已有用户时不重设密码。初始化后再次启动，应在启动 Java 前执行 `unset APPHUB_BOOTSTRAP_ADMIN_PASSWORD`，不向长期进程传入引导密钥；本次已如此启动。登录需先获取 `/api/v1/auth/csrf`，登录表单和所有写请求携带 CSRF；不能以关闭 CSRF 来排查集成问题。

### 受控根目录允许范围

`APPHUB_ALLOWED_ROOT_BASES` 为逗号分隔的绝对目录列表，只有位于这些目录之内的真实目录才能登记为 `project_roots`。**默认空值表示一律拒绝登记**，这是有意的失败关闭行为：未配置时 `POST /api/v1/roots` 返回 403 `ROOT_NOT_APPROVED`，而不是允许任意路径。登记使用解析后的真实路径（跟随符号链接）做归属判断，拒绝重复与父子重叠目录；客户端提交的路径不会被直接存储，也不是授权凭据。配置改由 `@ConfigurationPropertiesScan` 构造器绑定，切勿把该类改为组件扫描的普通 bean，否则列表会静默为空。

## Runner 基础入口

Runner 以非 Web 应用运行：**不装配 JPA/Hibernate**（pom 排除 `spring-boot-starter-data-jpa`、无实体扫描、无 `ddl-auto`，纯裸 JDBC + core 原语），Flyway 关闭，不扫描 API 或 CORE 用户管理服务；队列执行循环与启动对账自 P3 起实现，失租、冻结与裁决流程见 `docs/runner-recovery.md`。P6-06 隔离演练确认 JPA 校验在最小权限账号下不可行（Hibernate 元数据按授权过滤，`validate` 必报缺表），runner 因此保持无 JPA。

- 账户：`APPHUB_RUNNER_DB_USERNAME` / `APPHUB_RUNNER_DB_PASSWORD`，不能使用 API 或迁移账户。
- 基础启动测试以受限 DML 账户启动：SELECT 面为 grants 模板的 13 表镜像（任务循环 + 执行期复核 + 项目根解析），写面为模板白名单（`execution_jobs`、`deployment_targets` 等，启动对账所需）；并验证 schema、身份表与审计写入被数据库拒绝，且执行期复核查询在最小权限账号下真实可运行。
- 生产以独立低权限 OS 用户运行，不挂载 Docker socket，不继承管理员/API 密钥；生产 OS 最小权限与完整按表授权随 P6 验证，不能把本测试账户当作生产配置。

## 发布、回滚与制品保留

发布（DEPLOY）与回滚（ROLLBACK）共用同一台 Runner 与同一套目标执行锁；两者都先完成全部解析与校验，确认后才动运行实例。构建子进程只在发布时运行，回滚从不重新构建。

### 写入顺序与活动引用保护

- 构建成功后，Runner 先把真实制品经临时文件、摘要、原子 `move` 写入制品目录（目录由 `APPHUB_RUNNER_ARTIFACT_DIRECTORY` 配置，未配置时发布失败关闭），再把 release 行一次写入 `verified=1`。`releases` 触发器 `bu_releases_verified_immutable`/`bd_releases_verified_immutable` 拒绝其后任何 UPDATE/DELETE（含未改值的写入），release 历史只能新增。
- 制品存储键为 `<projectId>/<targetId>/<版本标签>/<jobId>.bin`；同键已存在时拒绝（`ARTIFACT_EXISTS`），已发布字节永不被覆盖。版本标签受 API 与数据库 CHECK 双重约束（首字符为字母或数字，其余为字母、数字、点、横线、下划线），不可能携带路径分隔符，落盘前还会做归一化与根内校验。
- `deployment_targets.active_release_id` 是唯一活动指针：只有持该目标执行锁的 Runner 在确认停旧、真实健康之后才能以 NULL 安全 CAS 移动。指针不动时，任何"已切换"的说法都不成立。
- 删除与归档一律被引用挡住，且保护基于行存在性而非仅"当前活动"：目标移除在有活动指针、活动任务或被执行历史（`releases`/`deployments`/`service_instances`/`execution_jobs`）引用时 409 `TARGET_IN_USE`，移除从不隐式停服务或删数据；项目归档与清理计划创建/消费在存在活动任务或未停实例时 409 `PROJECT_BUSY`；脚本归档在有在飞任务时 409 `SCRIPT_BUSY`。一个拥有 release 历史的目标无法通过删除目标连带删除制品或历史。

### 保留与垃圾回收

- 制品默认永久保留：系统没有制品删除 API，也没有按年龄的自动回收。写入侧受 5 GiB 配额（P6-07 预算，`APPHUB_RUNNER_ARTIFACT_QUOTA_BYTES`）约束：超出预算的新发布在落盘前被拒绝（409 `ARTIFACT_QUOTA_EXCEEDED`，usage 不可测时 503 失败关闭），已有字节不会自动回收，仍需人工按本节保留策略处理。保留是回滚的前提——被保留字节缺失、为空或被篡改时，回滚在旧实例分毫未动之前就拒绝（`ARTIFACT_MISSING` / `ARTIFACT_DIGEST_MISMATCH`），绝不静默恢复可疑字节。
- 任务日志按单任务 50 MiB 上限（P6-07 预算，`APPHUB_RUNNER_LOG_MAX_BYTES`）：达到上限的输出流被截断并写入一次性截断标记，其后追加全部丢弃，读取方看到的是"输出不完整"而不是被静默当作完整；日志文件同样不自动回收，按保留策略人工处理。
- 唯一的受控删除通道是清理计划（P3-08）：仅限 `node_modules`、`.next`、`dist` 等缓存目录白名单，从不指向制品目录；计划是冻结快照、创建者绑定、到期失效、单次消费（`cleanup_plan_id` 唯一），创建与确认各自重新校验删除前置条件（无活动任务、无未停实例），"领取与逐项执行时重做检查"是随执行面落地的设计意图。逐项删除的 Runner 执行面尚未实现——当前 Runner 领取 CLEANUP 类型任务会将其冻结为 UNKNOWN（`RUNNER_TYPE_UNSUPPORTED`），不删除任何文件。因此当前不存在任何自动删除路径，"垃圾回收"只覆盖清理计划的冻结与确认条件，未覆盖执行。
- 运维人工删除制品文件是破坏性操作：平台不提供批量回收工具，也不提供删除入口；删除前必须确认目标没有活动 release、没有进行中的发布/回滚，并接受该 release 从此不可回滚——引用它的回滚任务会在停机前失败（`ARTIFACT_MISSING`），不会改用其他字节。

### 孤儿文件与损坏制品的对账

写入顺序（先落盘、后写行）留有一个崩溃窗口：文件可能已存在而 release 行未写入；反向则是行在而文件被外部删除或篡改。对账是只读操作，不做自动删除：

```sql
-- 行一侧：每个已发布 release 的记录与存储键
SELECT id, project_id, target_id, version_label, storage_key, artifact_digest, verified
FROM releases ORDER BY id;
```

```sh
# 文件一侧：制品目录中的实际字节
find "$APPHUB_RUNNER_ARTIFACT_DIRECTORY" -type f -name '*.bin' | sort
```

- 文件无对应 `storage_key` 行 = 孤儿（发布未完成或 `(target_id, version_label)` 唯一性竞败留下的字节）。文件名中的 `<jobId>` 是发起发布的任务号；对照 `execution_jobs` 中该任务已终结（如 FAILED `RELEASE_EXISTS` 或冻结/中断）后，才可由运维人工清理。清理将放弃这些字节，别的流程不会引用它们。
- 行无对应文件（或文件为空）= 保留损坏。该 release 的回滚从此被拒绝，且因标签唯一、行不可改，同标签不能重建；需要该版本时用新标签重新发布等价制品，再由业务决定是否把活动指针指向新 release。
- 目录中形如 `.apphub-artifact-*.tmp` 的残留只可能来自写入中途被杀死的进程；发布只经由原子 `move`，它们从未成为可回滚 release，同样只在确认无进行中发布后人工清理。
- 对账不修改任何行、不改写任何文件；发现的差异记入运维台账，作为 P6 备份与监控清单的输入。

### 回滚覆盖与不覆盖（应用数据与 schema 边界）

- 回滚恢复的是制品与固定引用：确切 release 的字节（重新校验摘要）、它 pin 定的 build/start 脚本版本与 config 版本、config 引用的每个密钥版本（必须仍存在且可解密，绝不替换为最新值），最后 active_release_id 经真实健康门回到该 release。
- 回滚不恢复应用数据，也不恢复数据库 schema。Flyway 只向前执行、已应用迁移不改写，系统不提供 down migration；新版应用写入的数据与迁移改变的结构不会因回滚撤销。执行回滚前必须由人确认旧版本仍兼容当前 schema 与数据（例如采用先扩后收的兼容迁移）；平台不替操作者做这个判断，也不承诺数据库随代码回退。
- 密钥同理：若新版本轮换并推进了密钥版本，回滚使用 release pin 的旧版本；旧版本已被删除时，回滚在旧实例分毫未动之前 409 `SECRET_VERSION_UNAVAILABLE`，不会用新值冒充旧配置。

## 契约与包验证

Python 契约验证使用项目内独立环境，避免继承系统 Python 的错误架构原生扩展；依赖版本固定于 `tools/requirements-verification.txt`。

```sh
python3 -m venv .tools/contract-venv
.tools/contract-venv/bin/python -m pip install -r tools/requirements-verification.txt
.tools/contract-venv/bin/python -B -m unittest discover -s tools -p 'test_*.py'
python3 -B tools/check-openapi.py
npx --yes @redocly/cli@2.52.1 lint docs/contracts/openapi.yaml --format=stylish
set -a
. .local/api.env
set +a
.tools/contract-venv/bin/python -B tools/verify-api-contract.py
```

`check-openapi.py` 只做结构规则检查，不替代标准 lint。`verify-api-contract.py` 通过实际 HTTP 验证七个 P1 操作的状态码、响应 Schema、ETag 和生成的控制器路由；不把未来阶段的契约标成已实现。它只访问回环 8081/8082、禁用代理和重定向；独立开发库中创建随机 USER 测试账号，结束时禁用并保留审计引用，不删除真实账户。原始响应、Cookie、CSRF 和口令均不写入报告。

`python3 -B tools/verify-linux-packages.py` 从工具中指定的已退出且 `clean verify` 成功的 Linux 构建容器复制 API/Runner JAR，并比较源码/POM/Wrapper 快照；当前数据库必须已具有要求的迁移版本，验证本身不构建、不迁移。临时 API 使用 8082，Runner 使用本次创建的 SELECT-only 账户，二者不挂载 socket 或宿主目录。工具只清理本次创建且拥有标记的容器、账号和文件。此验证不是生产 OS 最小权限部署或常驻 Runner 验收。

## 生产部署（Linux）

`deploy/` 提供生产部署素材：systemd 单元、nginx 同源 TLS 前端、环境与秘密模板、按表授权模板与安装/升级脚本。**状态如实声明**：素材已通过 `python3 -B tools/check-deploy-config.py` 静态校验（脚本语法、单元加固项、nginx 结构、环境键面与秘密形状、授权规则、无秘密扫描、文档交叉引用）；**Linux 实机安装/升级演练已执行**（隔离 colima Ubuntu 24.04 guest 一次 run 全绿 20/20，`docs/evidence/P6/linux-install-upgrade-drill.json`，演练驱动修复 5 处已回流素材与工具）——本章是定稿的部署规程，不替代生产主机上的首次执行记录；在生产主机首次执行仍必须逐条核对并保留完整输出。开发环境不适用本章任何凭据或权限。

### 主机、账户与目录

- 目标：启用 systemd 的 Linux 主机，Java 21 位于 `/usr/bin/java`（发行版路径不同须同步修改单元的 `ExecStart`）。
- 系统账户：组 `apphub`；`apphub-api`、`apphub-runner` 为 `--system`、`nologin`、无 home 的独立身份；API 与 Runner 互不继承凭据与目录写权。
- 环境文件由 systemd（root）在启动时读取并注入进程；服务用户本身不读 `/etc/apphub`（目录 0750 root:root，文件 0600）。
- 目录与权限（由 `apphub-install.sh` 创建，单元 `ReadWritePaths` 与之一一对应）：

| 路径 | 所有者 | 模式 | 用途与写者 |
|---|---|---|---|
| `/opt/apphub/releases/<version>` | root:root | 0444 文件 / 0555 目录 | 冻结发布（显式授予读/遍历位后剥除全部写位；服务用户与 nginx 可读）：`apphub-api.jar`、`apphub-runner.jar`、`web/`、`VERSION`、`SHA256SUMS` |
| `/opt/apphub/current` | root:root | 符号链接 | 原子切换的活动发布（临时链接 + `mv -T`） |
| `/etc/apphub/*.env`、`*.secrets.env` | root:root | 0600 | 非秘密环境与秘密文件；systemd 注入，进程不可自读 |
| `/var/lib/apphub/logs` | apphub-runner:apphub | 2750 setgid | 任务日志（Runner 写，API 组内只读） |
| `/var/lib/apphub/artifacts` | apphub-runner:apphub | 0750 | 已验证制品（Runner 写） |
| `/var/lib/apphub/workspace` | apphub-runner:apphub | 0750 | Runner 构建工作区（单元内 `TMPDIR`） |
| `/var/lib/apphub/configs` | apphub-api:apphub | 0750 | 不可变配置快照（API 写） |
| `/var/lib/apphub/secrets` | apphub-api:apphub | 0700 | 加密秘密版本（API 写；与主密钥分离） |
| `/var/lib/apphub/imports` | root:apphub | 0750 | 运维放置的导入包（API 只读） |

（对齐 `docs/architecture.md` 的 workspace/artifacts/logs/configs 分离与密钥保护区分离。）

### 数据库账户与授权

`deploy/bin/apphub-provision-db.sh`（root 运行）按两阶段 provisioning 执行，随机凭据写入 `/etc/apphub/*.secrets.env`（0600 root:root）：

- **bootstrap**（默认；`--bootstrap-only` 显式）：创建库（若缺失）、（重）建三个账户、从 `deploy/sql/grants.sql.template` 锚定抽取 schema 级迁移授权并应用、写秘密文件与暂存的引导管理员口令（`/etc/apphub/.bootstrap-admin-password`）；schema 已非空时顺带应用按表授权，否则打印精确的后续命令并停止（等待首次迁移）。
- **grants**（`--grants-only`）：逐字应用完整 `deploy/sql/grants.sql.template` 按表收紧；schema 为空时拒绝执行——空库上表级 GRANT 被 MySQL 以 ERROR 1146 拒绝（P6-06 记录缺口、P6-03 修复）。

两阶段共享的三账户与固定授权面：

- `apphub_migrate`：`ALL PRIVILEGES ON apphub.*`，只被 `dev.apphub.core.SchemaMigrator` 使用；API 与 Runner 不继承迁移凭据。
- `apphub_api`：全 33 表 SELECT、按表 DML、无 DDL；六张触发器不可变表与 `audit_events` 仅 SELECT+INSERT；`releases`、`service_instances`、`runner_instances` 只读（写面在 Runner）。
- `apphub_runner`：仅任务循环、执行期复核与根目录扫描触及的 13 张表（含 `project_members`、`project_member_capabilities`、`project_roots` 三张作执行期 requester 复核与项目根解析——P6-06 演练驱动补齐）；INSERT 限定 `releases`、`service_instances`、`projects`（扫描首次登记），UPDATE 限定 `execution_jobs`、`deployment_targets`、`deployments`、`service_instances`、`projects`（扫描刷新既有行）；无 DELETE；不读任何配置/秘密表。

检查器把矩阵固化为规则（账户恰三员、表名来自迁移、不可变表无 UPDATE/DELETE、Runner 写表白名单、无 GRANT OPTION 与 DDL）。**授权随写路径演进**：新增写路径必须同步模板并通过检查器；实机演练时逐流复验，不能把本矩阵当作永久充分。P6-06 演练驱动加固：`tools/check-deploy-config.py` 现在把 runner 源码里的 SQL 表引用（∩ 迁移表集）与授权集合做交叉校验，手工清单漏新查询会直接使检查失败。

**P6-06 记录的 provision 顺序缺口，已修复**：MySQL 在空 schema 上拒绝表级 `GRANT`（ERROR 1146），而首次迁移前必须已存在 `apphub_migrate` 的 schema 级授权——因此生产 provisioning 是两阶段：先建库+三账户+schema 级 `GRANT ALL PRIVILEGES ON apphub.* TO apphub_migrate`，首次迁移落地全部表后再逐字应用完整 `grants.sql.template`。`deploy/bin/apphub-provision-db.sh` 已实现该两阶段（`--bootstrap-only`/`--grants-only` 可显式分步，无模式标志时按 schema 状态自动衔接），schema 级授权行从模板锚定抽取（单一来源），脚本结构由 `tools/check-deploy-config.py` 固化为规则。P6-06 演练栈此前已按两阶段真实执行（bootstrap 授权→SchemaMigrator migrate→全量授权，见 `E/P6/restore-drill.json` 的 `deltasFromDeployTemplates`）。

### 首次安装

```sh
# 1. 构建产物：backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar
#                backend/apphub-runner/target/apphub-runner-0.1.0-SNAPSHOT.jar
#                dist/（前端构建输出）

# 2. bootstrap：建库、三账户、schema 级迁移授权与秘密文件（root；管理员凭据经 MySQL option file，勿置于命令行）
sudo deploy/bin/apphub-provision-db.sh --admin-defaults-file /root/.my.cnf --bootstrap-only

# 3. 首次迁移：用同一构建产物 JAR 落地全部表（此后表级授权才可应用）
set -a; . /etc/apphub/migrate.secrets.env; set +a
java -Dloader.main=dev.apphub.core.SchemaMigrator \
  -cp backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher migrate

# 4. 按表收紧授权（幂等；要求 schema 已非空）
sudo deploy/bin/apphub-provision-db.sh --grants-only

# 5. 安装（root；账户与秘密已就位，不要再传 --provision-db）
sudo deploy/bin/apphub-install.sh \
  --api-jar backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar \
  --runner-jar backend/apphub-runner/target/apphub-runner-0.1.0-SNAPSHOT.jar \
  --web-dir dist
```

安装脚本做且只做：系统账户与目录、发布冻结（暂存 → `apphub-preflight.sh` 校验校验和/版本/Java 21/迁移入口 → `place_release` 授予读/遍历位后冻结全部写位）、`current` 首次指向、单元安装（`deploy/systemd/apphub-api.service` 与 `apphub-runner.service`）与环境模板落位；**不写秘密、不启动服务**。随后手工步骤：

1. 编辑 `/etc/apphub/api.env` 的 `__REPLACE...__` 占位（`APPHUB_ALLOWED_ROOT_BASES` 空值一律拒绝登记）与 `/etc/apphub/runner.env` 的 `APPHUB_RUNNER_IDENTITY`。
2. 注册 Runner 实例行（租约外键要求；`identity` 与上一步一致）：
   ```sh
   identity=...   # same value as APPHUB_RUNNER_IDENTITY
   sed "s/__RUNNER_IDENTITY__/$identity/" deploy/sql/runner-registration.sql.template \
     | mysql --defaults-extra-file=/root/.my.cnf apphub
   ```
3. TLS：证书放置 `/etc/ssl/apphub/fullchain.pem` 与 `privkey.pem`，替换 `deploy/nginx/apphub.conf` 中域名后启用（80→301、443 静态 + `/api/v1/` 反代 127.0.0.1:8081、`/actuator/` 显式 404）。API 按设计忽略 `X-Forwarded-*`，代理头不为上游引入信任。
4. 启动：`sudo systemctl enable --now apphub-api apphub-runner`。首次空库启动创建引导管理员，口令由 provision 打印一次并暂存 `/etc/apphub/.bootstrap-admin-password`，**记录后删除该行与该文件**。
5. 验证：`curl -s http://127.0.0.1:8081/actuator/health`（匿名可达，仅返回 UP/DOWN）。

### 升级

以 `deploy/bin/apphub-upgrade.sh` 执行，顺序固定、各步失败关闭：

1. 新发布暂存并 `deploy/bin/apphub-preflight.sh` 校验；
2. **停服前**用当前运行 JAR 的 SchemaMigrator `validate` 对照数据库：该 JAR 看不到新迁移，失败即真实漂移（库已被更新版本或手工改动），拒绝继续、不动服务；
3. 先停 Runner 再停 API；
4. 用新 JAR 执行 SchemaMigrator `migrate`（Flyway 只向前，无自动回滚）；
5. 冻结新发布、原子切换 `current`；
6. 启动 API 并轮询 `/actuator/health` 最多 60 秒，UP 后启动 Runner。

手工诊断等价命令（升级脚本内部使用同一形式）：

```sh
set -a; . /etc/apphub/migrate.secrets.env; set +a
java -Dloader.main=dev.apphub.core.SchemaMigrator \
  -cp /opt/apphub/current/apphub-api.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher validate   # 或 migrate
```

失败语义：迁移失败或健康门未过时**服务保持停止**，不自动回滚——schema 已向前，代码回退必须先做兼容性评审（见"回滚覆盖与不覆盖"）；健康门失败用 `journalctl -u apphub-api` 定位。

### 凭据与轮换

- 全部秘密由 provision 生成（`openssl rand` 或 `/dev/urandom`），仅存 `/etc/apphub/*.secrets.env`（0600 root:root）；模板只含 `__REPLACE...__` 占位，检查器扫描 `deploy/` 保证无秘密入库。
- 轮换：重跑 `apphub-provision-db.sh --force`（重建三账户、轮换全部生成值并重写秘密文件；已有文件默认拒绝覆盖）。
- `APPHUB_SECRET_MASTER_KEY` 丢失使已存秘密版本不可读、pin 它们的回滚拒绝——须与数据库备份一起受控保管；边界说明见发布/回滚章节。

### 监控与告警

`deploy/monitoring/prometheus.yml`（采集与告警求值）、`deploy/monitoring/apphub-alerts.yml`（15 条规则）、`deploy/monitoring/alertmanager.yml`（路由/抑制）三份文件装到目标主机同一目录（示例 `/etc/apphub/monitoring/`）。采集只走回环：API 只绑定 `127.0.0.1:8081`，nginx 对 `/actuator/` 恒 404，collector 必须与 API 同主机、直连回环地址；指标端点为对等地址白名单（`apphub.security.metrics-allow`，默认 `127.0.0.1,::1`），容器化/远程 collector 需把来源字面 IP 加入 `APPHUB_SECURITY_METRICS_ALLOW`（见 `deploy/env/api.env.template`）。`alertmanager.yml` 出货接收端是回环 relay（`127.0.0.1:9095`），部署时替换为实际 pager/聊天通道，凭据不入配置。

安装前用官方工具校验：`promtool check config /etc/apphub/monitoring/prometheus.yml`、`promtool check rules /etc/apphub/monitoring/apphub-alerts.yml`、`amtool check-config /etc/apphub/monitoring/alertmanager.yml`。静态门禁为 `python3 -B tools/check-monitoring-config.py`（规则指标与 API 源码交叉核对、runbook 锚点与 `docs/operations.md` 双向核对、覆盖全部监控信号）。指标含义、未知语义与每条告警的处理步骤/恢复确认见 `docs/operations.md`；结构化日志（ECS，systemd 单元已启用 production profile）同见该文件。

### 未覆盖（如实登记）

- **生产主机本身与物理网络未覆盖（承接 P6-03）**：Linux 实机安装/升级已在隔离 colima Ubuntu 24.04 guest 完成演练（一次 run 全绿 20/20，`docs/evidence/P6/linux-install-upgrade-drill.json`）；首次在生产主机执行仍必须重跑检查器并把逐命令输出留存为证据。
- 监控与告警的**生产主机实机部署**与真实 pager 通道送达未执行：配置静态校验与回环 relay 端到端演练见 P6-04 证据（`docs/evidence/P6/monitor-alert-drill.json`）；备份恢复已在隔离环境完成演练而生产主机实操与正式切换仍待（P6-05/P6-06 已执行；切换按 `docs/cutover.md` 门禁、须维护窗口）；nginx 站点级联调与证书轮换实操；多 Runner 实例与滚动升级策略。

## 验证状态与后续门禁

实测结果保存到 `docs/evidence/`，验收状态以 `acceptance.md` 为准。Java 可启动、Flyway 可迁移或单元测试通过，不等同于安全 API、浏览器联调、Linux 完整部署与恢复已通过。不能据此停止旧入口或导入生产数据。生产部署素材的可复跑门禁为 `python3 -B tools/check-deploy-config.py`（非 0 退出即失败）；P6-03 实机安装/升级演练已在隔离 guest 完成（`docs/evidence/P6/linux-install-upgrade-drill.json`）；生产主机部署仍待运维执行。
