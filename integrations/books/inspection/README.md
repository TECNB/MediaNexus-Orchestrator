# 书库检查与发布

在后端仓根执行 `python3 -B -m unittest integrations.books.inspection.test_inspection integrations.books.inspection.test_refresh`。仅使用临时目录和模拟 HTTP。通过上层 `worker.execute` 调用；`receipt` 由上层从 `detail` 匹配项目，不能由浏览器直接触发写操作。

## 文件与证据

`BOOKS_STAGING_ROOT`、`BOOKS_MANGA_ROOT`、`BOOKS_NOVEL_ROOT`、`BOOKS_REFRESH_ROOT` 应为四个独立、已存在的绝对目录。暂存区由执行器独占；书库使用支持硬链接、文件锁的本地文件系统。原件与 `fixed-<sha256>.epub` 同留任务目录；`.inspection/<itemId 的 SHA-256>.json` 保存原件与副本摘要、核对结果、发布意图及落点。仅执行器可读写内部记录，详情接口不返回服务器落点。不要在任务结束时直接清除暂存记录。回退依据原件与摘要人工处理，不自动删除已上架文件。

可选 `BOOKS_EVIDENCE_ROOT` 是只读、由管理员审核来源的独立资料目录，不能配置为用户上传或下载目录。按 OPF 首个 identifier 去两端空白后 UTF-8 的 SHA-256 小写十六进制查找同名 `.epub` 和 `.json`。不请求外部地址。书目 JSON 须提供 `identifier`、`title`、`creator`、`provenance`（不含凭据的来源标识）及 `bodyHashes`，可带 `language` 和对应每个 spine 文档的 `labels`。文字摘要按阅读顺序，取 body 移除唯一可识别的章节标题元素（保留尾部文本）后拼接 itertext、去两端空白、UTF-8 SHA-256。书目来源的可信度由只读目录的维护方保证，并非在线鉴真；同源相同重号不是独立佐证。章节标题仅在逐页文字一致、标题余部一致且相邻编号支持时修改。复验不等于全文无缺或阅读器兼容认证。

## 分流与旧记录

`.inspection` 记录的顶层 `library` 为 `novels` 或 `manga`，须同时满足 `libraryVerified is True` 才能信任。它只表示分流结果，不代替质量状态、文件摘要或入库确认。未分流不写两个字段。旧记录不补默认值，未发布时重新检查原件；已有落点时先人工核对，不自动移动或重发。

夸克的选择 ID 不当卷标。支持由漫画组 `identifiers` 验证为 `OWNED` 且图片页至少占一半的漫画，另存 `comicIdentity` 数组（系列、卷）。只有来源链接、卷标冲突或图片型无身份的文件不发布。小说需有目录、图片页少于一半，且有至少两个可识别的文字章节或小说分类与正文；固定版式或漫画分类不走小说兜底。人工升级仍因无法保证进度、书签和批注而停止替换。

## 内网刷新

`PUBLISHED` 只表示写入书库。执行器和独立代理都须配置 `BOOKS_<服务>_LIBRARY_ID` 和 `BOOKS_<服务>_LIBRARY_ROOT`；服务为 `KOMGA`、`GRIMMORY`，根是该服务容器内看见的绝对馆路径，对应执行器漫画或小说挂载根。不能由调用方传入。只有代理连接下列固定服务名解析的私网 IPv4，或显式配置相应 `BOOKS_<服务>_HOST` 为 `127.0.0.1`。仅在隔离内网使用 HTTP，不走代理、不跟随重定向。普通 worker 不注入任何两馆凭据，移除旧 Basic、静态 Bearer 白名单；缺代理不回退直连。

- Komga 1.30.3：`oracle-komga:25600`；独立 `X-API-Key` 继承管理员权限，普通账号看不到完整路径。先 `GET /api/v2/users/me` 核对 `BOOKS_KOMGA_USER_ID`。核对馆 ID、root、可用性与 EPUB 扫描开关；`POST /api/v1/libraries/{id}/scan` 期望 202；`GET /api/v1/books?library_id={id}&unpaged=true` 核对馆、绝对路径、未删除、字节数和 READY。该版本保留的 GET 列表接口已弃用，升级须重新核对。
- Grimmory v3.7.0：`oracle-grimmory:6060`；专用非管理员只分配小说馆，主动扫描另需 `canManageLibrary`（也能修改馆，非仅扫描权）。先 `GET /api/v1/users/me` 核对 `BOOKS_GRIMMORY_USER_ID`。核对馆和唯一匹配的 `paths` 路径 ID；`PUT /api/v1/libraries/{id}/refresh` 期望 204；`GET /api/v1/libraries/{id}/book` 核对 `libraryId`、`libraryPath.id` 与 `primaryFile` 的完整路径、文件名、EPUB 类型。仅作为附加格式出现时不算已确认。

## 代理交接与空闲维护

代理单独打包 `inspection` 的非测试 Python 文件，入口 `python -m integrations.books.inspection.broker serve`，不继承 worker 的入口、健康检查、凭据或暂存目录。代理只读挂载与执行器一致的 `BOOKS_MANGA_ROOT`、`BOOKS_NOVEL_ROOT`、`BOOKS_REFRESH_ROOT`。`/run/books-shelf` 用代理所有、仅执行器共享组可进入的 0750 目录，执行器只读挂载，来源不得独立挂载。套接字 `confirm.sock` 0660，异常退出后由服务管理器确认旧进程已退出再清理残留。协议只有 64 字节小写 SHA-256 + 写半关闭，返回单字节 `1` 或 `0`，55 秒客户端超时。摘要只定位 `.attempt.json`，不是凭据；调用者不能指定方法、主机、路径或令牌。代理复核记录摘要、固定绑定、分馆文件名、非链接实际文件和内容摘要；每馆仅 `BOOKS_<服务>_ALLOW_SCAN=true` 才可主动扫，默认仅回读。共享 worker 内模块不构成 OS 隔离，套接字持有者可请求复核已知的真实发布记录，不能取密钥或原始响应。

代理独占 `BOOKS_AUTH_ROOT`，使用本地持久文件系统、绝对无链接路径、专属 UID，目录 0700，文件 0600，绝不挂进 worker、来源、日志或 Git。初始化由受控运维通道完成：`komga.json` 必含 `key`，可另存撤销用 `id`；`grimmory.json` 必含 `accessToken`、`refreshToken`、整数 Unix 秒 `accessUntil`（签发前时间 + 返回 expires）、`refreshAfter`（收到新令牌后 120 秒）、`refreshUntil`（默认本地登录签发前时间 + 30 天）。不保存个人密码或个人令牌。轮换前先持久替换成仅含 `pending:true` 的记录，文件及父目录 fsync，跨进程共享 `rotation.lock`；任何结果不明、损坏、过期或中断均禁止回放旧令牌，停用并从专用账号重新授权，不从备份恢复旧令牌对。运维初始化与代理互斥，禁止并发恢复。

访问剩余 10 分钟时按需 `POST /api/v1/auth/refresh`，仅提交 `refreshToken`。安全 GET 的 401 每次确认最多恢复一次并重验身份，403 及写请求不重试。根门禁 `--books` 启动 Oracle 独立代理，UID/GID 29161 独占 `/srv/media/books-shelf-auth`，两份 `*.binding.json` 固定 `userId`、`libraryId`、`root`，两馆主动扫描均关闭。`verify` 只核实身份、馆、每馆一个实际 EPUB 与索引。代理启动和每日空闲时做维护，刷新期限剩余不超过 7 天才换新；`python -m integrations.books.inspection.broker maintain` 仅供授权运维单独维护，不并发执行。`health` 检查 socket 和 `maintenance.json` 的成功状态与时效（25 小时），异常查 `SHELF_MAINTENANCE_FAILED`、`SHELF_REAUTHORIZE`、`SHELF_DENIED`，不打印凭据或重放失败轮换。撤权时删除专用 Komga Key，撤掉专用小说账号馆访问及管理权，不假设改密立即废止 JWT。

先读馆与索引，已可见不重扫；发请求前保存馆绑定和代理侧每馆 60 秒重扫冷却，超时后下次确认先回读。每次最多再轮询三次，单次连接超时 5 秒，索引 JSON 上限 16 MiB。失败或未收录仍为 `PUBLISHED`，只重试刷新。复核落点 SHA-256 后才返回 `DONE`。`.confirmed.json` 仅为审计，手写 `.visible.json` 无效。离线用例 `integrations.books.inspection.test_authorization` 和 `integrations.books.inspection.test_refresh` 覆盖模拟 HTTP、临时套接字和并发轮换。
