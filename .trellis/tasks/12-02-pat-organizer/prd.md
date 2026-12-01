# PAT 电影／普通剧集整理与任务可观察性

基线 55f1371；仅本地后端实现，不提交、推送或部署。前端由独立任务负责。

## 已确认契约
- 配置前缀命中的 PikPak 使用现有 JDK PAT 客户端完成只读扫描、文件 ID 查询、PATCH name 和 batchMove；不新增依赖或媒体删除。
- SENT 必须先持久化；未知写入只按冻结 file ID 观察，绝不重发或猜测同名副本。旧 journal 不静默转换提供方。
- 保留本地注册表到 CD2 播放路径映射，CD2 不参与 PAT 文件操作与双重身份核验。
- 身份包含真实账号、根、file ID、name、parent、size；gcid 可缺省，旧证据存在时须核对。
- logs DTO 不变；DEBUG/debug.<event> JSON 白名单、失败隔离，普通日志五业务阶段且等待原因首次保留、不重复摘要。
- 正常 STRM/Emby pending 首 60 秒 2–5 秒持久化只读调度，不睡眠占用整理线程、不快速消耗隔离预算；异常仍退避。

## 验证
定点 HTTP MockServer 契约、PAT 整理正常／未知结果不重发／权限与旧 journal、持久化短观察与既有调度保护。Mock 不替代真实 PAT 账号接口、云端及 STRM/Emby 验收。
