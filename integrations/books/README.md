# 管理员书库内网执行器

## 正式只读发布

只从 Media 根执行 `./deploy.sh --dry-run --backend --frontend --books`，通过后去掉 `--dry-run`。两仓均须来自 `origin/main`。此组合不更新 AB、Telegram 或浏览器。安装器仅使用 Oracle 上的标准部署仓、现有站点配置与 SmartSTRM 服务授权，单独生成执行器鉴权值；不接收本机浏览器、会话或个人书架密码。

Java 缺省 `BOOKS_READ_ONLY=true`。此安装包仅供只读：开放轻小说公开书目、夸克目录检索、任务与来源查询，关闭订阅、调度、提交和重试。书架挂载只读，选择索引、锁和暂存均在受限内存盘，重启后从根目录重新浏览。目录可读不等于已获得书架发布授权。此镜像不含浏览器运行时，不能仅改环境开关启用写入。

轻小说仅打包 `novels/public_catalog.py`，不装 Playwright，不挂载登录目录。`LIGHT_NOVEL` 的 `search` 只向 `lnovel.animes.garden` 请求固定公开 JSON 路径，不跟随重定向。纯数字按编号独立直查；关键词只查周访问、月访问、周票三个榜单，并行等待上限 4 秒，再并行核对最多 5 部作品，总等待上限 10 秒。`status` 仅检查榜单，全部失败不代表编号也不可用。结果只展示卷名，不生成可提交的选择，不触发封面或书籍获取。外站可用性不纳入容器存活检查。

执行器仅绑定独立内部网络上的 `books-ingress`，仅接受本机健康检查和 `books-java`，仍需 Bearer；不映射宿主机端口。另接现有服务网络访问 SmartSTRM，不接书架网络。只有独立代理持有两馆身份，worker 只读挂载套接字目录。可在预演和正式命令同时追加 `--books-browsers`，按[两段交接](browser_runtime/README.md)逐源验证；只有成功项进入 `BOOKS_BROWSER_SOURCES`，管理员才可检索 KXO 或 Z-Library，空值一律禁用。安装器串行构建镜像，检查鉴权、目录和真实来源后才切站点。失败恢复 `before-books-*` 中的原配置与镜像，不回滚独立授权。遇 SSH 超时停发，不自动重试。

## 完整执行器契约（非本次只读包）

仅在 Oracle 的受限服务账户下运行。需要 Linux、Python 3.10+、来源所需的 Playwright / Chromium 及 curl；Java 容器不调用本机脚本。禁止公网端口映射、反向代理、Docker 控制接口和共享浏览器配置。执行器与 Java 只通过专用内网连接，防火墙仅允许编排服务访问。

- `BOOKS_WORKER_BIND` 缺省 `127.0.0.1`。同一网络命名空间下 Java 设置 `BOOKS_WORKER_HOST=127.0.0.1`；分离部署时绑定执行器自身私网 IPv4，Java 使用固定内网服务名 `books-worker`。
- 两端注入同一 `BOOKS_WORKER_TOKEN`（32–512 位无空格可打印 ASCII 随机值），不得写入仓库。两端端口 `BOOKS_WORKER_PORT` 缺省 8786，查询 `BOOKS_QUERY_SECONDS` 缺省 15 秒，执行 `BOOKS_STAGE_SECONDS` 缺省 180 秒。Java 缺少配置时不调度，不返回模拟结果。
- 预建独立持久挂载 `BOOKS_STAGING_ROOT`、`BOOKS_MANGA_ROOT`、`BOOKS_NOVEL_ROOT`、`BOOKS_REFRESH_ROOT`，必须为绝对路径、互不包含、禁止软链。书库文件系统需支持硬链接和锁。暂存根仅允许执行器读写，按任务保留原件、意图标记和检查记录，禁止单独清空标记或重建空卷恢复任务。可选 `BOOKS_EVIDENCE_ROOT` 仅挂载经过审核的只读证据。
- `POST /api/v1/books/tasks` 由 Java 管理员接口接收，`Idempotency-Key` 为小写 UUID；同键同选择返回原任务，换选择拒绝。每次最多 200 项，来源和版本标识去重。`BOOKS_POLL_MS` 缺省 2000；首次刷新未可见时最多再检查四次，之后从详情只重试刷新。未知下载只读核实，切勿通过另建任务绕过。
- 「核实结果」始终只查回执。仅恢复 KXO 手动权限后，原管理员可在单卷缺藏任务暂停于 `DOWNLOAD/VERIFY` 时另行确认「重新下载一次」（可能重复扣额）。`POST /api/v1/books/tasks/{taskId}/redownload` 必须匹配原卷、当前版本、明确同意及原意图与 `.sent`；已有文件优先核实。额外授权在取链前独占创建并同步 `.redownload-once`，即使失败、超时或重启也不补发。与原记录一并永久保留，禁止手动删除或重置。

## 来源前提

每个请求在单独子进程中执行，同模块串行。执行器按模块筛选书库环境变量；还需通过运行账户、挂载和网络权限隔离。未完成授权或交接时保持不可用。

- [漫画](manga/README.md)：`KXO_PROFILE` 必须是停机交接后的专用 Chromium 卷挂载点，独占读写，有已核实的 `.kxo-worker-owner` 标记；`BOOKS_MANGA_ROOT` 必须为带 `.books-manga-root` 标记的真实书架挂载点。需要非特权 UID、可读的 `/proc/self/mountinfo`、匹配的 Playwright Chromium 和沙箱。不得抢占原浏览器、清锁或由启动脚本自动创建标记。
- [小说](novels/README.md)：worker 用 `BOOKS_NOVELS_PROFILE_ROOT` 保存选择库和独立的 `LIGHT_NOVEL` 浏览器目录。Z-Library 由专用容器唯一浏览器所有者运行桥接，双方仅共享 `BOOKS_ZLIBRARY_SOCKET_DIR`，同一有效 UID，目录 0700、套接字 0600。不挂载其浏览器用户目录，不自动接管运行中的浏览器。可选 `BOOKS_NOVELS_ASSET_HOSTS` 配在对应浏览器所在容器。
- 夸克：由 `MEDIANEXUS_SMARTSTRM_USERNAME`、`MEDIANEXUS_SMARTSTRM_PASSWORD` 独立登录，仅用自有 QuarkTV。同网络命名空间默认 `127.0.0.1:8024`；独立容器仅支持 `BOOKS_SMARTSTRM_HOST=oracle-smartstrm`，核实私网 IPv4 后直连 8024，不经过宿主机公网。`BOOKS_QUARK_STATE_ROOT` 指向私有持久目录（0700），保存选择索引和导入关联。库存依据暂存检查记录与 `BOOKS_NOVEL_ROOT` 实际文件核对，不读外部库存 JSON；无法确认不视为缺卷。夸克按文件检查结果分流到漫画或小说馆。

## 书架刷新与恢复

按 [检查与发布契约](inspection/README.md) 配置两个独立内网书架。每端的 `LIBRARY_ROOT` 是**书架服务自身看到的绝对馆路径**，对应 worker 侧相应挂载，不是由前端传入。默认服务名只允许解析到私网 IPv4；仅同网络命名空间部署时可将相应 `BOOKS_KOMGA_HOST` 或 `BOOKS_GRIMMORY_HOST` 设为 `127.0.0.1`。

- Komga `oracle-komga:25600`：`BOOKS_KOMGA_LIBRARY_ID`、`BOOKS_KOMGA_LIBRARY_ROOT`，代理使用独立 Key。索引须唯一匹配馆、绝对路径、字节数，未删除且媒体为 READY。
- Grimmory `oracle-grimmory:6060`：`BOOKS_GRIMMORY_LIBRARY_ID`、`BOOKS_GRIMMORY_LIBRARY_ROOT`，代理使用专属非管理员与轮换凭据。核对馆与唯一路径 ID、主文件完整路径、文件名和 EPUB 类型，附加格式不算。

`PUBLISHED` 仅表示文件落位。`refresh` 仅向 `/run/books-shelf/confirm.sock` 发送定位 `.attempt.json` 的摘要，代理独立核实落点和索引，无凭据直连兜底。逐馆扫描默认关闭。错误馆、错误路径、凭据失效或索引延迟均不算成功；只恢复刷新，不重新下载、检查或发布。索引确认后再次核实落点摘要才返回 `DONE`。来源页的检查状态仅表示目录可用，不代表书架已在线或已授权。
