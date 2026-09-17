# deploy/ 生产部署素材（Linux）

本目录是生产部署的**配置与脚本素材**：systemd 单元、nginx 同源代理、环境变量模板、数据库授权模板与安装/升级脚本。
配套操作手册见 [docs/deployment.md 生产部署章节](../docs/deployment.md)。

**状态如实声明**：以上素材已通过静态校验（`tools/check-deploy-config.py`：语法、结构、键面、
授权规则、无秘密扫描），但**尚未在 Linux 实机上执行过安装/升级演练**；P6-03 的实机验证项如实登记为未覆盖，
不能把本目录当作"已验证的生产流程"。首次实机演练必须逐条核对 `docs/deployment.md` 中的引导步骤与回滚说明。

## 目录布局

| 路径 | 内容 |
|---|---|
| `bin/apphub-lib.sh` | 公共函数（只 source，不直接执行，POSIX sh / bash 3.2 兼容） |
| `bin/apphub-preflight.sh` | 发布目录校验（版本、校验和、Java 21、迁移入口） |
| `bin/apphub-provision-db.sh` | 数据库账户供给（root 运行，生成密码、应用授权模板、写密钥文件） |
| `bin/apphub-install.sh` | 首次安装（账户、目录、发布放置、单元安装、环境落位） |
| `bin/apphub-upgrade.sh` | 升级（停服前校验、迁移、原子切换、健康门放行） |
| `systemd/apphub-api.service` | API 服务单元（加固、production profile） |
| `systemd/apphub-runner.service` | Runner 服务单元（加固、无 Web、不挂 Docker socket） |
| `nginx/apphub.conf` | 同源 TLS 代理（80 重定向、443 静态 + `/api/v1/` 反代 127.0.0.1:8081） |
| `env/api.env.template` | API 非秘密环境模板（含 `__DB_CLIENT_HOST__` 占位） |
| `env/api.secrets.env.template` | API 秘密模板（数据库口令、主密钥、日志游标密钥、引导口令） |
| `env/runner.env.template` | Runner 非秘密环境模板 |
| `env/runner.secrets.env.template` | Runner 秘密模板（仅 Runner 数据库口令） |
| `env/migrate.secrets.env.template` | 迁移凭据模板（仅 root 与 SchemaMigrator 使用） |
| `sql/grants.sql.template` | 三账户按表授权矩阵（migrate / api / runner） |
| `sql/runner-registration.sql.template` | Runner 实例行注册（运维一次性引导，租约外键要求） |

## 关键约束

- **本目录不含任何秘密。** 所有口令、密钥只在运行期由 `apphub-provision-db.sh` 生成并写入
  `/etc/apphub/*.secrets.env`（0600 root:root）；模板中的值只能是空值或 `__REPLACE...__` 占位。
- 目标系统 Linux（systemd + GNU coreutils）。脚本使用 `mv -T`、`sha256sum --check` 等 GNU 行为；
  本地/CI 只做 `bash -n` 与静态规则校验，不执行。
- 不停止、不接管旧 `127.0.0.1:3000` 服务；不在 API/Runner 进程中挂载 Docker socket；
  单元与 nginx 配置经检查器保证不含 `docker.sock` 或指向 3000 的代理。
- 发布目录（`/opt/apphub/releases/<version>`）放置后只读化；`/opt/apphub/current` 用原子 rename 切换。
- 环境文件由 systemd（root）在启动时读取注入，服务用户本身无需读 `/etc/apphub`。

## 使用顺序（概要）

1. 构建产物：`apphub-api.jar`、`apphub-runner.jar`（release 布局下的固定文件名）与前端 `web/` 目录。
2. `sudo deploy/bin/apphub-provision-db.sh` —— 生成三账户与秘密文件（打印一次引导管理员口令）。
3. `sudo deploy/bin/apphub-install.sh --api-jar ... --runner-jar ... --web-dir ...` —— 安装并落位配置。
4. 手工步骤（文档化，不由脚本代劳）：编辑 `/etc/apphub/api.env` 的
   `APPHUB_ALLOWED_ROOT_BASES`、`APPHUB_IMPORT_PACKAGE_DIRECTORY`，设置 Runner 身份；
   放置 TLS 证书；启用 nginx；注册 Runner 实例行（`sql/runner-registration.sql.template`）。
5. `sudo systemctl enable --now apphub-api apphub-runner`（或由 install 的 `--start`）。
6. 升级：`sudo deploy/bin/apphub-upgrade.sh --api-jar ... --runner-jar ...`。

每一步的完整前置条件、权限矩阵与回滚边界见 `docs/deployment.md`；授权矩阵的逐表含义见
`sql/grants.sql.template` 头部注释。
