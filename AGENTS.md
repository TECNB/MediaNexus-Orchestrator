---
layer: project
load: always
priority: P0
trigger: 在 MediaNexus-Orchestrator 后端仓库执行开发、调试、审查或规格工作时常驻生效
summary: MediaNexus-Orchestrator 后端入口，提供公共规则与后端编码／设计／集成规范指针及本地日志定位
key_rules:
  - 公共工作约定、Matt 工作流与提交集成规范统一引用 Media 根 AGENTS.md 及 rules/
  - 编写或审查 Java 代码、值契约与严格设计规则前读取 docs/agents/project/CODING_STANDARDS.md
  - 排查上游集成或日志时按需读取 external-integrations.md 与 logging-guidelines.md
  - 提交身份与中文 Conventional Commit 已由本地 Git hooks 强制拦截，详见 ../rules/commit-standards.md
---

# MediaNexus-Orchestrator 项目入口

本仓库是 Media 项目群的 Java Spring Boot 后端编排服务；公共工作流与提交边界见 [Media 根入口](../AGENTS.md)。

## 按需规范导航

- **认证、部署与 Matt 工作流**：[Media 专属工作约定](../rules/media-working-agreements.md)、[Matt 共用适配](../rules/matt-workflow.md)、[需求记录规范](../rules/requirements.md)、[本地 tracker](../rules/local-tracker.md)。
- **编码、值契约与严格设计规则**：写代码或审查前读取 [后端实施与审查规范](docs/agents/project/CODING_STANDARDS.md)（含 Value Contracts、Design Rules 与 Stop signals）。
- **上游集成、日志与术语**：改外部调用读 [外部集成契约](docs/agents/project/external-integrations.md)，改日志读 [日志规范](docs/agents/project/logging-guidelines.md)，查领域词读 [GLOSSARY.md](GLOSSARY.md)。
- **提交与集成**：[提交与集成规范](../rules/commit-standards.md)（`TECNB <3489044730@qq.com>` 与英文前缀 + 中文摘要已由本地 Git hooks 强制校验）。
- **AB 插件发布／宿主契约检查**：[AB 接入与交付](integrations/autobangumi/README.md)；源码与后端共用 main，正式入口为 Media 根 `deploy.sh`。

## External Product Docs

- 功能需求事实源：`/Users/tengenchang/Library/Mobile Documents/com~apple~CloudDocs/AI-Coding-Docs/Media`（与仓内历史文档冲突时以此为准）。

## Backend Logs

本地开发后端由用户负责启停；远端部署按 [Media 专属工作约定](../rules/media-working-agreements.md) 执行。出现本地错误优先读取 `logs/dev-run.log`（通常 `tail -n 200`）：

```bash
mkdir -p logs
mvn spring-boot:run 2>&1 | tee logs/dev-run.log
```
