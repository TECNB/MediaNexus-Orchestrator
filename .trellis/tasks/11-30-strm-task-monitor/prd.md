# STRM 手动同步任务与日志

用户确认采用中文 Tab 弹窗，不修改 SmartStrm 任务名或输出路径。控制台改名 Strm 手动同步，在 Movie 前提供任务与日志入口。保持原四类手动同步按钮。全部 SmartStrm 任务按原账号、媒体盘 B、夸克、其他分组，用配置生成中文显示名。运行状态直接使用上游 boolean；缺失为未知，不推断成功。

管理员 GET /api/v1/admin/strm/tasks 返回 {tasks:[{id,label,group,running}],fetchedAt}；GET /api/v1/admin/strm/tasks/log?taskId= 返回 {taskId,text,truncated,fetchedAt}。camelCase，统一 ApiResponse。先检查管理员权限，日志taskId必须存在于上游任务列表；短时间有界缓存，过期失败不使用陈旧状态。日志换行、脱敏、限长，前端纯文本渲染。打开且页面可见时约2秒轮询，关闭/隐藏取消，Tab切换无写入、无旧任务日志串台。复用弹窗焦点/键盘规范，提供自动跟随最新开关及loading/empty/error。

验证：模拟上游HTTP的任务列表/日志与缓存失效、脱敏、非法任务、权限；前端定点检查；原deploy.sh部署，线上管理员/非管理员接口和真实浏览器Tab、轮询关闭、手机布局验收。不新增下载、不改AS退役状态、不改任务UUID。
