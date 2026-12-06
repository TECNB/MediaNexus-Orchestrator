# AB 归位交付记录

## 2026-12-06 归位基线

接单时前后端工作区干净。刷新远端后，后端 `main == origin/main == 0a53af8`，前端 `main == origin/main == 88d12e3`。根控制面在 `main`，没有 origin。

后端主线已通过 `d015687` 收入 AB 追更与恢复实现，通过 `c2e6518` 收入稳定 namespace proof。逐字节核对历史 `connected-backend/src/main`、`src/test`：没有独有文件；AB 绑定、逐集接单、事务 receipt、恢复、NotSubmitted、SmartStrm、实体 Folder 发现和 PAT/CD2 证明实现已与主线一致。差异仅为主线较新的字幕实现及对应测试，全部保留。更早 `backend` 多出的文件属于淘汰的 Ani-RSS 实现，不迁回。

本次将 AB SDK 插件、manifest 与真实宿主契约检查纳入 `integrations/autobangumi`，补齐根 `deploy.sh` 的主线插件发布路径。插件内容与线上一致：

- `medianexus_bridge.py` SHA256：`81baca5eda0b337d79a0132fc28e2cec2878b782b20f0dfafb056f8a64490638`
- `plugin.toml` SHA256：`d02943ac894a62c28d29222937d67ce8a8a708ad467536829e5586202ad47d88`

## 验证

Java 17 下 AB 客户端、绑定、接单、追更、逐集入库、恢复验收/journal、namespace proof、SmartStrm 与 Emby 共 132 项定点测试通过，0 失败/错误/跳过。首轮 Maven 使用 Java 26，Mockito 内联 mock 不兼容；切换项目 Java 17 后通过，未修改依赖。

在现网 AB 容器中用独立临时工作目录加载真实 SDK、PluginManager、torrent.adding hook 和下载器 facade，合成 loopback HTTP 契约检查通过；没有真实下载/文件写入。网站现有管理员登录恢复，资源搜索→动漫→追更订阅页面可见。

上线前现网后端镜像 `sha256:f390d419d98d6adb96b382cd251f86225e4d23c9a33a30617a9da0ea20425441`，健康 UP，restart0；AB 镜像 `sha256:d2e2955b5e4caf345b4325db7bee150e861afaae5911181e5bd5646ddbcb66be`，healthy，restart0。E02 原任务 `fd28a1c6-99c1-3265-8b70-82a5bb2e06d9` 仍 SUCCEEDED，organized_count=1，journal COMPLETE，receipt 总数1。

插件正式发布及真实验收结果见下文；后端本轮未重新构建或切换。

## 生产差异与切换门禁

只读核对现网 `website-stage1/source/MediaNexus-Orchestrator/src` 文件 SHA256：与当前 main 仅有 `AdminSettingsControllerTest.java` 差异，生产运行源码一致。现网有 movie 5、series 2 条 PENDING/ORGANIZING，以及20条未完成 journal；已记录的云文件动作均 DONE，但恢复生命周期尚未收口。真实队列门禁已返回非零，暂不重建或切换后端，不修改原任务，不重放云写。

旧 `backend`、`connected-backend` 和迁出后剩余插件缓存的1529份非构建文件已封存到 Media 本地 `backups/retired-ab-20261206/legacy-workcopies.tar.gz`（SHA256 `c6f4e7e548e2491b8cc01e65f1eaaeb99bf6b4b87f3ed57980e194fe0bd3316b`），逐文件校验通过；原目录连同构建缓存移到同一备份目录下的 `*-retired-build-cache`，活动目录仅保留退役说明。本地备份不参与发布。

一次有界审查发现的切换前契约检查、真实运行配置检查、失败恢复和队列阻断已修正；2项发布回归检查通过。后端重新构建切换仍受上述真实队列占用阻塞。

## 正式插件交付结果

- 后端功能提交 `464de560adcf7f82dc2e447de7f901fafe07fd7b` 已推送 `origin/main`；根控制面提交 `56e47e6e1e885646a8fdd53f6a771cd41daa9c76` 本地留痕（根仓无 origin）。前端无改动。
- `./deploy.sh --ab-plugin --dry-run` 通过，随后同一正式入口发布退出0，预演加正式执行约29秒。首次远端克隆位于 `/srv/media/deploy-repos/MediaNexus-Orchestrator`，精确 checkout `464de56`。无镜像构建、无容器切换，保留现网配置。
- 真实配置与真实宿主契约检查通过，`AB_PLUGIN_UNCHANGED (no restart)`；`config/plugins/medianexus-source.json` 记录上述提交与两份源码 SHA256。AB healthy，restart0；后端健康 UP，restart0。回退不需要变更运行代码，本次仅新增不含凭据的来源清单；后续代码变更的回退见 README。
- 本机 GitHub HTTPS 不可达，通过现有 Oracle SSH 临时 SOCKS 转发完成本机原认证的 push/fetch，未改远端地址或长期代理配置。
- 网站真实搜索“暗部”返回2部番剧、19个版本，原绿茶字幕组版本显示已订阅；未创建新订阅。
- E02 同 hash 返回 DUPLICATE 和原 SUCCEEDED 任务，receipt仍1，journal COMPLETE。PAT核对 file ID、父目录、正式名称和533313236字节一致；STRM存在，Emby Episode45030、Series45028的精确路径、TMDB284580及S1E2一致。唯一启用feed110仍healthy，最近轮询 `2026-12-06T03:41:34.823406+00:00`，rule109仍medianexus-handoff，E01–E07排除、RSS开启、原生manage/eps_complete关闭。
- 本轮直接Emby分段流读取在30秒超时；没有把历史HTTP206当成本轮通过，也未完成播放器音画验收。脱敏证据见 `acceptance-20261206.json`。

## 尚未完成

后端从正式 main 重新构建和切换仍被 movie5、series2及20条未完成journal阻断；未取消、改写或重放这些历史任务。需先按原任务核实并正常收口，再运行 `./deploy.sh --backend`；本轮归位和插件发布已完成，但全量正式交付不能标记完成。分段读取超时也需独立核实后再补验。

## 部署与恢复边界修订（后续复盘）

用户明确正常部署允许有业务任务及未完成的整理恢复记录；已移除任务计数式部署阻断。上文队列阻断是当时发布结果，仍保留历史事实，但不再作为后续发布前置要求。长任务跨重启的实际续接属于业务恢复责任，低成本重新上传等短操作允许用户重试；具体标准见后端编码规范。此次仅修订规则与发布工具，未实现业务恢复改造，也未重建或切换线上后端。
