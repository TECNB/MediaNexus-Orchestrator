---
layer: project
load: on-demand
priority: P1
trigger: 编写、修改或审查 MediaNexus-Orchestrator 的 Java 代码、配置绑定、Knife4j 注解或设计边界时
summary: MediaNexus-Orchestrator 后端实施与审查规范，涵盖技术契约、配置单一源、Knife4j 注解与严格设计规则
key_rules:
  - Java 17 + Spring Boot 3，统一 /api/v1、ApiResponse<T> 与 BusinessException 归一化
  - 配置默认值单一归属 application.yml，@ConfigurationProperties 仅做绑定与无条件校验，不做重复兜底
  - Knife4j 注解写中文，默认禁写字段级 example，枚举出参写入 description 而非 allowableValues
  - 边界一次校验（@Min/@Max 等值契约），信任内部不变量，禁止用 bool/enum 开关让单函数承担两种模式
  - 遵循命名自解释与完整语义操作，出现跨多文件扩散或命名困难等 Stop signals 时先重划边界
why:
  - rule: 条件启用功能的凭据与连接字段仅在启用运行时校验，禁用时不得阻塞正式部署启动
    scenario: 本地开发 DB SSH 隧道在正式同机部署时关闭，确立了条件启用功能不加无条件启动校验的约束
    source: MediaNexus-Orchestrator/.scratch/06-10-fix-db-ssh-tunnel/spec.md#L22-L26
---

# 后端实施与审查规范

编写或审查 `MediaNexus-Orchestrator` 代码时读取。业务范围以当前 `spec.md`、外部共享产品文档和现有代码为准。

## 技术栈与接口契约

- **基础栈**：Java 17 + Spring Boot 3.x + Maven（可使用 `Map.of`/`List.of` 等 Java 9+ API）；小型集成优先用 JDK 与既有 Spring 依赖，不轻易引入新客户端库。
- **路由与返回**：接口路由统一在 `/api/v1` 下，控制器统一返回 `ApiResponse<T>`；预期业务失败抛既有 `BusinessException`，由全局异常处理器归一化，不在端点自造包装或泄露堆栈与凭据。
- **持久化**：MyBatis-Plus 实体、Mapper 与表结构以当前实现为准；改表前核对现有 schema、调用方与部署方式。
- **关联专项规范**：外部上游调用见 [外部集成契约](external-integrations.md)，SLF4J 与任务进度日志见 [日志规范](logging-guidelines.md)。

## 配置单一源与校验归属

- **默认值单一源**：可由 `.env` 或环境变量覆盖的默认值统一放在 `application.yml`。`@ConfigurationProperties` 直接暴露绑定值，不写 `getEffective...()`，不在业务/客户端层重复写 `null`/零/负值兜底。
- **启动期 vs 运行期校验**：
  - 启动即必需的不变量（如非空工具名、正数 `Duration`、非负重试次数）用 `@Validated` + Bean Validation（`@NotBlank`、`@Min`/`@Max`、`@PositiveOrZero`）声明；
  - 可选或条件启用的集成凭据（如本地 DB SSH 隧道、OpenList 凭据）允许启动期为空，由实际执行该能力的组件在调用/启动该功能时校验，不阻塞无关功能启动。
- **领域模板占位符**：喂给业务模板的配置默认值使用 `{title}`，不用 `${title}`（避免被 Spring 当作配置占位符解析）。

## Knife4j / OpenAPI 注解规范

修改 Controller、请求/响应 DTO 或对外字段时遵循：

- **注解分工**：Controller 类用 `@Tag`、端点用 `@Operation`，路径/查询参数仅在需要补充契约说明时加 `@Parameter`；DTO record 及含义非自明的字段加 `@Schema`。Service/配置/集成类仅用 Javadoc 记录契约、不变量与上游原因（段落间空行，不用 `<p>`），不为简单 getter/setter 写 Javadoc。
- **中文描述**：注解文案使用中文，保留协议名、枚举字面量、路由与外部产品英文原名。
- **禁写假 `example`**：默认不写字段级 `example = ...`，避免 Knife4j 调试表单自动填入假数据。
- **可选与可空**：可选入参标注 `requiredMode = Schema.RequiredMode.NOT_REQUIRED` 与 `nullable = true` 并在 `description` 写明缺省行为；可空出参标注 `nullable = true` 并写明返回 `null` 的精确条件。
- **枚举出参**：将状态字面量写在 `description` 中，不用 `allowableValues`（避免 Knife4j 表格内联过密难以扫读）。

```java
// 推荐
@Schema(description = "开播日期文本；上游未返回时为 null", nullable = true)
String airDate;
@Schema(description = "任务状态：PENDING、SUBMITTED、DOWNLOADING、ORGANIZING、SUCCEEDED 或 FAILED")
String status;

// 避免（假 example 会预填调试框；长列表 allowableValues 表格难读）
@Schema(description = "开播日期文本", example = "2023-09-29")
String airDate;
```

## 严格设计规则

改代码前对照以下 5 条；若改动会违反规则，先停下来给出更小的边界重设计，不要用换壳规避（如 `bool → enum/options`、`flag/switch → Strategy`、透传层改名 `facade/adapter`）：

1. **命名自解释**：按完整名称判断职责是否清晰。看到 `data/info/result/handler/manager/process/utils/helper/service/wrapper/tmp/obj`、`XxxManager`/`XxxHelper` 或 `*_impl`/`do_*` 时触发自检，改用具体职责名（如 `ConfigManager` → `ConfigStore` / `loadConfig`）。
2. **边界一次校验，内部信任不变量**：在入口用 `@Min`/`@Max` 等值契约建立不变量，不在内部可信调用链散落重复判空或防御性归一化；同一检查出现 3 次以上说明边界画错了。删除内部检查前须确认上游边界确实保证了该不变量。
3. **注释写契约与原因**：只记录不变量、外部约束与否决方案，不复述代码逻辑，也不用注释弥补糟糕的命名或接口。
4. **单函数单模式**：禁止用 `bool`/枚举/选项参数把一个函数切成两种行为（如 `save(bool publish)` 应拆成 `saveDraft()` 与 `publish()`）；纯值字段（如 `setEnabled(bool)`）或所有字段恒相关的参数对象允许保留。
5. **正确归属，完整语义操作**：把复杂度放在决策、不变量或外部依赖的拥有者处；暴露完整语义阶段方法，不在编排调用方散落 `updateTask(...)` + `writeLog(...)` 这类成对步骤。无必要不增透传层，也不为凑小接口把无关职责硬塞一起。

**Stop signals（停下重设计，不硬推）**：
- 一个局部改动跨多文件扩散 → 归属错位或知识重复；
- 命名困难或需要大段注释绕着别扭接口解释 → 先怀疑抽象边界。

> 作用域：以上规则约束本次新增或修改的代码——既不是跳过审查的借口，也不是顺手重构无关代码的授权。

## 任务跨重启恢复

- **按恢复成本设计**：已持久接单、耗时较长或已有远端进度的任务，应在正常部署、进程退出或整机重启后核实并续接原任务；保留必要输入与进度，复用已有远端任务及已完成动作。仅设置 `INTERRUPTED`／失败状态或补展示记录，不算实现恢复。
- **允许低成本重试**：尚未上传完成等可由用户轻松重做的短操作，可以明确提示中断并允许重新提交，无须统一实现断点续传或无感恢复；重试仍须避免重复已确认的业务效果。
- **结果待核实局部处理**：远端请求结果不明时，保留原操作证据并先核实再决定是否重试；限制具体任务或目标，不将其扩展为所有业务必须清空才能部署。
- **恢复验收看实际续接**：涉及上述长任务的实现／改动，应定点验证正常重启与非正常退出后沿用原任务身份及远端进度、继续推进，避免重复下载／文件操作。断言状态标签变化不足以证明恢复；真实无法续接时给出具体原因与恢复动作。

## 验证与交付

- 遵循全局最小定点验证约定，不跑全量 Maven build/test；纯文档/注解改动只需核对 Knife4j 渲染与 `git diff --check`。本地后端启停由用户负责，排障优先查 `logs/dev-run.log`。
- 对外行为变化在方案与交付中列明新增/变化的拒绝条件、默认/兜底行为与受影响调用方，区分用户要求与自行设计限制。提交规则见根 [AGENTS.md](../../../AGENTS.md) 与 [提交与集成规范](../../../../rules/commit-standards.md)。
