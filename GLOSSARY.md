---
layer: project
load: on-demand
priority: P2
trigger: 在 MediaNexus-Orchestrator 设计、实现或评审入库任务通知与接收成员相关逻辑与文案时
summary: MediaNexus-Orchestrator 后端专属领域术语表，区分入库任务完成通知与通知接收成员的业务边界
why:
  - rule: 区分「入库任务完成通知」与可播放／送达回执，且统一通知当前配置的唯一企微接收成员
    scenario: 2026-11-06 企业微信任务完成通知访谈收敛了文案边界与接收成员语义
    source: MediaNexus-Orchestrator/.scratch/wechat-notifications/notes.md#L10-L15
---

# MediaNexus Orchestrator

本文件补充后端专属业务术语。跨项目信息与入库任务的既有定义由共享 Media 领域文档维护。

## Language

**入库任务完成通知**:
向通知接收成员告知某次入库任务已处理完成的消息；它不表示媒体已可播放，也不表示接收设备已实际收到消息。
_Avoid_: 可播放通知、送达回执

**通知接收成员**:
被指定接收入库任务完成通知的企业成员；接收成员不必与任务创建者是同一人。
_Avoid_: 任务创建者、自动匹配的管理员
