---
layer: project
load: on-demand
priority: P2
trigger: 在 MediaNexus-Orchestrator 讨论、设计、实现或评审任务通知、接收成员及整理交付恢复相关术语时
summary: MediaNexus-Orchestrator 后端领域术语表，定义任务通知、通知接收成员与整理恢复记录的业务边界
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

**整理恢复记录（organization recovery journal）**:
一项媒体整理交付的持久进度记录，区分已确认完成的动作、尚未执行的动作和结果待核实的动作，供中断后核实并续接原任务；它不是运行日志，也不单独代表任务仍在执行或已经失败。
_Avoid_: JOURNAL、日志、部署锁

**结果待核实**:
某项远端操作已发出，但尚无足够证据确认是否完成的状态；它表示需要核实原操作，不表示操作失败或可以重新执行。
_Avoid_: 失败、未执行、直接重试
