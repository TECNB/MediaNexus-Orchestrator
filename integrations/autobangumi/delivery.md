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

发布及最终真实验收结果在后续章节补充；此基线不表示已完成后端切换。

## 生产差异与切换门禁

只读核对现网 `website-stage1/source/MediaNexus-Orchestrator/src` 文件 SHA256：与当前 main 仅有 `AdminSettingsControllerTest.java` 差异，生产运行源码一致。现网有 movie 5、series 2 条 PENDING/ORGANIZING，以及20条未完成 journal；已记录的云文件动作均 DONE，但恢复生命周期尚未收口。真实队列门禁已返回非零，暂不重建或切换后端，不修改原任务，不重放云写。

旧 `backend`、`connected-backend` 和迁出后剩余插件缓存封存到 Media 本地 `backups/retired-ab-20261206/legacy-workcopies.tar.gz`；逐文件校验归档内容后移除活动副本，正式构建和插件发布只指向后端 main。该本地归档不参与发布。

一次有界审查发现的切换前契约检查、真实运行配置检查、失败恢复和队列阻断已修正；2项发布回归检查通过。后端重新构建切换仍受上述真实队列占用阻塞。
