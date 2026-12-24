export const DEMO_ITEM = {
  id: 1001,
  filename: '金融科普 · 指数基金定投十年能实现财富自由吗.mp4',
  status: 'COMPLETED',
  uploadTime: '2026-07-10T14:30:00',
  transcriptText: '每月定投 1000 元，连续投十年，一共投入多少钱？十年有 120 个月，所以累计投入 12 万元。假设十年后账户里有 15 万元，减去投入的 12 万元，差额是 3 万元。这里的 15 万元只是为了演算。要判断能否覆盖生活开支，还得知道一年花多少钱、要覆盖多少年。'
}

export const DEMO_PLAN = {
  understoodGoal: '对照标题和原文，解释定投算例中的数字，并区分讲者观点与观众疑问',
  tasks: ['提取标题中的问题和讲者的回答', '对照语音与画面复算投入金额和期末差额', '归纳观众疑问并标出原片未提供的信息']
}

export const DEMO_TRACE = {
  stageDurationMs: {
    VIDEO_CONTEXT: 12840,
    RETRIEVAL: 860,
    PLANNER: 1150,
    EXECUTOR: 3420,
    CRITIC: 1260
  }
}

export const DEMO_EVALUATION = {
  structuredValid: true,
  evidenceSupportRate: 0.92,
  criticPassed: true
}

export const DEMO_RESULT = `## 定投十年，能从这笔账看出什么？

本例使用模拟金额和示例评论，演示如何区分已知条件、假设和结论。

## 标题与内容核对
标题问十年后能否实现财富自由。讲者算出了累计投入，但没有给出每年的生活开支和需要覆盖的年数，无法据此得出肯定结论。

## 观众观点分析
- “每月投 1000 元，十年确实是 12 万元。”这条评论认同讲者的本金计算。
- “到期一定有 15 万元吗？”讲者在 [08:42] 明确把期末市值设为假设值。

## 数据与论据分析
- [02:05] 语音中给出条件，每月投入 1000 元，持续十年。
- [02:08] 画面列出算式，1000 元 × 120 个月 = 12 万元。
- [08:42] 假设期末市值为 15 万元，减去累计投入的 12 万元，差额为 3 万元。`
