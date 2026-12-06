---
layer: project
load: on-demand
priority: P1
trigger: 在 MediaNexus-Orchestrator 编写或排查 SLF4J 服务日志与用户可见任务日志时
summary: MediaNexus-Orchestrator 服务运维日志与业务任务日志分离、级别约定及敏感信息脱敏规范
key_rules:
  - SLF4J 服务日志面向运维排障，领域任务日志表面向用户工作流进度，两类受众严格分离
  - 任务日志按里程碑使用 INFO、可恢复或部分跳过用 WARN、终态失败用 ERROR
  - 状态更新与写任务日志归属同一语义阶段方法，严禁输出凭据、Token 或完整磁力链
why:
  - rule: 领域任务日志表用于向用户展示重命名、移动、删除跳过与清目录等阶段进度，与 SLF4J 运维日志分离
    scenario: 动漫整季导入整理曾因缺少阶段过渡日志导致用户无法判断当前动作，由此补齐用户可见动作日志约定
    source: MediaNexus-Orchestrator/.scratch/06-04-task-action-logs/spec.md#L5-L13
---

# 日志规范

编写或排查后端日志时读取。后端将 **SLF4J 服务日志**（运维排障）与 **领域任务日志表**（用户可见的长任务进度）严格分离，两类日志各司其职、互不替代。

## 日志级别

- **任务日志表**：
  - `INFO`：正常生命周期里程碑（`created`、`submitted`、`downloading`、`organizing`、`succeeded`）。
  - `WARN`：需要用户复核的可恢复或部分成功结果（如跳过文件、清理失败）。
  - `ERROR`：终态失败。
- **SLF4J 服务日志**：对需要运维排查的后端异常记录 `warn`/`error`，不把面向用户的任务日志当作唯一排障线索。

## 结构化与职责归属

- 长任务日志行必须携带 `taskId`、`stage`、`level`、面向用户的中文 `message` 及可选 `detail`。
- `stage` 与任务状态机严格对齐；状态流转与写任务日志由同一个语义阶段方法统一完成，不在调用方散落成对的 `updateTask(...)` 与 `writeLog(...)`。

## 记录与脱敏红线

- **应该记录**：安全的外部提交 ID（如 PikPak PAT 离线任务 ID）、帮助用户理解跳过/移动/重命名/删除决策的路径明细、成功或部分成功时的终态整理与跳过计数。
- **严禁记录**：授权 Token、API Key、密码、含密钥的原始配置值；除非工作流显式要求，用户可见日志不输出完整磁力链，改用任务 ID、hash 或脱敏上下文。
