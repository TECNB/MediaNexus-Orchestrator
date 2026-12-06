---
kind: tool
layer: project
project: MediaNexus-Orchestrator
summary: AB 桥接正式发布、独立单集批次交接、原子换源与旧订阅恢复及隔离验证
---

# AutoBangumi 接入

正式源码归属后端 `main`；Java 负责接单、绑定、receipt 与媒体交付，SDK 0.6 插件只交接逐集任务。`ADDED` 仅表示持久接单。历史 `oracle-autobangumi-bridge` 副本已退役。

## 发布与宿主检查

- **文件**：`install.sh`、`check_runtime.py`、`test_release.py`、`plugin/check_bridge.py`、`plugin/check_subscription_routes.py`、`plugin/medianexus-bridge/medianexus_bridge.py`、`plugin/medianexus-bridge/subscription_routes.py`、`plugin/medianexus-bridge/plugin.toml`、`delivery.md`、`acceptance-20261206.json`。
- **用途**：安装／回滚桥接插件，验证真实 SDK、下载交接与 RSS 原子更新；记录来源 SHA 和验收证据。
- **触发时机**：发布后端或 AB 插件，修改 RSS 保存／交接行为时。
- **运行命令**：从 Media 根执行 `./deploy.sh --backend` 或 `./deploy.sh --ab-plugin`；本目录运行 `python test_release.py`、`bash -n install.sh`；AB 宿主执行 `AB_SRC=/app PI_SCRATCH_DIR=/tmp python plugin/check_bridge.py` 和 `AB_SRC=/app PI_SCRATCH_DIR=/tmp python plugin/check_subscription_routes.py`。
- **关联规则**：`../../AGENTS.md`、`../../docs/agents/project/CODING_STANDARDS.md`、`../../../rules/media-working-agreements.md`。
- **输入输出与边界**：只从干净且同步的 `main == origin/main` 发布。`install.sh` 仅供根部署入口调用；参数为 AB runtime 目录、准确 SHA、可选 `--check-only`。保留线上 key、endpoint、downloader、规则和 plugin-data；变化时备份后切换三个插件文件并重启单个 AB 容器，不变则不重启。旧版缺第三文件时失败回滚会移除新增文件。source hash 写入 `plugins/medianexus-source.json`。`--check-only` 执行隔离检查但不安装；根 `--dry-run` 仅门禁／远端目录检查。

`check_runtime.py` 只检查 AB 本地接线，避免后端重启空窗阻断安装；外层部署负责启动健康。两个宿主检查在独立临时 cwd 和合成数据库中运行，不访问生产库或真实下载。前者验证真实添加钩子、BTIH、持久接单／重复与错误行为；后者通过宿主 PluginRoutes 鉴权分发验证事务回滚、快照冲突、幂等、状态／偏移／历史保留和已有集保护。`test_release.py` 验证三文件切换、check-only、失败不切换及旧版回滚。

新订阅首批允许同一规则下最多100个独立单集。交接前全部校验来源BTIH和逐集上下文，再逐个持久接单；真正合集标题、混合规则或URL／文件混合输入拒绝。部分响应丢失保留已确认receipt，后续RSS以同hash向服务器核实重复，不删除或重建下载任务。`check_bridge.py`覆盖11集批次、文件顺序变化、整批重放和部分响应丢失。

### 原子 RSS 路由（0.2.0）

API_ROUTER provider `subscription-routes` 直接返回 `APIRouter`，scoped key 为 `medianexus-bridge/subscription-routes`；宿主在 `/api/v1/plugins/medianexus-bridge` 强制 `get_current_user` 鉴权。

- `POST /rules/{rule_id}/rss`：`{operation_id:UUID, expected:{rule:完整原始快照,rss:完整原始快照}, replacement:{rss_url,parser,group_name,title_raw,dpi,subtitle,source}}`。replacement 字段全部必传，各层拒绝额外字段。URL 必须 HTTP(S)、无账号和 fragment、最长4096。
- `GET /operations/{operation_id}`：已提交结果，无记录404。
- `GET /legacy`：原迁移记录白名单投影，包含作品ID、原启用意图和策略，不返回原始凭据／RSS响应。兼容字符串 TMDB ID；原计数不证明已有连续集号。

POST 先 `BEGIN IMMEDIATE`，同 UUID 同请求返回持久结果，不重复写；不同请求409。完整快照冲突、共享原 feed、新 URL 占用均409。事务只修改原规则来源字段和原 feed URL／parser、已有迁移策略来源快照与操作结果，保留规则 ID、身份／季集偏移、启停／归档状态、历史；策略漂移先拒绝，不能由换源洗白。无 subscribe、update_rule、下载或云文件调用。响应 `{operation_id,rule_id,rss_id,status:"APPLIED",rule,rss}`，Java 回读后才 `CONFIRMED`；跨库收尾空窗由待确认的新来源绑定识别。

正常部署不要求业务队列或整理恢复记录清空。回退先核实原操作：后端旧镜像在网站 runtime 的 `images.env.bak.*`，插件备份在 AB `releases/medianexus-bridge-*`。恢复旧三文件（旧版没有第三文件则删除），不以旧私有配置覆盖当前业务数据。

## 原启用订阅恢复

- **文件**：`restore_subscriptions.py`、`test_restore_subscriptions.py`。
- **用途**：两阶段接管原 Ani 启用订阅，保存已有视频保护并在本站绑定核实后启用。
- **触发时机**：当前插件已正式部署、原作品／季度／原正则和 B 视频集合已逐条取证时。
- **运行命令**：`python restore_subscriptions.py --help`；先 `python restore_subscriptions.py prepare --database ... --plan ... --backup ...`，本站 `bind-existing` 核实后执行 `python restore_subscriptions.py activate --database ... --plan ... --backup ... --bound-rules ...`；临时 SQLite 验证 `python -m unittest test_restore_subscriptions.py`。
- **关联规则**：`../../AGENTS.md`、`../../docs/agents/project/external-integrations.md`。
- **输入输出与边界**：计划数组每项 `{rule_id,tmdb_id,season,episode_offset,existing_episodes,title_aliases,blocked_reason}`，绑定证据为规则 ID 数组。仅接受原 `migration-block/ani-rule-*` 的 `sourceEnabled=true`；先核实际目标季度与原身份。每次写入前要求唯一 backup 路径。prepare 保持停用，activate 核对 RSS／标题／别名／过滤式／季集偏移／下载器快照及绑定证据后启用。无下载器、刷新RSS或文件操作调用，其他原停用订阅不进入计划。

策略保存在本插件 KV `migration-policy:<id>`，包括 RSS ID、固定规则快照、原 notDownload 及原偏移、明确 B 视频集号集合。只采用完成态视频，字幕不算视频；禁止从 Ani currentEpisodeNumber 推造1..N。`torrent.filter` 跳过已有集／原排除集，`torrent.adding` 在交接前再查一次，读取异常或来源／策略漂移拒绝交接。非迁移规则沿用原行为。被跳过的旧资源不伪造新成功任务。乱马标题分数、季度标记和史莱姆双编号由桥接严格提取季内 raw 集号，不依赖 AB 错误解析值；合集、半集和歧义资源仍拒绝。
