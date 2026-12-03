# 已部署 SmartStrm v0.5.1 尾缀验证

只读调查确认 Java 基础扩展名转换会按空白拆分复合扩展名，不能通过原 symlink_ext 字符串直接加 mp4 ltx。部署插件二进制常量只提供线索，不当成契约证明。

2026-12-03 实际单目录官方 a_task 验证：Adult任务7b9ac359-c841-4c00-b79c-c3aa06a68ec5，storage_path=/JAV/12.3/HMGL-188，incremental=true，keep_local_asset=true，dir_time_check=false。仅单次 plugins.scan_filter.media_ext 在既有已知视频扩展名后追加完整 `mp4 ltx` 等条目，不修改持久配置。源名 HMGL-188_restored.mp4 LTX，7199091807字节。

先备份已确认属于本次实验的单份 STRM、检查无44379播放会话、任务空闲、源大小，再提交一次。SmartStrm 自动生成唯一 HMGL-188_restored.strm（不是 .mp4.strm），内容精确指向原源文件名，after_sha=caea7b89c3f32057294037d18f2488fd521c330e9add7579531141ffbe0ed092。实际匹配忽略LTX大小写。基础任务config SHA完全不变，没有第二份STRM，没有下载、改源名或发Emby通知。远端 /srv/media/diagnostics/hmgl-original-name-2026-12-03/automatic-strm-trial.json保存写入intent及结果，未知写入禁止重放。

修复方案：集中已支持视频扩展名及单个空格LTX规则，isVideo与运行时过滤复用；基础taskConfiguration/readConfiguration不变，在普通/正式/已迁移定时运行的plugins深拷贝后扩展，不扩展metadata copy、禁用哨兵、未知扩展名。不调整旧Quark原生链路。
