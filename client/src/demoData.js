// The examples are local fixtures. No service requests, authorization or live model results.
export const lesson = {
  title: '指数基金定投十年，能实现财富自由吗？',
  src: '/lessons/monthly.mp4',
  poster: '/lessons/monthly.webp',
  duration: 60,
  chapters: [
    {
      at: 0,
      name: '拆解标题',
      voice: '定投指数基金，十年后就能实现财富自由吗？先把这笔账拆开。看清哪些数字能算出来，哪些只是假设。',
      visual: '定投十年，能实现财富自由吗？本金与市值'
    },
    {
      at: 12,
      name: '投入条件',
      voice: '假设每个月投入 1000 元，连续投十年。每年十二个月，一共投入 120 次。这里假定每个月都按时投入。',
      visual: '每月投入 1,000 元。12 个月 × 10 年 = 120 次'
    },
    {
      at: 24,
      name: '累计本金',
      voice: '1000 元乘以 120，等于 12 万元。这就是十年里累计投入的本金。光凭这个数字，还算不出账户的市值。',
      visual: '累计投入 12 万元。1,000 元 × 120 个月'
    },
    {
      at: 36,
      name: '假设市值',
      voice:
        '假设十年后，账户市值是 15 万元。减去 12 万元本金，差额是 3 万元。注意，15 万元只是例子，市值也可能低于本金。',
      visual: '期末市值假设为 15 万元。15 万元 − 12 万元 = 3 万元'
    },
    {
      at: 48,
      name: '结论边界',
      voice:
        '那这些钱够生活多久呢？还得知道每年的开支，以及要覆盖多少年。缺少这些条件，就无法判断能否实现财富自由。',
      visual: '生活预算清单。每年开支、覆盖年数待补充'
    }
  ]
}

export const alternative = {
  title: '一次投入 12 万元，和按月定投有何区别？',
  src: '/lessons/once.mp4',
  poster: '/lessons/once.webp',
  duration: 36,
  chapters: [
    {
      at: 0,
      name: '一次投入',
      voice: '同样是十二万元，换个时间投入呢？这次把十二万元，在第一天一次投入。接下来十年，我们不再追加本金。'
    },
    {
      at: 12,
      name: '节奏差异',
      voice:
        '横轴是时间，纵轴是累计投入。一次投入的本金，从第一天起就是十二万元。分月定投要到第一百二十个月，才达到这个数。'
    },
    {
      at: 24,
      name: '比较条件',
      voice:
        '两种方式的总投入相同，入场时间却不同。要比较期末市值，还需要各次的买入价格和期末价格。只看本金，判断不了哪种方式的收益更高。'
    }
  ]
}

export function stamp(seconds) {
  const parts = [Math.floor(seconds / 60) % 60, Math.floor(seconds % 60)]
  if (seconds >= 3600) parts.unshift(Math.floor(seconds / 3600))
  return parts.map((n) => String(n).padStart(2, '0')).join(':')
}

export const DEMO_ITEM = {
  id: 1001,
  filename: lesson.title + '.mp4',
  status: 'COMPLETED',
  uploadTime: '2026-12-22T12:00:00',
  transcriptText: lesson.chapters.map((c) => '[' + stamp(c.at) + '] ' + c.voice).join('\n\n')
}

export const DEMO_PLAN = {
  understoodGoal: '区分本金、市值假设和标题中尚未得到证明的结论',
  tasks: ['核对标题和讲者的结论', '从语音与画面复算累计本金', '分开标注讲者解释与示例评论']
}

export const DEMO_TRACE = {
  stageDurationMs: { VIDEO_CONTEXT: 12840, RETRIEVAL: 860, PLANNER: 1150, EXECUTOR: 3420, CRITIC: 1260 }
}
export const DEMO_EVALUATION = { structuredValid: true, evidenceSupportRate: 0.92, criticPassed: true }

export const sampleNotes = [
  { source: 'TITLE', snippet: lesson.title },
  { source: 'DESCRIPTION', snippet: '用十年定投的算例，区分累计投入、假设的期末市值和生活预算。' },
  { source: 'COMMENT', snippet: '每月 1000 元，十年确实要投 12 万元。' },
  { source: 'COMMENT', snippet: '15 万元是举例，还是保证能拿到的钱？' }
]
const insights = [
  '## 标题与内容核对\n\n标题提出了一个问题 [00:00]。片中缺少每年开支和需要覆盖的年数 [00:48]，仅凭投入金额还无法判断能否实现财富自由。',
  '## 观众观点分析\n\n示例评论中，一位观众认同本金的算法，另一位追问能否保证拿到 15 万元。讲者明确把 15 万元作为假设 [00:36]。两条评论只代表各自的意见。',
  '## 数据与论据分析\n\n- [00:12] 每月投入 1,000 元，假设没有漏投。\n- [00:24] 10 年共 120 期，累计本金为 12 万元。\n- [00:36] 只有假设期末市值为 15 万元，才得到 3 万元差额。实际市值也可能低于本金。'
]
export const DEMO_RESULT = insights.join('\n\n')
export function demoReport(goal, presets) {
  const focus = presets.findIndex((p) => goal.includes(p.prompt))
  return focus < 0 ? DEMO_RESULT : insights[focus]
}

const normalize = (text) => text.toLowerCase().replace(/[\s,，。！？?.]/g, '')
export function demoSearch(query, sources = []) {
  const key = normalize(query)
  if (!key) return []
  const hits = []
  function add(source, snippet, chapter, end) {
    if (sources.length && !sources.includes(source)) return
    if (!normalize(snippet).includes(key)) return
    hits.push({
      source,
      snippet,
      evidenceId: source + '-' + hits.length,
      startMs: chapter ? chapter.at * 1000 : null,
      endMs: chapter ? end * 1000 : null
    })
  }
  lesson.chapters.forEach((chapter, i) => {
    const end = lesson.chapters[i + 1]?.at ?? lesson.duration
    add('ASR', chapter.voice, chapter, end)
    add('OCR', chapter.visual, chapter, end)
  })
  sampleNotes.forEach((n) => add(n.source, n.snippet))
  return hits
}

export function demoAnswer(question) {
  const q = normalize(question)
  if (/评论|观众|争议/.test(q)) return insights[1].split('\n\n')[1]
  if (/市值|15万|十五万|差额|3万|收益|保证|风险|亏损/.test(q))
    return '[00:36] 15 万元是演算的假设。减去 12 万元本金，差额是 3 万元。实际市值也可能低于本金。'
  if (/够用|开支|自由|预算|标题|缺什么/.test(q))
    return '[00:48] 还缺每年的生活开支和需要覆盖的年数。仅凭这组算例无法判断能否实现财富自由。'
  if (/累计|本金|12万|十二万|总共|一共/.test(q))
    return '[00:24] 10 年共 120 期，每期 1,000 元。按时投入的前提下，累计本金为 12 万元。'
  if (/每月|多久|几次|多少期|1000|一千|每期/.test(q))
    return '[00:12] 案例假设每个月按时投入 1,000 元，连续十年，共 120 次。'
  const hit = demoSearch(q, ['ASR', 'OCR'])[0]
  if (hit) return '[' + stamp(hit.startMs / 1000) + '] ' + hit.snippet
  return '这个问题超出了本地示例的范围。可以试问“本金怎么算？”或“15 万元有保证吗？”'
}
