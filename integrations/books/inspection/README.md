# 书库检查与发布

在后端仓根执行 `python3 -B -m unittest integrations.books.inspection.test_inspection integrations.books.inspection.test_refresh`。仅使用临时目录和模拟 HTTP。通过上层 `worker.execute` 调用；`receipt` 由上层从 `detail` 匹配项目，不能由浏览器直接触发写操作。

## 文件与证据

`BOOKS_STAGING_ROOT`、`BOOKS_MANGA_ROOT`、`BOOKS_NOVEL_ROOT`、`BOOKS_REFRESH_ROOT` 应为四个独立、已存在的绝对目录。暂存区由执行器独占；书库使用支持硬链接、文件锁的本地文件系统。原件与 `fixed-<sha256>.epub` 同留任务目录；`.inspection/<itemId 的 SHA-256>.json` 保存原件与副本摘要、核对结果、发布意图及落点。仅执行器可读写内部记录，详情接口不返回服务器落点。不要在任务结束时直接清除暂存记录。回退依据原件与摘要人工处理，不自动删除已上架文件。

可选 `BOOKS_EVIDENCE_ROOT` 是只读、由管理员审核来源的独立资料目录，不能配置为用户上传或下载目录。按 OPF 首个 identifier 去两端空白后 UTF-8 的 SHA-256 小写十六进制查找同名 `.epub` 和 `.json`。不请求外部地址。书目 JSON 须提供 `identifier`、`title`、`creator`、`provenance`（不含凭据的来源标识）及 `bodyHashes`，可带 `language` 和对应每个 spine 文档的 `labels`。文字摘要按阅读顺序，取 body 移除唯一可识别的章节标题元素（保留尾部文本）后拼接 itertext、去两端空白、UTF-8 SHA-256。书目来源的可信度由只读目录的维护方保证，并非在线鉴真；同源相同重号不是独立佐证。章节标题仅在逐页文字一致、标题余部一致且相邻编号支持时修改。复验不等于全文无缺或阅读器兼容认证。

## 分流与旧记录

`.inspection` 记录的顶层 `library` 为 `novels` 或 `manga`，须同时满足 `libraryVerified is True` 才能信任。它只表示分流结果，不代替质量状态、文件摘要或入库确认。未分流不写两个字段。旧记录不补默认值，未发布时重新检查原件；已有落点时先人工核对，不自动移动或重发。

夸克的选择 ID 不当卷标。支持由漫画组 `identifiers` 验证为 `OWNED` 且图片页至少占一半的漫画，另存 `comicIdentity` 数组（系列、卷）。只有来源链接、卷标冲突或图片型无身份的文件不发布。小说需有目录、图片页少于一半，且有至少两个可识别的文字章节或小说分类与正文；固定版式或漫画分类不走小说兜底。人工升级仍因无法保证进度、书签和批注而停止替换。

## 内网刷新

`PUBLISHED` 只表示写入书库。`refresh` 内同步执行 HTTP 适配器，不再消费人工回执。两端都须配置 `BOOKS_<服务>_LIBRARY_ID` 和 `BOOKS_<服务>_LIBRARY_ROOT`；服务为 `KOMGA`、`GRIMMORY`，根是该服务容器内看见的绝对馆路径，对应执行器漫画或小说挂载根。不能由调用方传入。只允许下列固定服务名解析到私网 IPv4，或显式配置相应 `BOOKS_<服务>_HOST` 为 `127.0.0.1`。仅在隔离内网使用 HTTP，不走代理、不跟随重定向。凭据由执行环境分别注入，不复用来源登录态。

- Komga 1.30.3：`oracle-komga:25600`；`BOOKS_KOMGA_BASIC` 仅为 Basic 编码值，需管理员权限。按上游 `LibraryController.kt`、`BookController.kt` 和 `LibraryDto.kt`、`BookDto.kt`：核对馆 ID、root、可用性与 EPUB 扫描开关；`POST /api/v1/libraries/{id}/scan` 期望 202；`GET /api/v1/books?library_id={id}&unpaged=true` 核对馆、绝对路径、未删除、字节数和 READY。该版本保留的 GET 列表接口已弃用，升级须重新核对。
- Grimmory v3.7.0：`oracle-grimmory:6060`；`BOOKS_GRIMMORY_ACCESS_TOKEN` 为独立有效的 Bearer 令牌，需馆访问及管理权限，不代为登录或续期。按上游 `LibraryController.java`、`LibraryService.java`、`BookMapper.java`：核对馆和唯一匹配的 `paths` 路径 ID；`PUT /api/v1/libraries/{id}/refresh` 期望 204；`GET /api/v1/libraries/{id}/book` 核对 `libraryId`、`libraryPath.id` 与 `primaryFile` 的完整路径、文件名、EPUB 类型。仅作为附加格式出现时不算已确认。

先读馆与索引，已可见不重扫；发请求前保存馆绑定和 60 秒重扫冷却，超时也先回读。每次最多再轮询三次，单次连接超时 5 秒，索引 JSON 上限 16 MiB。失败或未收录仍为 `PUBLISHED`，只重试刷新。复核落点 SHA-256 后才返回 `DONE`。`BOOKS_REFRESH_ROOT` 下 `.attempt.json`、`.confirmed.json` 仅为审计，手写 `.visible.json` 无效。公共联调用例须模拟两端 HTTP 返回而非写文件（见 `test_refresh.py`）。目录可用不代表书架在线或凭据有效。
