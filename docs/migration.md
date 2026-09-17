# 存量迁移：导出、归属与导入

本文件记录从旧 Express/React 系统向 Spring Boot 系统迁移存量数据的**已实现工具、边界与待办**。设计约束见 [contracts/data-model.md](contracts/data-model.md)「迁移规则」。

## 导出（P2-04）

工具：`tools/legacy-export.ts`（Node 22 直接运行 TypeScript，无额外依赖）。测试：`tools/test_legacy_export.py`。

### 为什么不能"直接抓一遍旧接口"

旧服务的若干 GET 路由**不是读操作**，直接抓取会改变旧系统状态或泄漏秘密。以下事实来自 `server.ts` 源码（行号固定）：

| 路由 | 行 | 行为 | 处理 |
|---|---|---|---|
| `GET /api/projects` | 684 | 调用 `scanProjectsInDir`，会扫描目录并可能播种样例 | **拒绝** |
| `GET /api/projects/activity` | 1087 | 历史为空时**伪造并写入**基线活动记录 | **拒绝** |
| `GET /api/projects/file` | 1135 | 按客户端路径读取任意文件，包含 `.env` | **拒绝** |
| `GET /api/portal/health-probe` | 1063 | 对外发起网络探测 | **拒绝** |
| `GET /api/system/info` | 634 | 仅返回运行元数据 | 允许 |
| `GET /api/deployments` | 818 | 仅读取内存中的部署记录 | 允许 |
| `GET /api/projects/logs` | 1125 | 仅读取指定项目的内存日志 | 允许（需运维给出项目路径） |
| `GET /api/projects/cache-info` | 1203 | 仅统计目录体积 | 允许（需运维给出项目路径） |

所有 `POST`/`PUT`/`DELETE`（含 `/api/projects/seed`、`/api/projects/run`、`/api/terminal/exec`、`/api/ai/explain` 等）一律拒绝。

### 工具的只读保证

- 只用 `GET`，只访问允许清单内的路径；离线清单命中即拒绝（`--endpoint /api/projects` 直接失败）。
- 基址必须是 `http:` 且为 `127.0.0.1`/`localhost`/`::1`，且不得携带凭据、查询串或 fragment。
- 不跟随重定向、只接受运维显式给出的单项目路径参数、允许清单路径不接受额外查询参数。
- 不重启、不停止、不改配置旧服务；除输出目录外不写入任何位置。
- 输出 `legacy-export.json`（原始载荷）与 `legacy-export-manifest.json`（逐端点状态、内容类型、字节数、SHA-256、顶层字段、条目数、截断标记、来源 URL 与时间）。

### 明确的缺口（不是"空"）

`manifest.gaps` 逐条记录只读条件下**无法导出**的区域：项目清单、收藏与标签、门户配置、脚本定义、文件内容。原因是这些只能经由有副作用或会泄漏秘密的路由获得。导入侧据此把这些区域视为**待人工确认**，而不是视为已迁移为空。

### 待运维执行

真实清单需要运维在**明确批准**后对 `127.0.0.1:3000` 运行一次：

```bash
node tools/legacy-export.ts --base-url http://127.0.0.1:3000 --out docs/evidence/P2/legacy-export
```

本阶段**未执行**该次真实导出：旧服务属于不可擅动的共享进程，需先获得切换授权。工具本身已用本地 mock 旧服务验证（4 项测试），证明它只发 GET、从不请求有副作用的项目路由、并正确拒绝越界目标。

## 导入（P2-05）

导入格式为版本化 JSON 包，由 ADMIN 显式提供归属映射后导入：

- **dry-run 优先**：`POST /api/v1/admin/imports/preview` 只解析与校验，不落库；返回 `valid`、逐类计数与问题列表。
- **root 与归属映射**：包内路径不得扩大服务器允许目录；项目归属由 ADMIN 指定（`rootMappings`），不自动推断。
- **枚举映射**：旧 `development`/`staging`/`production` → `DEVELOPMENT`/`STAGING`/`PRODUCTION`；`dev`/`staging`/`prod` 仅作展示缩写。旧 docker 条目必须人工确认环境与受控脚本意图，不允许猜测为 `CONTAINER` 发布。
- **幂等批次**：以导出包摘要作为 `legacy_imports.source_digest` 唯一键；同摘要重跑返回原批次而不重复写入，失败可用 `resumeAfter` 续跑。
- **引用与重复校验**：逐条校验来源 ID、路径摘要、被引用对象是否已映射；冲突逐项报告。
- **仅作档案**：导入记录写入 `legacy_records`，其 `verified` 由数据库约束恒为 `false`，不能充当可回滚制品、健康状态或真实历史。

## 归属与不可恢复声明（P2-06）

- 旧记录一律标记 `legacy-unverified`，不可回滚；旧 PID 需重新核验后才可用于进程处置。
- 旧系统仅存在于内存的历史（如未被读取过的活动与日志）**不可恢复**，不通过伪造补齐。
- 原全局收藏必须由 ADMIN 确认归属用户后才可写入；无法确认归属的条目只登记为待确认。
- 原始导出文件只读保存，不重写、不裁剪，不据此制造制品、健康或历史。

## 对账（P2-07）

- 导入后按记录数、关键字段、ID 映射、权限与摘要做**只读**对比，结果写入 `read-only-reconciliation.json`。
- 冲突与差异逐项处置；未确认差异不得切换。
- 切换期间**无双写**：旧系统一旦产生新写入，必须先处理新数据再决定回退。

## 实施状态

| 项 | 状态 |
|---|---|
| 只读导出工具与其测试 | 已实现并通过 4 项测试 |
| 真实旧服务导出 | 已于 2026-09-17 获准执行（只读、仅允许清单 2 个 GET；P2-04 登记 passed-automated，原件 `docs/evidence/P2/legacy-export/`） |
| 导入器（`/admin/imports/preview` 与 `/admin/imports`） | 已实现并登记（P2-05：版本化包格式 v1、preview 只解析不落库、`source_digest` 幂等批次与 `resumeAfter` 续跑、包目录未配置时全部拒绝；演练记录 `docs/evidence/P2/import-dry-run.json`、测试证据 `docs/evidence/P2/import-idempotency-tests.xml`） |
| 归属映射与对账 | 已实现（ADMIN 显式 `rootMappings`，不自动推断；隔离导入的只读对账已执行并登记 P2-07，证据 `docs/evidence/P2/read-only-reconciliation.json`）；真实存量对账待真实导入与维护窗口进行（P2-04 真实导出已于 2026-09-17 执行） |
