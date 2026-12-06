---
layer: project
load: on-demand
priority: P1
trigger: 修改或排查 AutoBangumi、PikPak PAT、本地 DB SSH 隧道、光鸭（Guangya）／Prowlarr／PanSou 候选比对或 CloudDrive2 并发写入时
summary: MediaNexus-Orchestrator 外部服务集成契约，涵盖 AutoBangumi、PikPak PAT、光鸭只读取证与 CloudDrive2 并发约束
key_rules:
  - 动漫追更已由 AutoBangumi + 官方 Bangumi 接管（Ani-RSS 已移除），API 凭据严禁暴露给浏览器
  - 线上云盘离线与文件操作统一使用 PikPak PAT（已停用 OpenList），历史 OpenList* 类名不代表仍在使用 OpenList
  - 条件启用集成（本地 DB SSH 隧道）用系统 OpenSSH 且仅在启用时校验凭据，不阻塞启动
  - 光鸭（Guangya）仅调只读 resolve_res 与 refresh-token，已知安全失败严禁被其他源或人工洗白
  - CloudDrive2 任务级串行、单阶段独立 rename／move 最多 6 路并发且每波全部落定后再推进
why:
  - rule: 本地开发 DB SSH 隧道仅使用系统 OpenSSH 且为条件启用，关闭时不校验连接字段
    scenario: 2026-06-10 复现 JSch 读取远端 SSH banner 被直接关闭，改用系统 OpenSSH 后稳定建连
    source: MediaNexus-Orchestrator/.scratch/06-10-fix-db-ssh-tunnel/spec.md#L7-L18
  - rule: 光鸭（Guangya）仅调用只读 resolve_res 作为下载前版本筛查输入，严禁写任务
    scenario: 2026-11-18 实测 resolve_res 成功暴露《隐秘的角落》尝鲜版文件名且不触发任何写操作
    source: diagnostics/guangya-authenticated-resolve-probe-20261118.md#L5-L7
  - rule: CloudDrive2 单阶段独立 rename／move 上限 6 路并发，且保留写前 CD2 源视图门禁与只读 manifest 确认
    scenario: 2026-11-23 1/2/3/4/6/8/11 路压测选定 6 路，并证实跨工具目录传播延迟与 CD2 路径视图未同步问题
    source: diagnostics/cd2-concurrency-pressure-20261123.md#L5-L5
---

# 外部服务集成契约

修改或排查后端上游集成时读取。配置默认值单一归属规则见 [后端实施与审查规范](CODING_STANDARDS.md)。

## AutoBangumi 与 Bangumi（已替代 Ani-RSS）

- `Ani-RSS` 已从后端移除，动漫搜索走官方 `BangumiClient`，追更对接 `AutoBangumi`（`AutoBangumiProperties` / `integration/autobangumi`）；严禁重新引入 Ani-RSS 依赖或旧路径假设。
- AutoBangumi 原生 API 凭据（`base-url`、`api-token`、`downloader-id`）仅在服务端使用，**严禁暴露给浏览器**；启动期可选、调用时校验，超时默认值（`timeout`）单一归属 `application.yml`。

## PikPak PAT（云盘离线下载与文件操作）

- **去 OpenList 化与防误导红线**：线上云盘离线下载、目录准备、字幕上传与文件整理**已全面使用 PikPak PAT**（直连 `api-drive.mypikpak.com`），**不再使用 OpenList**。代码中残留的 `OpenListClient`、`OpenListProperties`（`medianexus.openlist.*`）等仅为历史兼容保留的符号名，**严禁据此向用户提示 OpenList 配置/故障，也严禁新增任何 OpenList 接口依赖**。
- **配置与模板**：PAT 与路径模板默认值放 `application.yml` / `.env`（`medianexus.pikpak-pat` 按 `media-b-prefix` / `adult-prefix` 绑定账号令牌），凭据启动期可选、调用前校验；动漫路径/重命名模板默认值用 `{placeholder}`（如 `{themoviedbName}`、`{seasonFormat}`），不用 `${placeholder}`（防 Spring 解析）。离线任务默认等待 `10m`（Adult 默认 `2m`），让异常磁力尽早暴露失败。
- **媒体整理顺序（电影/剧集/动漫共用）**：先生成完整计划 → 原父目录内重命名 → 嵌套目录文件移入最终目标目录 → 删除拒绝文件 → 清理空目录。
- **云盘直传红线**：严禁在云盘内创建隐藏、staging、事务或临时目录。先完成全部碰撞检查再直接上传到目标媒体目录，仅在源布局确实需要时调用既有 rename/move/remove；本地进程临时目录可用于有界压缩包检查/解压，但不得镜像到云盘。

## 条件集成：本地开发 DB SSH 隧道

- 默认关闭的集成仅在启用并启动生命周期时校验连接凭据，不加无条件启动期校验阻塞无关功能。
- 使用系统 OpenSSH 客户端而非进程内 SSH 库；与数据库同机部署时关闭隧道直连本机 MySQL。askpass 助手从子进程环境变量读密码，助手文件不得含明文密码，日志严禁打印密码或原始凭据。

## 光鸭（Guangya）只读取证与 Prowlarr / PanSou 候选比对

- **定位与只读红线**：光鸭（`guangyapan.com`，`integration/guangya`）仅用于电影/剧集磁力片源的**只读文件表取证**，下载仍走 PikPak PAT / CloudDrive2。仅调用 `resolve_res` 与已验证 `refresh-token`，**严禁** `create_task`、restore、transfers 或目录操作；`ProwlarrClient.resolveTorrent` 同样只读元数据不建离线任务。
- **凭据与热轮换**：凭据存加密热配置 `guangya.accessToken/refreshToken/deviceId`（`SettingsCipher` + CAS 轮换），不绑定环境变量。
- **预算与状态机**：电影单轮 45s、剧集单轮 75s（含 ~36s 补充搜索 + 最多 30s 文件解析）；最多 4 搜索词（并发 2）、最多 20 次新 resolve HTTP（含重试、并发 2、单次 8s、共享 1 次认证刷新）；原始种子每轮最多 20 次操作（单次最多 6 HTTP、每次 8s、共享剩余总时长）。比对态 `RUNNING / COMPLETE / PAUSED / BLOCKED`，证据态 `RECOMMENDABLE / NEEDS_PROCESSING / UNSUITABLE / UNVERIFIED`；未知文件数与大小保持 `null`（不标 `0/12`）。允许在其余候选 `PAUSED / BLOCKED` 时自动推荐已独立验证的 `RECOMMENDABLE` 候选，但必须保留精确身份、可执行文件证据、Prowlarr 正做种数与提交安全校验。
- **广告过滤与账号根保护**：文件名标签仅为声明非媒体探测；正常版优先于可接受预览版，目标字节数与整包字节数分开比较。完整独立广告块「更多(无水印)(高清|高品质)资源请访问 www.domain」（含重复完整括号块、≤ 50 MiB）可按辅件过滤，保留括号边界，未知视频、混合标题与剧集短正片严禁误删。健康 PikPak 显式空根仅在新鲜成功数组目录响应后认定为账号根，缺失/畸形响应不授予不相交目录权限。
- **原始种子回退与禁洗白红线**：已知 BTIH 优先光鸭，源不可用或返回 353（源拒绝，非非法文件表）时回退原始种子并保留原因；无 BTIH 先取原始种子。原始种子限制 4 MiB、深度 32、20,000 节点，由原始 info 字节重算 BTIH，拒绝重复键/尾字节/畸形 bencode/不安全或冲突路径/软链/hash 不匹配与 piece 大小不一致。Prowlarr peer 数不证明内容安全。

| 异常场景 | 处置契约 |
| --- | --- |
| 非法 hash、不安全/冲突路径、叶子数/大小不一致、超结构上限 | 禁写成功缓存；**已知安全失败严禁被其他源或人工风险放行洗白** |
| 认证/配额/持久化失败 | 尝试可用原始种子；否则保持不可用（纯 PanSou 可标 `BLOCKED`），不误判为死链或 0 集 |
| 预算耗尽仍有待查队列 | 标 `PAUSED` 并保留待查证据；自动化仅可用已独立验证的可执行候选 |
| 混季、未映射绝对集号、未知视频或重复主版本 | 标 `NEEDS_PROCESSING`，绝不放宽未知视频删除保护 |
| 缺凭据或元数据不可用 | 标 `UNVERIFIED`，需管理员配置或显式人工风险确认 |

## CloudDrive2 并发文件变更

- **并发上限与波次落定**：保持任务级整理串行；单整理阶段内允许最多 **6 路**独立 rename/move RPC（单 RPC 最多 10 条）。每波必须等全部已受理请求落定后才返回或调度下一波；提交拒绝时须排干先前已受理工作。严禁因某条失败去取消或重放已发出的远端写操作。
- **依赖与冲突保持串行**：源/目标路径重叠、存在先后依赖或大小写折叠冲突的 rename 保持原串行顺序；并行 move 要求同父目录下源不相交且目标基名唯一，保留 Skip 策略与可见性/清单门禁。
- **参数与跨工具门禁**：下载/上传线程、缓冲与目录 TTL 不是已验证的元数据并发控制项；调参前核对实际运行时版本并做同文件隔离测量。上游云盘 API 可见不足以授权后续 CD2 写入，须保留 CD2 实时源门禁与有界只读清单确认；`NOT_FOUND` 可能源于陈旧路径视图，高并发 `INTERNAL` 须凭上游证据定性，不从少量样本外推通用安全并发数。
