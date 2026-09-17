# AppHub 统一开发平台

[![apphub CI](https://github.com/dgjin/AppHub/actions/workflows/ci.yml/badge.svg)](https://github.com/dgjin/AppHub/actions/workflows/ci.yml)

AppHub 是一个本机优先的统一开发平台：登记本机项目、以受控方式执行脚本与发布、由独立的低权限 Runner 完成切换与真实健康探测，并通过统一应用门户展示与互动。

本仓库是旧 Express/React 单体的迁移交付：后端为 **Java 21 + Spring Boot + MySQL**（按冻结的 P0–P7 阶段逐段推进、逐门禁以证据验收），前端保留 React + Vite 并完全切换到同源 `/api/v1` 契约，不再依赖旧 Express 服务。

> **门禁状态以 [docs/acceptance.md](docs/acceptance.md) 为唯一权威**；任何"通过"都必须有 `docs/evidence/` 中的对应证据。工作计划、边界与验证命令见 [AGENTS.md](AGENTS.md)。

## 核心能力

- **项目与元数据**：根目录登记（白名单校验）、项目登记、标签与收藏、受控文件与 README 查看。
- **脚本与配置版本**：脚本身份与不可变版本分离；配置版本只关联确切秘密版本（keep / replace / delete），`.env` 明文永不进入接口。
- **受控执行**：任务以幂等键提交（202），Runner 以 MySQL 短事务 `SELECT … FOR UPDATE SKIP LOCKED` 领取租约，冻结脚本/配置/秘密版本，心跳与写回按 owner + generation 条件更新。
- **发布、回滚与清理**：构建产物为不可变 release（摘要校验），短停切换仅在一次真实健康探测通过后移动活动指针（CAS）；回滚复用已校验制品，不重建、不恢复业务库数据；清理先生成不可变计划再携 `planId + version` 确认。
- **应用门户**：项目应用与手工登记应用统一展示；手工应用支持图标三态（自动抓取 favicon / 自定义 URL / 上传图片，类型与魔数校验）；访问记录只追加、点赞幂等，全部持久化于 `portal_custom_apps` / `portal_app_visits` / `portal_app_likes`。
- **审计与观测**：审计事件（脱敏、可关联 traceId）、结构化日志（ECS JSON）、Prometheus 指标（`/actuator/prometheus`，对端白名单）与 15 条告警规则。
- **只读 AI 说明**：服务端派生脱敏上下文（用户/项目配额、超时、失败关闭），输出不可信、永不自动执行。

## 技术栈

| 层 | 技术 |
| --- | --- |
| 前端 | React 19 · Vite 6 · TypeScript 5.8 · Tailwind CSS 4 |
| 后端 | Java 21 · Spring Boot 4.0.8 · Maven 三模块（apphub-core / apphub-api / apphub-runner） |
| 数据库 | MySQL 8.4 LTS · Flyway 单调迁移（V1–V6，已应用迁移不改写） |
| 测试 | JUnit + Testcontainers 2.0.5（真 MySQL 8.4）· vitest · Playwright（真实 chromium） |
| 部署与监控 | systemd 加固单元 · nginx（TLS/SPA）· Prometheus + Alertmanager |

## 仓库结构

```
apphub/
├── src/                  # React 前端（控制台、应用门户、AI 面板）
├── e2e/                  # Playwright 冒烟用例
├── backend/
│   ├── apphub-core/      # 领域模型、迁移、策略与可复用原语（租约/恢复/日志/秘密/制品）
│   ├── apphub-api/       # Spring MVC 控制器、服务、鉴权编排与契约 DTO
│   └── apphub-runner/    # 独立低权限执行进程（裸 JDBC + core 原语）
├── deploy/               # systemd / nginx / 监控 / SQL 授权 / 环境模板 / 安装升级脚本
├── docs/                 # 契约、验收、架构、手册、证据链、架构图（见下方文档索引）
├── tools/                # CI 门禁、证据采集、安全扫描、备份/演练与契约工具
└── .github/workflows/    # CI 必需门禁（apphub CI）
```

## 契约优先

改动任何对外行为前，先改契约文件再对齐实现：

- [docs/contracts/openapi.yaml](docs/contracts/openapi.yaml) — HTTP API（OpenAPI）
- [docs/contracts/http-api.md](docs/contracts/http-api.md) — 端点语义与错误约定
- [docs/contracts/data-model.md](docs/contracts/data-model.md) — 数据模型与表约束

约定：对外 ID 一律十进制字符串；时间 UTC（`DATETIME(6)` / `Instant`）；错误用 Problem Details；可编辑聚合用强 `If-Match`；哈希对外 `sha256:<hex>`、库内裸小写十六进制。

## 快速开始（本地开发）

### 前置要求

- JDK 21（后端构建与运行）
- Node.js 20+（前端；`npm install` 见下）
- Docker（后端集成测试经 Testcontainers 启动真 MySQL 8.4；**缺少 Docker 必须失败，不会静默跳过**）
- MySQL 8.4 实例（本地开发建议隔离实例，例如 `127.0.0.1:33306`；不要使用共享库）

### 数据库

准备 MySQL 8.4 与库 `apphub`，以及 API/Runner 的最小权限账户（SQL 模板见 [deploy/sql/](deploy/sql/)）。开发环境 Flyway 默认开启，**API 启动时会自动应用迁移**；生产环境 Flyway 关闭，迁移只由 `SchemaMigrator` 以独立迁移账户执行（见 [docs/deployment.md](docs/deployment.md)）。

### 启动后端

```bash
# 构建（跳过测试）
./backend/mvnw -B -ntp -f backend/pom.xml package -DskipTests

# 启动 API（默认 127.0.0.1:8081；所有未配置的能力按失败关闭设计拒绝操作）
APPHUB_DB_URL='jdbc:mysql://127.0.0.1:33306/apphub?connectionTimeZone=UTC' \
APPHUB_DB_USERNAME=apphub_api APPHUB_DB_PASSWORD='<password>' \
java -jar backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar

# 启动 Runner（独立进程；只装配裸 JDBC + core 原语，不创建 Web 或账户 Bean）
APPHUB_DB_URL='jdbc:mysql://127.0.0.1:33306/apphub?connectionTimeZone=UTC' \
APPHUB_DB_USERNAME=apphub_runner APPHUB_DB_PASSWORD='<password>' \
java -jar backend/apphub-runner/target/apphub-runner-0.1.0-SNAPSHOT.jar
```

完整环境变量清单与生产单元见 [deploy/env/](deploy/env/) 模板（秘密只存在于 `*.secrets.env`，模板零秘密）。

### 启动前端

```bash
npm install
npm run dev        # http://localhost:5173；/api/v1 同源代理到 127.0.0.1:8081
```

代理目标可用 `APPHUB_API_PROXY_TARGET` 覆盖（例如 CI 隔离栈）。浏览器只调用相对 `/api/v1` 路径，API 侧不开放 CORS。

## 测试与验证

以下命令均在本仓库真实运行过；本机精确复现命令（含 Colima 环境变量）见 [AGENTS.md](AGENTS.md)。

```bash
# 后端全量回归（真 MySQL 8.4 + Testcontainers，需要 Docker）
./backend/mvnw -B -ntp -f backend/pom.xml test

# 前端单测与类型检查
npm run test
npm run lint

# 契约与工具回归（tools 测试的依赖清单见 tools/requirements-verification.txt）
python3 -B tools/check-openapi.py
npx --yes @redocly/cli@2.52.1 lint docs/contracts/openapi.yaml --format=stylish
python3 -B -m unittest discover -s tools -p 'test_*.py'

# 分项证据采集（按 suite 精确筛选，计数不一致或缺少请求的 suite 会拒绝生成通过结论）
python3 tools/collect-test-evidence.py <surefire-reports-dir> \
  --output docs/evidence/P<N>/<name>.xml --environment "<平台/Java/MySQL>" \
  --suite <fully.qualified.TestClass>
```

浏览器 E2E 使用 Playwright 对隔离栈（`mysql:8.4` 容器 + API jar + vite dev）运行，栈的声明与种子脚本见 [tools/ci-e2e-stack.py](tools/ci-e2e-stack.py) 与 [tools/ci-e2e-seed.py](tools/ci-e2e-seed.py)。

## CI

[.github/workflows/ci.yml](.github/workflows/ci.yml) 是必需门禁，五个 job 缺一不可：

- `backend` — Docker preflight（失败关闭）→ 后端全量回归 → 精确计数校验（零跳过、必需 suite 全在）
- `frontend` — `npm ci` → `tsc` → vitest → 构建与产物断言
- `contracts` — tools 单测 → `check-openapi.py` → Redocly（固定版本）
- `e2e` — 隔离栈 + 种子化真实 chromium 用例
- `gate` — 汇总并拒绝任何未恰好为 `success` 的必需 job

计数与断言由 [tools/verify-ci-gates.py](tools/verify-ci-gates.py) 在每次运行内复核；缺失 Docker 或计数漂移一律失败，绝不会静默跳过集成测试。

## 文档索引

| 文档 | 内容 |
| --- | --- |
| [docs/acceptance.md](docs/acceptance.md) | 验收门禁（唯一权威，状态以证据为准） |
| [docs/architecture.md](docs/architecture.md) | 架构与实现基线（信任边界、权限、契约、执行模型） |
| [docs/database.md](docs/database.md) | 数据模型与迁移纪律 |
| [docs/deployment.md](docs/deployment.md) | 生产部署、安装与升级 |
| [docs/operations.md](docs/operations.md) | 运维手册（告警 Runbook、日志与指标） |
| [docs/backup-restore.md](docs/backup-restore.md) | 备份、恢复与密钥托管 |
| [docs/migration.md](docs/migration.md) / [docs/cutover.md](docs/cutover.md) | 旧系统迁移与切换计划（含前置门禁） |
| [docs/runner-recovery.md](docs/runner-recovery.md) | Runner 失联与恢复语义 |
| [docs/known-limitations.md](docs/known-limitations.md) | 已知限制与一期外能力边界 |
| [docs/handoff.md](docs/handoff.md) | 交接：当前状态与下一步 |
| [docs/manual/](docs/manual/) | 用户操作手册、部署手册、仓库说明、功能架构说明 |
| [docs/diagrams/](docs/diagrams/) | 功能架构图与调用关系图（可探索 HTML，含明暗主题） |
| [docs/evidence/](docs/evidence/) | P0–P7 分阶段测试证据（每个文件带原始 SHA-256） |

## 安全边界与已知限制（如实声明）

- 一期为**同机、受信项目、多用户**；LOCAL_PROCESS 低权限进程**不是**恶意租户沙箱，不宣称抵御宿主 root，也不支持多租户/多主机。
- 一期仅实现 **LOCAL_PROCESS** 制品发布；`CONTAINER` 为扩展枚举，请求会被明确拒绝（`400 UNSUPPORTED_DRIVER`）。无交互式终端、无自动 git 推送部署、无蓝绿零停机。
- 未配置的能力一律**失败关闭**（拒绝操作而非放行）：秘密目录、日志目录、根目录白名单、AI 密钥等。
- 回滚不恢复应用数据与数据库 schema（Flyway 只向前）；`legacy-unverified` 的旧记录不可回滚。
- 完整清单见 [docs/known-limitations.md](docs/known-limitations.md)。
