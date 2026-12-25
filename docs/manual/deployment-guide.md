# AppHub 部署手册

本手册覆盖 AppHub 的三种运行环境：**本地开发**、**隔离演练栈**、**生产 Linux 部署（systemd + nginx + 隔离 MySQL）**。

**文档关系与边界**

- 本文是部署操作的**整理版手册**；工程权威为 `docs/deployment.md`（开发部署与验证）与 `deploy/README.md`（部署素材说明），如本文与二者有出入，以工程文档与 `deploy/` 素材为准。
- **状态如实声明**：`deploy/` 素材已通过静态校验（`tools/check-deploy-config.py`、`tools/check-monitoring-config.py`），**Linux 实机安装/升级演练已在隔离 guest 完成**（P6-03 passed-automated，一次 run 全绿 20/20，见 `docs/evidence/P6/linux-install-upgrade-drill.json`；素材与脚本按演练修复回流）。生产主机首次执行仍必须逐条核对本手册并保留完整输出。
- **隔离边界（始终有效）**：不停止、不接管旧 `127.0.0.1:3000` 服务；不连接共享 MySQL `:3306`；开发/演练数据库均为隔离实例（独立端口、独立账户、独立卷）。正式切换、停止旧服务、隔离旧写入口必须获得明确授权。

---

## 1. 部署总览

```mermaid
flowchart LR
  subgraph BUILD[构建]
    M[backend/mvnw package\napphub-api.jar + apphub-runner.jar] --> R1[release 暂存]
    N[npm ci && vite build\ndist/] --> R1
    R1 --> PF[apphub-preflight.sh\n校验和/版本/Java21/迁移入口]
  end
  subgraph DB[数据库供给]
    P[apphub-provision-db.sh] --> A1[apphub_migrate 账户]
    P --> A2[apphub_api 账户]
    P --> A3[apphub_runner 账户]
    A1 --> MIG[SchemaMigrator migrate/validate\n（Flyway 只向前）]
  end
  subgraph HOST[生产主机 Linux]
    INS[apphub-install.sh\n账户/目录/发布冻结/单元安装] --> ENV[手工：env 占位/TLS/Runner 注册]
    ENV --> SV[systemctl enable --now\napphub-api + apphub-runner]
    SV --> NG[nginx TLS 同源入口\n/api/v1 → 127.0.0.1:8081]
    SV --> MON[Prometheus + Alertmanager\n仅回环抓取 /actuator]
  end
  UP[apphub-upgrade.sh\n6 步失败关闭] -.-> HOST
```

三种环境对照：

| 环境 | 数据库 | API 端口 | 前端 | 用途 |
|---|---|---|---|---|
| 本地开发 | Colima 容器 `apphub-dev-mysql` @ `127.0.0.1:33306` | 8081 | Vite dev（同源代理） | 日常开发与测试 |
| 隔离演练栈 | 容器 `apphub-p702-mysql` @ `127.0.0.1:33311` | 8088 | Vite @ 5181 | 试运行/观察窗（`tools/trial-observation.py`） |
| 生产（Linux） | 主机 MySQL 8.4 隔离实例 | 127.0.0.1:8081 | nginx TLS 入口 | 正式服务 |

---

## 2. 环境与前置条件

**版本钉住（不得擅自更换）**

| 组件 | 版本 |
|---|---|
| Java | 21（本仓库固定于 `.tools/java21`；宿主 JDK 17/25 不能替代 Java 21 做运行验证） |
| Spring Boot | 4.0.8 |
| Maven | Wrapper 3.9.12（`backend/mvnw`） |
| MySQL | 8.4（开发与演练用 `mysql:8.4` 容器；生产需 8.4 LTS 实例） |
| Node.js | 与 `package.json` / `package-lock.json` 匹配（前端构建与 E2E） |
| Docker | 隔离 Colima profile `apphub`（socket：`$HOME/.colima/apphub/docker.sock`）；Testcontainers 集成测试必需 |

**生产主机额外要求**：启用 systemd 的 Linux、Java 21 位于 `/usr/bin/java`（发行版路径不同须同步改单元 `ExecStart`）、root 权限、TLS 证书（`fullchain.pem` + `privkey.pem`）。

---

## 3. 本地开发环境部署

### 3.1 工具链准备

```sh
export JAVA_HOME="$PWD/.tools/java21"
export PATH="$JAVA_HOME/bin:$PATH"
unset DOCKER_CONTEXT
export DOCKER_HOST="unix://$HOME/.colima/apphub/docker.sock"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
java -version        # 必须是 21
```

> 常见陷阱：Shell 中已有 JAVA_HOME 指向 Java 17/25 时，构建出的产物可编译于 21 但**运行栈组件会因 class 版本不符秒退**。任何启动 API/Runner 的命令都必须显式导出上述 JAVA_HOME。

### 3.2 开发数据库

```sh
python3 tools/dev-db.py
```

- 只操作隔离 Docker socket、容器 `apphub-dev-mysql` 与独立卷 `apphub-dev-mysql-data`，仅发布 `127.0.0.1:33306`。
- 脚本生成独立随机数据库与**引导管理员口令**；已有未知卷、端口冲突或凭据丢失时**拒绝重置**（保留现场），不会误删既有数据。
- 开发环境允许 API 启动时由 Flyway 迁移专属开发 schema；生产必须改为独立迁移账户（见第 4 节）。

### 3.3 构建

```sh
./backend/mvnw -B -ntp -f backend/pom.xml verify
```

- 数据库集成测试使用真 MySQL 8.4 Testcontainers，**缺 Docker 必须失败而不是跳过**（不得用 H2、`disabledWithoutDocker` 或跳过测试伪造通过）。
- 隔离虚拟机无法直连 Docker Hub 时，用 `tools/pull-image.py` 经宿主代理拉取镜像（记录实际 image ID，不得冒充上游 digest）。

### 3.4 启动 API

```sh
set -a
. .local/api.env          # 开发环境变量（含数据库凭据、允许根等）
set +a
"$JAVA_HOME/bin/java" -jar backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar
```

- API 只监听 `127.0.0.1:8081`；前端通过同源代理 `/api/v1` 访问。
- 首次空库启动由 `APPHUB_BOOTSTRAP_ADMIN_PASSWORD` 创建引导管理员；**已有用户时不重设密码**。初始化完成后再次启动前请 `unset APPHUB_BOOTSTRAP_ADMIN_PASSWORD`，不向长期进程传入引导密钥。
- 登录需先获取 `/api/v1/auth/csrf` 并携带 CSRF（前端已自动处理；排查集成问题**不得以关闭 CSRF 为手段**）。

### 3.5 启动前端

```sh
npm ci
npm run dev                # Vite dev server，/api/v1 代理到 127.0.0.1:8081
```

生产形态前端为静态构建：`npm run build` → `dist/`（由 nginx 托管）。

### 3.6 关键环境变量与失败关闭语义

| 变量 | 语义 |
|---|---|
| `APPHUB_ALLOWED_ROOT_BASES` | 逗号分隔的**允许根基准目录**白名单；**空值 = 一律拒绝登记**（403 `ROOT_NOT_APPROVED`）。只有真实路径位于这些目录内的目录才能登记为 project root；注册用真实路径（跟随符号链接）判断归属，拒绝重复与父子嵌套。 |
| `APPHUB_AI_API_KEY` / `APPHUB_AI_BASE_URL` / `APPHUB_AI_MODEL` / `APPHUB_AI_PROTOCOL` | AI 说明端点配置（协议支持 `gemini`（默认）与 `openai`）；**未配置即 503 失败关闭**。密钥只存在于 API 组件内。 |
| `APPHUB_SECRET_MASTER_KEY` | 秘密存储主密钥（独立 OS 保护位置，不进仓库/DB/镜像/日志；丢失将使已存秘密版本不可读、相关回滚被拒）。 |
| `APPHUB_LOG_CURSOR_KEY` | 日志游标签名密钥。 |

配置通过 `@ConfigurationProperties` 记录类型 + 构造器绑定；新增配置一律**失败关闭**（未配置则拒绝操作而非放行）。

### 3.7 隔离演练栈（试运行/观察窗）

`tools/trial-observation.py` 提供单进程驱动：`up`（起栈：MySQL 容器 + API 8088 + web 5181 + AI 桩 + 部署目标 8091）、`drill`（演练）、`observe`（观察窗）、`evidence`（证据）与 `run`（一次串行执行）。

运维约束（已踩过的坑）：

- AI 桩运行在**驱动进程内**，脚本进程退出即消失（AI 面板回到 fail-closed）；
- 登录限速 10 次/60 秒且**跨阶段累计**，因此分步执行需在同一进程内驱动，或复用会话；
- 随机凭据写入 `.local/p702-trial/creds.env`（0600，**只写一次永不覆盖**——不要修改或删除它，否则重建栈时 bootstrap 会因密钥被覆盖缺失而失败）。

---

## 4. 生产部署（Linux）

### 4.1 主机、账户与目录

- 系统账户：组 `apphub`；`apphub-api`、`apphub-runner` 为 `--system`、`nologin`、无 home 的独立身份；**互不继承凭据与目录写权**，Runner 不挂 Docker socket。
- 环境文件由 systemd（root）在启动时读取并注入；服务用户本身不读 `/etc/apphub`（目录 0750，文件 0600）。
- 目录与权限（`apphub-install.sh` 创建，与单元 `ReadWritePaths` 一一对应）：

| 路径 | 所有者 | 模式 | 用途 |
|---|---|---|---|
| `/opt/apphub/releases/<version>` | root:root | 0555 只读 | 冻结发布（api/runner jar + web/ + VERSION + SHA256SUMS） |
| `/opt/apphub/current` | root:root | 符号链接 | 原子切换的活动发布（`mv -T`） |
| `/etc/apphub/*.env`、`*.secrets.env` | root:root | 0600 | 非秘密环境与秘密文件 |
| `/var/lib/apphub/logs` | apphub-runner:apphub | 2750 setgid | 任务日志（Runner 写，API 组内只读） |
| `/var/lib/apphub/artifacts` | apphub-runner:apphub | 0750 | 已验证制品（Runner 写） |
| `/var/lib/apphub/workspace` | apphub-runner:apphub | 0750 | Runner 构建工作区 |
| `/var/lib/apphub/configs` | apphub-api:apphub | 0750 | 不可变配置快照（API 写） |
| `/var/lib/apphub/secrets` | apphub-api:apphub | 0700 | 加密秘密版本（与主密钥分离） |
| `/var/lib/apphub/imports` | root:apphub | 0750 | 运维导入包（API 只读） |

### 4.2 数据库账户与授权

`deploy/sql/grants.sql.template` 定义三账户按表授权：

| 账户 | 权限 |
|---|---|
| `apphub_migrate` | `ALL PRIVILEGES ON apphub.*`；仅被 `SchemaMigrator` 使用；API/Runner 不继承迁移凭据 |
| `apphub_api` | 全表 SELECT + 按表 DML，无 DDL；六张触发器不可变表与 `audit_events` 仅 SELECT+INSERT；`releases`/`service_instances`/`runner_instances` 只读 |
| `apphub_runner` | 仅任务循环、执行期复核与根目录扫描触及的 13 张表；写白名单（`execution_jobs`、`deployment_targets`、`deployments`、`service_instances`、`projects`、`releases` 等）；无 DELETE；不读配置/秘密表 |

> **缺口与修复（P6-06 登记、P6-03 修复）**：MySQL 在空 schema 上拒绝表级 `GRANT`（ERROR 1146）。生产 provisioning 必须**两阶段**：先建库+三账户+`GRANT ALL ... TO apphub_migrate`，首次迁移落地全部表后再逐字应用完整授权模板。`deploy/bin/apphub-provision-db.sh` 已实现两阶段（`--bootstrap-only` bootstrap / `--grants-only` 收紧授权，无模式标志时按 schema 状态自动衔接）；空 schema 上直接应用表级授权会被拒绝（fail-closed）。
>
> 授权随写路径演进：新增写路径必须同步模板并通过 `tools/check-deploy-config.py`（含 runner 源码 SQL 表引用交叉校验）。

### 4.3 构建产物

在构建机（或本机）产出：

```sh
# 后端（Java 21）
./backend/mvnw -B -ntp -f backend/pom.xml package -DskipTests
# → backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar
#   backend/apphub-runner/target/apphub-runner-0.1.0-SNAPSHOT.jar

# 前端
npm ci && npm run build          # → dist/
```

发布目录布局：`apphub-api.jar`、`apphub-runner.jar`（**固定文件名**）、`web/`、`VERSION`、`SHA256SUMS`（preflight 会逐条重算校验）。

### 4.4 首次安装步骤

```sh
# 1) 数据库账户与秘密（root；管理员凭据经 MySQL option file，勿置于命令行）
sudo deploy/bin/apphub-provision-db.sh --admin-defaults-file /root/.my.cnf --bootstrap-only
#    空 schema 上只建库+三账户+schema 级迁移授权；随后用 4.6 节命令执行首次迁移
#    落地全部表，再 sudo deploy/bin/apphub-provision-db.sh --grants-only 按表收紧（见 4.2）

# 2) 安装（root）
sudo deploy/bin/apphub-install.sh \
  --api-jar backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar \
  --runner-jar backend/apphub-runner/target/apphub-runner-0.1.0-SNAPSHOT.jar \
  --web-dir dist
```

安装脚本**做且只做**：系统账户与目录、发布冻结（暂存 → `apphub-preflight.sh` 校验 → 只读化）、`current` 首次指向、systemd 单元安装与环境模板落位。**不写秘密、不启动服务。**

随后手工步骤（逐条核对）：

1. 编辑 `/etc/apphub/api.env`（`__REPLACE...__` 占位：`APPHUB_ALLOWED_ROOT_BASES` 等）与 `/etc/apphub/runner.env`（`APPHUB_RUNNER_IDENTITY`）。
2. 注册 Runner 实例行（租约外键要求；`identity` 必须与上一步一致）：
   ```sh
   identity=...   # 与 APPHUB_RUNNER_IDENTITY 相同
   sed "s/__RUNNER_IDENTITY__/$identity/" deploy/sql/runner-registration.sql.template \
     | mysql --defaults-extra-file=/root/.my.cnf apphub
   ```
3. TLS：证书放到 `/etc/ssl/apphub/fullchain.pem` 与 `privkey.pem`；按 `deploy/nginx/apphub.conf` 替换域名后启用（80 → 301；443 托管静态 + `/api/v1/` 反代 `127.0.0.1:8081`；`/actuator/` 显式 404）。
4. 启动：`sudo systemctl enable --now apphub-api apphub-runner`。首次空库启动创建引导管理员，口令由 provision 打印一次并暂存 `/etc/apphub/.bootstrap-admin-password`，**记录后删除该行与该文件**。
5. 验证：`curl -s http://127.0.0.1:8081/actuator/health`（匿名可达，仅返回 UP/DOWN）。

### 4.5 环境与秘密约定

- 全部秘密由 provision 生成（`openssl rand` / `/dev/urandom`），仅存 `/etc/apphub/*.secrets.env`（0600 root:root）；模板只含空值或 `__REPLACE...__` 占位，**仓库内不含任何秘密**（检查器扫描兜底）。
- 轮换：重跑 `apphub-provision-db.sh --force`（重建三账户并轮换生成值；已有文件默认拒绝覆盖）。
- `APPHUB_SECRET_MASTER_KEY` 必须与数据库备份**一起受控保管**（丢失将使已存秘密版本不可读，pin 它们的回滚被拒）。

### 4.6 升级

`deploy/bin/apphub-upgrade.sh`，顺序固定、每步失败关闭：

1. 新发布暂存并由 `apphub-preflight.sh` 校验；
2. **停服前**用当前运行 JAR 的 SchemaMigrator `validate` 对照数据库（旧 JAR 看不到新迁移——失败即真实漂移，拒绝继续、不动服务）；
3. 先停 Runner，再停 API；
4. 用新 JAR 执行 SchemaMigrator `migrate`（Flyway **只向前**，无自动回滚）；
5. 冻结新发布、原子切换 `current`；
6. 启动 API 并轮询 `/actuator/health` 最多 60 秒，UP 后启动 Runner。

失败语义：迁移失败或健康门未过时**服务保持停止，不自动回滚**（schema 已向前，代码回退须先做兼容性评审）。诊断：

```sh
journalctl -u apphub-api        # 或 apphub-runner
set -a; . /etc/apphub/migrate.secrets.env; set +a
java -Dloader.main=dev.apphub.core.SchemaMigrator \
  -cp /opt/apphub/current/apphub-api.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher validate   # 或 migrate
```

### 4.7 监控与告警

- 三份配置文件装到目标主机同一目录（示例 `/etc/apphub/monitoring/`）：`prometheus.yml`（采集+告警求值）、`apphub-alerts.yml`（15 条规则）、`alertmanager.yml`（路由/抑制；出货接收端为回环 relay `127.0.0.1:9095`，**部署时替换为实际通道**，凭据不入配置）。
- 采集只走回环：API 只绑定 127.0.0.1:8081、nginx 对 `/actuator/` 恒 404；collector 必须与 API 同主机直连回环。容器化/远程 collector 需把来源字面 IP 加入 `APPHUB_SECURITY_METRICS_ALLOW`（仅字面 IP，名字/网段/通配启动即拒）。
- 安装前校验：`promtool check config ...`、`promtool check rules ...`、`amtool check-config ...`；静态门禁：`python3 -B tools/check-monitoring-config.py`。
- 指标含义、未知语义与每条告警的处理/恢复步骤见 `docs/operations.md`（Runbook）。

### 4.8 备份与恢复

- 工具：`tools/apphub-backup.py`（`create` / `verify` / `restore` / `prune`，仅标准库；密码经 `MYSQL_PWD`，不入 argv/清单/证据）。
- 一致性顺序契约（见 `docs/backup-restore.md`）：先 `mysqldump --single-transaction`（T0）→ 引用查询（T1）→ 归档受控目录（T2）；反向顺序会产生"行在文件不在"缺口。
- **密钥分离**：`APPHUB_SECRET_MASTER_KEY`、`APPHUB_LOG_CURSOR_KEY` 永不属于备份集，需离线托管（escrow）。
- 恢复流程与缺口后果矩阵见 `docs/backup-restore.md` 第 9–10 节；隔离 Linux 全量恢复演练（毁灭 → 恢复 → 对账 → 复服务）由 `tools/restore-drill.py` 真实执行过（P6-06），RTO 实测读数：服务恢复 38s、对账 33s。恢复演练中 Runner 启动会将在飞任务冻结为 UNKNOWN（`LEASE_EXPIRED`），绝不盲目重跑。

### 4.9 回滚边界（制品 vs 数据/schema）

- 应用回滚（平台能力）：恢复确切 release 的字节（重验摘要）、它 pin 定的脚本/config/秘密版本，最后经真实健康门移动活动指针。缺失/为空/被篡改 → 在**旧实例分毫未动之前**拒绝（`ARTIFACT_MISSING` / `ARTIFACT_DIGEST_MISMATCH`）。
- 回滚**不恢复**应用数据与数据库 schema（Flyway 无 down migration）；执行前须人工确认旧版本兼容当前 schema/数据。
- 制品默认永久保留：无删除 API、无自动 GC；写入侧受 5 GiB 配额约束（`APPHUB_RUNNER_ARTIFACT_QUOTA_BYTES`），超额发布被拒（`ARTIFACT_QUOTA_EXCEEDED`）。人工删除制品是破坏性操作，须先确认无活动 release 与进行中的发布/回滚。
- 孤儿文件与损坏制品的人工只读对账步骤（SQL + `find`）见 `docs/deployment.md`「孤儿文件与损坏制品的对账」。

---

## 5. 验证与复现命令

**后端全量回归（真 MySQL 8.4 Testcontainers，缺 Docker 必须失败）**

```sh
env -u DOCKER_CONTEXT \
  JAVA_HOME="$PWD/.tools/java21" PATH="$PWD/.tools/java21/bin:$PATH" \
  DOCKER_HOST="unix://$HOME/.colima/apphub/docker.sock" \
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
  ./backend/mvnw -B -ntp -f backend/pom.xml test
```

**契约与工具回归**

```sh
.tools/contract-venv/bin/python -B -m unittest discover -s tools -p 'test_*.py'
python3 -B tools/check-openapi.py
npx --yes @redocly/cli@2.52.1 lint docs/contracts/openapi.yaml --format=stylish
```

**部署/监控素材静态门禁**

```sh
python3 -B tools/check-deploy-config.py       # deploy/ 结构与授权规则（非 0 退出即失败）
python3 -B tools/check-monitoring-config.py   # 监控规则与源码交叉核对
```

**证据采集（按 suite 精确筛选，计数不一致即拒绝生成通过结论）**

```sh
python3 tools/collect-test-evidence.py backend/apphub-core/target/surefire-reports \
  --output docs/evidence/P3/<name>.xml --environment "<平台/Java/MySQL>" \
  --suite dev.apphub.core.execution.JobLeaseServiceMySqlTest

npm run test:evidence
python3 tools/collect-test-evidence.py .local/vitest-junit \
  --output docs/evidence/P5/frontend-api-contract-tests.xml \
  --environment "<平台/Node/vitest>" \
  --suite src/api/client.test.ts --suite src/api/endpoints.test.ts \
  --suite src/api/session.test.ts --suite src/api/legacy-api-guard.test.ts
```

---

## 6. 故障速查

| 症状 | 排查 |
|---|---|
| API 启动即退（`UnsupportedClassVersionError`） | JAVA_HOME 指向了非 Java 21；显式导出 `.tools/java21` |
| 启动报缺表/迁移校验失败 | schema 与 JAR 期望不一致：用对应 JAR 的 SchemaMigrator `validate`；不要手改已应用迁移 |
| 登记根目录 403 `ROOT_NOT_APPROVED` | `APPHUB_ALLOWED_ROOT_BASES` 未包含该路径（空值=全拒）；改配置后重启 API |
| 登记根目录 409 `ROOT_OVERLAP` | 与既有根重复或父子嵌套（含禁用根）；换路径或先处理既有根 |
| 发布被拒 `TARGET_BUSY` | 目标有进行中的发布/租约；等待终态或在“无法确认”时按 `docs/runner-recovery.md` 裁决 |
| 回滚被拒 `ARTIFACT_MISSING` / `SECRET_VERSION_UNAVAILABLE` | 保留制品或密钥版本缺失 → 按 4.9 处理，不伪造替代值 |
| 健康一直 `UNKNOWN` | 观测过期（> 时效窗口）或探针未成功；先确认实例身份与真实进程，再重新提交健康检查 |
| Runner 心跳中断 | 检查 systemd 单元、数据库连通性、Runner 账户授权面是否随迁移演进；重启后启动对账会冻结失租任务 |
| 磁盘告警（阈值 0.85） | 停止新增构建/发布，保护在用版本；按保留策略人工清理（无自动 GC），必要时先备份 |
| 任务长时间 `QUEUED` | 确认 Runner 进程与心跳、`runner_instances` 注册行、Runner 数据库授权是否最新 |

---

## 7. 未覆盖与已知缺口（如实登记）

1. **生产主机本身与物理网络未覆盖（承接 P6-03）**：Linux 实机安装/升级已在隔离 colima Ubuntu 24.04 guest 完成演练（一次 run 全绿 20/20，见 `docs/evidence/P6/linux-install-upgrade-drill.json`）；首次在生产主机执行仍必须重跑检查器并把逐命令输出留存为证据。
2. **provision 两阶段（已修复，P6-03 验证）**：空库上表级 GRANT 会报 1146（见 4.2）；`apphub-provision-db.sh` 已两阶段化（`--bootstrap-only`→迁移→`--grants-only`），空 schema 上拒绝直接收紧授权。
3. **监控的生产主机实机部署与真实 pager 送达未执行**：配置静态校验与回环 relay 端到端演练已完成（P6-04）；`alertmanager.yml` 接收端仍是回环 relay。
4. **备份恢复**：异地/离线副本、MySQL binlog 时点恢复、备份集静态加密未实现（依赖目录权限与介质托管）。
5. **多 Runner 实例与滚动升级策略**：未覆盖（一期为单 Runner 目标互斥模型）。
6. **容器制品发布**：一期仅 `LOCAL_PROCESS`；`CONTAINER` 请求被明确拒绝。
