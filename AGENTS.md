# apphub 工作约定（任何 agent 会话必读）

本项目是把旧的 Express/React 单体迁移为 **Java 21 + Spring Boot + MySQL** 后端，按冻结的 **P0–P7** 阶段逐段推进。本文件是长期有效的工作约定；当前进度见 `docs/handoff.md`。

## 权威来源，不要另立标准

- **门禁唯一权威**：`docs/acceptance.md`。只有其中某条门禁有真实证据时才可称该条通过。
- **冻结契约**：`docs/contracts/openapi.yaml`、`docs/contracts/data-model.md`、`docs/contracts/http-api.md`。改动契约前先改契约文件，再对齐实现。
- **架构与部署**：`docs/architecture.md`、`docs/deployment.md`、`docs/database.md`、`docs/migration.md`、`docs/runner-recovery.md`。
- **证据索引**：`docs/evidence/P0…P7/`，每个 XML/JSON 都带原始文件 SHA-256。

## 不可逾越的边界

- **不要触碰** 旧服务 `127.0.0.1:3000`，也不要连接或修改共享 MySQL `:3306`。开发库是隔离的 `127.0.0.1:33306`。
- **正式切换、停止旧服务、隔离旧写入口必须获得用户明确授权**；不要自行执行。
- 本工作区**不是 git 仓库**：不要初始化、提交、推送或建 PR，除非用户明确要求。
- 真实存量导出/导入需要运维批准；未核对归属的数据不得导入。
- 生产 OS 最小权限、TLS、备份恢复属于 P6/P7，不要在 P2–P5 阶段声称已具备。

## 证据纪律

- `passed-automated` **不等于**人类审批或上线授权；不要用它替代验收。
- 分项证据用 `tools/collect-test-evidence.py`，它按 suite 精确筛选并在计数不一致或缺少请求的 suite 时**拒绝生成通过结论**。
- **修复实现，不要放宽断言**。测试失败先判断是实现缺陷还是测试写错，并在提交说明中写清是哪一个。
- 部分完成必须登记为部分：写明已覆盖与未覆盖面，不要用"基本完成"含糊。历史阶段的证据不得用来给新代码背书。

## 如何验证（复现命令）

后端全量（真 MySQL 8.4 Testcontainers，缺 Docker 必须失败而不是跳过）：

```bash
env -u DOCKER_CONTEXT \
  JAVA_HOME="$PWD/.tools/java21" PATH="$PWD/.tools/java21/bin:$PATH" \
  DOCKER_HOST="unix://$HOME/.colima/apphub/docker.sock" \
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
  ./backend/mvnw -B -ntp -f backend/pom.xml test
```

契约与工具回归：

```bash
.tools/contract-venv/bin/python -B -m unittest discover -s tools -p 'test_*.py'
python3 -B tools/check-openapi.py
npx --yes @redocly/cli@2.52.1 lint docs/contracts/openapi.yaml --format=stylish
```

摘录分项证据（示例，按需替换 suite）：

```bash
python3 tools/collect-test-evidence.py backend/apphub-core/target/surefire-reports \
  --output docs/evidence/P3/<name>.xml --environment "<平台/Java/MySQL>" \
  --suite dev.apphub.core.execution.JobLeaseServiceMySqlTest
```

前端契约证据（vitest 原始 JUnit 先落 `.local/vitest-junit/`，再经同一 collector 采集）：

```bash
npm run test:evidence
python3 tools/collect-test-evidence.py .local/vitest-junit \
  --output docs/evidence/P5/frontend-api-contract-tests.xml \
  --environment "<平台/Node/vitest>" \
  --suite src/api/client.test.ts --suite src/api/endpoints.test.ts \
  --suite src/api/session.test.ts --suite src/api/legacy-api-guard.test.ts
```

## 模块边界

- `backend/apphub-core`：领域模型、迁移、策略与可复用原语（租约、恢复、日志、秘密存储、快照存储）。不写 Web 层。
- `backend/apphub-api`：Spring MVC 控制器、服务、鉴权编排与契约 DTO。
- `backend/apphub-runner`：只装配裸 JDBC + core 原语，**不装配 JPA/Hibernate（无实体扫描、无 `ddl-auto`）、不创建仓储、Web 或账户管理 Bean**；Flyway 关闭。
- 共享测试助手在 `backend/apphub-api/src/test/java/dev/apphub/apitest/`（如 `HttpBrowser`）。

## 编码约定

- 对外 ID 一律十进制字符串；时间 UTC（`DATETIME(6)` / `Instant`）；错误用 ProblemDetail；可编辑聚合用强 `If-Match`（缺失 400、不符 412、body 版本不符 409）。
- 哈希/摘要：API 用 `sha256:<hex>`，数据库列存**裸小写十六进制**；两者之间必须显式转换。
- 新增配置一律**失败关闭**（未配置则拒绝操作而非放行），属性用 `@ConfigurationProperties` 记录类型并依赖 `@ConfigurationPropertiesScan`/`@EnableConfigurationProperties` 做**构造器绑定**。
- 不新增无意义抽象；不为"看起来完成"放宽安全校验。

## 已知陷阱（踩过）

- `Files.find`/`Files.walk` 遍历中抛的是 **`UncheckedIOException`**，`catch (IOException)` 抓不到；一个不可读目录不应让所有目标失败。
- JUnit 默认按方法新建实例，跨方法共享夹具需按名称查询或改用合适生命周期；`PER_CLASS` 会与 Testcontainers 启动时序冲突。
- JPA 插入时 `@Version` 保持 **0**，只有更新才递增；字段无变化不产生 UPDATE、版本不推进。
- 缺失 `If-Match` 等语法错误会在鉴权之前返回 400；CSRF 过滤器也先于鉴权，因此匿名写请求是 403 而非 401。
- MySQL 多约束同时被违反时**只报告其中一个**，断言应接受同族约束而不是指定某一个。
- 不改写已应用的 Flyway 迁移；`script_versions`/`config_versions`/`secret_versions`/`cleanup_plans` 等由触发器拒绝 UPDATE/DELETE（含未改值）。
- MySQL `DATETIME(6)` 经 `queryForList`/`queryForMap` 的 `getObject` 读回 **`LocalDateTime`** 而非 `Timestamp`；读 `process_started_at` 等时间列必须用显式 row mapper + `rs.getTimestamp`。
- `ServiceLauncher` 在 ps 捕获进程组之前子进程若已退出（如 `sh -c 'exit 7'`），结果是 discard（`PROCESS_GROUP_UNAVAILABLE`）而非 Started；需要确定性 Started 的测试用长活进程（如 `sleep 60`）。
- 真实健康服务测试模式：JDK 单文件源码启动器（`java HealthServer.java <port> <path>`，绑定 127.0.0.1 应答 200）作为 start 计划实际 spawn 的进程，已在 runner 测试中复用（`TestHealthServer`）。
- 新写工具/检查器时，字典键名避免含 `password`/`secret`/`token`/`apikey` 等词根并同时持有短字面量值——会命中 P6-08 安全扫描的 secret-assignment 规则阻断全量回归（`tools/security-scan.py` 的 `SECRET_KEY_WORDS`）；正确处置是重命名键，不要放宽扫描规则。
- 长期运行的 dev API（fat jar）在旁路 `mvnw package/verify`（含试运行工具构建）后被同路径原地覆写，JVM 对未加载类抛 `NoClassDefFoundError`，Tomcat 请求线程直接死亡——现象为部分端点（`/actuator/health`、`/actuator/prometheus` 等冷路径）0 字节挂起、热路径（401/CSRF）正常；属环境事故非产品缺陷（2026-09-15、09-16 两次复发），处置=重启 dev API（重建 jar 前后应重启）。
