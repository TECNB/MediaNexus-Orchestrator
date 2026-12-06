# AutoBangumi 接入

AB 逐集交接的正式源码归属 `MediaNexus-Orchestrator/main`：Java 接单、持久绑定、receipt 与交付恢复在 `src/`；AB SDK 0.6 插件及真实宿主契约检查在本目录 `plugin/`。插件运行于 AB 容器，云盘写入、SmartStrm 和 Emby 交付仍由后端负责。`ADDED` 只表示持久接单。

## 发布与检查

从 Media 根执行 `./deploy.sh --backend`，串行构建后端并同步插件；只发布插件使用 `./deploy.sh --ab-plugin`。两者先检查后端 `main` 干净且等于 `origin/main`，远端再次核对该 SHA。`--dry-run` 只检查门禁与远端目录，不安装、不运行契约检查。

切换前先检查线上真实插件启用状态、下载器 slot、私有连接配置及后端健康，再用 AB 当前 Python、真实 SDK/PluginManager/DownloadClient，在独立临时工作目录运行 `check_bridge.py`。契约检查的 HTTP 仅指向本地合成服务；不创建真实下载。检查涵盖持久接单/重复响应映射、torrent/magnet BTIH 一致性、未绑定规则拒绝、畸形资源与歧义集数拒绝、认证/响应丢失不标接单，以及不支持的文件操作。

现网插件装入 AB 持久化配置的 `plugins/local/medianexus-bridge`。安装只更新两个源码文件；保留线上 key、endpoint、downloader、RSS、规则及 plugin-data。内容不变时不重启；内容变化先备份插件与私有配置，再更新并重启单个 AB 容器。发布源提交与文件 SHA256 写入配置目录 `plugins/medianexus-source.json`，根入口随后核对 AB 健康。

本地已有匹配的 AB SDK/宿主与依赖时，可运行：

```bash
AB_SRC=/absolute/path/to/AutoBangumi/src PI_SCRATCH_DIR=/private/scratch \
  python integrations/autobangumi/plugin/check_bridge.py
```

发布接缝回归检查：`python integrations/autobangumi/test_release.py`（合成 Docker/临时目录，覆盖不重启、检查失败不切换和更新失败恢复）。

## 交付与回退

正常部署允许存在业务任务及未完成的整理恢复记录，发布约定见 Media 根 `rules/media-working-agreements.md`。验收优先只读核对既有任务、receipt、整理恢复记录、云文件身份、STRM 和 Emby 精确路径；同 hash 幂等核验必须返回原任务。历史 E01–E07 排除、旧规则停用及 AB 原生管理关闭沿用运行配置，不因部署批量补下。

后端旧镜像仍由 `website-stage1/images.env.bak.*` 保留；需要回退时核实无未知写入，再从原镜像恢复单服务。插件变更的回退资产在 AB runtime `releases/medianexus-bridge-*`：恢复该目录内的两个插件文件后重启 AB；私有配置只在确认实际被改动时恢复。不要用过期配置覆盖当前规则。

历史 `oracle-autobangumi-bridge` 工作副本已经退役，不是构建或发布来源。其源码核对记录及正式交付证据见本目录 `delivery.md`。
