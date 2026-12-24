import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { useAnalysisWorkspace } from './useAnalysisWorkspace.js'
import { clearAuthToken, setAuthToken } from './api.js'
import { waitForImport } from './importTask.js'
import { wantsCheck } from './factCheck.js'
import { DEMO_ITEM } from './demoData.js'

const item = { id: 7, filename: 'sample.mp4' }

test('ordinary tasks and explicit opt-out skip search', () => {
  for (const goal of ['总结重点', '提取内容', '比较各自观点', '概括视频中的最新消息']) assert.equal(wantsCheck(goal), false)
  for (const goal of ['验证事实', '核查视频中的数据', '查询最新外部信息', '这条说法是否属实？', 'fact check the figures']) assert.equal(wantsCheck(goal), true)
  assert.equal(wantsCheck('总结', true), true)
  assert.equal(wantsCheck('不要联网核查数据', true), false)
})

test('SSE publishes the original first and only requested checks append to it', async () => {
  for (const enabled of [false, true]) {
    let checks = 0
    const result = deferred()
    globalThis.fetch = async url => {
      if (url.startsWith('/analysis/ai?')) return json({ taskId: 'analysis-1' })
      if (url === '/analysis/fact-check') { checks++; return result.promise }
      return json({ state: 'NOT_STARTED' })
    }
    const workspace = setup()
    await workspace.openAgent(item)
    workspace.sidebar.value.factCheck = enabled
    await workspace.submitAgent()
    await workspace.starts[0][4]({ state: 'COMPLETED', result: '原文' })
    assert.equal(workspace.sidebar.value.content, '原文')
    assert.equal(checks, Number(enabled))
    result.resolve(json('\n\n## 联网事实核查\n未配置'))
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(workspace.sidebar.value.content, enabled ? '原文\n\n## 联网事实核查\n未配置' : '原文')
  }
})

test('checking an existing answer reuses it and replaces only the old note', async () => {
  let requests = 0
  globalThis.fetch = async (url, options) => {
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: '原回答' })
    if (url === '/analysis/fact-check') {
      if (JSON.parse(options.body).readOnly) return json('')
      return json('\n\n## 联网事实核查\n版本' + ++requests)
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.checkOriginal()
  await workspace.checkOriginal()
  assert.equal(workspace.starts.length, 0)
  assert.equal(workspace.sidebar.value.content, '原回答\n\n## 联网事实核查\n版本2')
})
const json = data => Response.json({ code: 0, message: 'success', data })
const deferred = () => {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

beforeEach(() => {
  const storage = new Map()
  globalThis.localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key)
  }
  setAuthToken('token')
})

function setup() {
  const starts = [], stops = [], messages = []
  const workspace = useAnalysisWorkspace({
    demoMode: false,
    taskStreams: { has: () => false, start: (...args) => starts.push(args), stop: (...args) => stops.push(args), stopMedia() {} },
    showMessage(text) { messages.push(text) }, refreshMediaList: async () => {}, findMediaItem: () => item
  })
  return { ...workspace, starts, stops, messages }
}

test('快捷模板作为可编辑的普通目标提交，不隐式触发联网核查', async () => {
  const submitted = []
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/ai?')) {
      submitted.push(new URLSearchParams(url.split('?')[1]))
      return json({ taskId: 'preset-' + submitted.length })
    }
    return json({ state: 'NOT_STARTED' })
  }
  const presets = setup().goalPresets
  assert.deepEqual(presets.map(p => p.title), ['标题与内容核对', '观众观点分析', '数据与论据分析'])
  for (const { prompt } of presets) {
    assert.equal(wantsCheck(prompt), false)
    const workspace = setup()
    await workspace.openAgent(item)
    const goal = prompt + '请分三点说明。'
    workspace.sidebar.value.goal = goal
    await workspace.submitAgent()
    assert.deepEqual(Object.fromEntries(submitted.at(-1)), { id: String(item.id), goal })
  }
  assert.equal(submitted.length, presets.length)
})

test('离线示例的检索分来源、定位片段，追问不污染正式会话', async () => {
  globalThis.fetch = () => { throw Error('演示应只用本地数据') }
  const demo = useAnalysisWorkspace({ demoMode: true })
  await demo.openAgent(DEMO_ITEM)
  demo.showDemoResult()
  const state = demo.sidebar.value
  assert.equal(state.playbackUrl, '/lessons/monthly.mp4')
  assert.match(state.content, /00:48/)
  for (const [query, source, start] of [['累计投入', 'ASR', 24000], ['期末市值', 'OCR', 36000], ['保证', 'COMMENT', null]]) {
    state.evidenceQuery = query
    state.evidenceSources = [source]
    await demo.searchEvidence()
    assert.equal(state.evidenceResults[0].startMs, start)
    assert.ok(state.evidenceResults.every(hit => hit.source === source))
  }
  state.evidenceQuery = '无此证据'
  await demo.searchEvidence()
  assert.equal(state.evidenceResults.length, 0)
  assert.match(state.evidenceError, /未找到/)
  for (const [question, expected] of [['本金怎么算？', /00:24/], ['15 万有保证吗？', /00:36/], ['今天的天气', /超出了/]]) {
    state.followUp = question
    await demo.submitFollowUp()
    assert.match(state.content.split('## 追问').at(-1), expected)
  }
  demo.closeSidebar()
  assert.equal(localStorage.getItem('ai-video-analyzer:goal:1001'), null)
})

test('late history cannot replace a new submission and old metadata is cleared', async () => {
  const history = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/ai?')) return json({ taskId: 'analysis-2' })
    if (url.startsWith('/analysis/analysis-status')) return history.promise
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json(null)
  }
  const workspace = setup()
  const opening = workspace.openAgent(item)
  workspace.sidebar.value.plan = { tasks: ['old plan'] }
  workspace.sidebar.value.evaluation = { criticPassed: true }
  workspace.sidebar.value.feedback = 1
  await workspace.submitAgent()
  history.resolve(json({ state: 'COMPLETED', result: 'old result' }))
  await opening
  assert.equal(workspace.sidebar.value.mode, 'result')
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.evaluation, null)
  assert.equal(workspace.sidebar.value.feedback, null)
  assert.equal(workspace.sidebar.value.plan, null)
  assert.equal(workspace.starts.length, 1)
})

test('logout during submission cannot restart task streams', async () => {
  const submission = deferred()
  globalThis.fetch = async url => url.startsWith('/analysis/ai?')
    ? submission.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  const submitting = workspace.submitAgent()
  clearAuthToken()
  workspace.resetWorkspace()
  submission.resolve(json(null))
  await submitting
  assert.equal(workspace.starts.length, 0)
  assert.equal(workspace.sidebar.value.mediaId, null)
})

test('terminal stream errors return the analysis panel to a visible retry state', async () => {
  globalThis.fetch = async url => url.startsWith('/analysis/ai?') ? json({taskId:'analysis-3'}) : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.submitAgent()
  const onError = workspace.starts[0][5]
  onError(new Error('没有权限读取任务'), 1, true)
  assert.equal(workspace.sidebar.value.loading, false)
  assert.equal(workspace.sidebar.value.mode, 'compose')
  assert.equal(workspace.sidebar.value.error, '没有权限读取任务')
})

test('source filters are optional and non-video evidence retains a null timestamp', async () => {
  const requests = []
  globalThis.fetch = async url => {
    if (!url.startsWith('/analysis/evidence-search')) return json({ state: 'NOT_STARTED' })
    requests.push(new URL(url, 'http://localhost').searchParams)
    return json([{ evidenceId: 'c1', startMs: null, source: 'COMMENT', snippet: '观众意见' }])
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = '评价'
  await workspace.searchEvidence()
  assert.equal(requests[0].has('sources'), false)
  workspace.sidebar.value.evidenceSources = ['ASR', 'COMMENT']
  await workspace.searchEvidence()
  assert.equal(requests[1].get('sources'), 'ASR,COMMENT')
  assert.equal(workspace.sidebar.value.evidenceResults[0].startMs, null)
})

test('closing an evidence search releases its busy state and discards the late result', async () => {
  const evidence = deferred()
  globalThis.fetch = async url => url.startsWith('/analysis/evidence-search')
    ? evidence.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'queue'
  const searching = workspace.searchEvidence()
  workspace.closeSidebar()
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  evidence.resolve(json([{ snippet: 'late result' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
})

test('switching panels while transcription is submitted keeps its background stream', async () => {
  const submission = deferred()
  let submitted
  const started = new Promise(resolve => { submitted = resolve })
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/transcribe?')) {
      submitted()
      return submission.promise
    }
    return json({ state: 'NOT_STARTED' })
  }
  const workspace = setup()
  const transcribing = workspace.transcribe(item.id)
  await started
  await workspace.openAgent({ id: 8, filename: 'another.mp4' })
  submission.resolve(json(null))
  await transcribing
  assert.equal(workspace.sidebar.value.mediaId, 8)
  assert.equal(workspace.starts.length, 1)
  assert.equal(workspace.starts[0][0], 7)
  assert.equal(workspace.starts[0][1], 'text')
})

test('a late follow-up from the previous plan cannot append to a revision of the same goal', async () => {
  const answer = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/agent-revise')) return json({ taskId: 'revision-1' })
    if (url.startsWith('/analysis/follow-up')) return answer.promise
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: 'old report' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = 'old plan question'
  const asking = workspace.submitFollowUp()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  answer.resolve(json('late old answer'))
  await asking
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.loading, true)
  assert.equal(workspace.sidebar.value.followUpLoading, false)
  assert.equal(workspace.sidebar.value.rerunLoading, false)
})

test('workspace preserves PARTIAL on direct SSE, status recovery and reopening the same receipt', async () => {
  for (const source of ['direct', 'progress', 'disconnect']) {
    localStorage.removeItem('ai-video-analyzer:task:7')
    let reads = 0, posts = 0
    const partial = { state: 'PARTIAL', result: '已核实的部分', message: '画面缺失' }
    globalThis.fetch = async (url, options) => {
      if (url.startsWith('/analysis/ai?')) {
        posts++
        assert.equal(new URL(url, 'http://localhost').searchParams.has('mode'), false)
        return json({ taskId: 'fresh' })
      }
      if (url.startsWith('/analysis/analysis-status') && url.includes('taskId=fresh')) {
        reads++
        return json(partial)
      }
      if (url === '/analysis/fact-check') return json(JSON.parse(options.body).readOnly ? '' : '不应重复调用')
      return json({ state: 'NOT_STARTED' })
    }
    const workspace = setup()
    await workspace.openAgent(item)
    await workspace.submitAgent()
    const [, , , path, event, onError] = workspace.starts[0]
    assert.match(path, /taskId=fresh/)
    if (source === 'disconnect') await onError(new Error('offline'), 1)
    else await event(source === 'direct' ? partial : { state: 'PARTIAL' })
    assert.equal(reads, source === 'direct' ? 0 : 1)
    assert.equal(workspace.sidebar.value.content, '已核实的部分')
    assert.equal(workspace.sidebar.value.statusMessage, '部分完成 · 画面缺失')
    assert.match(workspace.messages.at(-1), /部分完成/)
    assert.equal(workspace.sidebar.value.loading, false)
    if (source === 'disconnect') assert.deepEqual(workspace.stops, [[7, 'ai', 'fresh']])
    const reopened = setup()
    await reopened.openAgent(item)
    assert.equal(reopened.sidebar.value.statusMessage, '部分完成 · 画面缺失')
    assert.equal(reopened.sidebar.value.content, '已核实的部分')
    assert.equal(reopened.starts.length, 0)
    assert.equal(posts, 1)
  }
})

test('import completion reloads authorized media, releases the stream and never submits analysis', async () => {
  const requests = [], stopped = []
  let onEvent
  const streams = {
    start(id, type, key, path, event) {
      assert.equal(path, '/media/imports/import-1/events')
      onEvent = event
    },
    stop(...args) { stopped.push(args) }
  }
  globalThis.fetch = async url => {
    requests.push(url)
    return json({ event: { state: 'COMPLETED' }, media: item })
  }
  const result = waitForImport({ importTaskId: 'import-1' }, streams, () => true, () => {})
  await onEvent({ state: 'COMPLETED' })
  assert.deepEqual(await result, item)
  assert.deepEqual(requests, ['/media/imports/import-1'])
  assert.deepEqual(stopped, [['import-1', 'import', '']])
})
