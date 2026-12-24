import { computed, ref } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'
import { DEMO_EVALUATION, DEMO_ITEM, DEMO_PLAN, DEMO_RESULT, DEMO_TRACE } from './demoData.js'
import { renderMarkdown } from './markdown.js'
import { wantsCheck, requestCheck } from './factCheck.js'
import { isTerminalStatus, partialNotice } from './taskEventsPolicy.js'

const DEFAULT_GOAL = '理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议'

const GOAL_PRESETS = [
  {
    title: '标题与内容核对',
    description: '标题承诺与正文对照',
    prompt: '结合视频标题、简介和视频原文，分析标题中的核心主张是否得到视频内容的充分支持，指出可能存在的夸大、遗漏或附加条件，并提供时间戳证据。'
  },
  {
    title: '观众观点分析',
    description: '评论共识与争议焦点',
    prompt: '结合视频原文和观众评论，提取作者的核心观点，归纳观众的主要共识、反对意见和争议焦点，区分作者观点与观众观点，并提供对应证据。'
  },
  {
    title: '数据与论据分析',
    description: '关键数据与论证依据',
    prompt: '提取视频中的关键数据、统计指标和论证依据，结合语音转写与画面文字，分析数据的适用条件、统计口径和论证局限性，标注对应时间戳。'
  }
]
const STAGE_LABELS = {
  VIDEO_CONTEXT: '解析语音与画面',
  RETRIEVAL: '检索相关证据',
  PLANNER: '拆解分析任务',
  EXECUTOR: '生成结构化结果',
  CRITIC: '核验结论与证据'
}

function createSidebarState() {
  return {
    visible: false,
    type: 'ai',
    mode: 'compose',
    title: '',
    content: '',
    error: '',
    loading: false,
    statusMessage: '',
    streamOffline: false,
    streamRetry: 0,
    mediaId: null,
    goal: DEFAULT_GOAL,
    taskId: '',
    playbackUrl: '',
    playbackLoading: false,
    playbackError: '',
    followUp: '',
    factCheck: false,
    checking: false,
    checkNote: '',
    followUpLoading: false,
    evidenceQuery: '',
    evidenceSources: [],
    evidenceLoading: false,
    evidenceResults: [],
    evidenceError: '',
    plan: null,
    trace: null,
    evaluation: null,
    feedback: null,
    feedbackLoading: false,
    editingPlan: false,
    planDraft: [],
    rerunLoading: false
  }
}

export function useAnalysisWorkspace({
  demoMode,
  taskStreams,
  showMessage,
  refreshMediaList,
  findMediaItem,
  onAnswerAppended = () => {}
}) {
  const sidebar = ref(createSidebarState())
  const requestedChecks = new Set()
  const checkKey = (id, goal, taskId) => JSON.stringify([id, goal, taskId])
  const rememberCheck = (id, goal, taskId) => {
    const key = checkKey(id, goal, taskId)
    if (wantsCheck(goal, sidebar.value.factCheck)) requestedChecks.add(key)
    else requestedChecks.delete(key)
  }
  let evidenceRequestVersion = 0
  let historyRequestVersion = 0
  let metadataRequestVersion = 0
  // Keep a generation for view reuse: the same video/goal can be opened twice
  // while an earlier request is still in flight.
  let workspaceVersion = 0
  const captureWorkspace = () => {
    const version = workspaceVersion
    const isCurrentSession = captureAuthSession()
    return () => version === workspaceVersion && isCurrentSession()
  }
  const traceStages = computed(() => Object.entries(sidebar.value.trace?.stageDurationMs || {})
    .map(([stage, duration]) => [STAGE_LABELS[stage] || stage, formatDuration(duration)]))
  const renderedMarkdown = computed(() => renderMarkdown(sidebar.value.content))
  const isCurrentWorkspace = (id, type, goal = null, taskId = null) => sidebar.value.mediaId === id
    && sidebar.value.type === type
    && (goal === null || sidebar.value.goal === goal)
    && (taskId === null || sidebar.value.taskId === taskId)

  const openSidebar = (type, title) => {
    workspaceVersion += 1
    historyRequestVersion += 1
    sidebar.value.visible = true
    sidebar.value.type = type
    sidebar.value.title = title
    sidebar.value.loading = true
    sidebar.value.content = ''
    sidebar.value.error = ''
    sidebar.value.statusMessage = ''
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
  }

  const closeSidebar = () => {
    if (sidebar.value.type === 'ai' && sidebar.value.mediaId) {
      saveGoalDraft(sidebar.value.mediaId, sidebar.value.goal)
    }
    evidenceRequestVersion += 1
    historyRequestVersion += 1
    sidebar.value.evidenceLoading = false
    sidebar.value.visible = false
  }

  const loadPlayback = async id => {
    const panel = sidebar.value
    const isCurrentSession = captureAuthSession()
    const isCurrent = () => sidebar.value === panel && isCurrentSession()
    sidebar.value.playbackLoading = true
    sidebar.value.playbackError = ''
    try {
      const response = await apiRequest(`/media/playback?id=${id}`)
      const url = await response.text()
      if (!response.ok) throw new Error(url || '视频加载失败')
      if (isCurrent() && sidebar.value.mediaId === id) {
        sidebar.value.playbackUrl = url
        sidebar.value.playbackError = ''
      }
    } catch (error) {
      console.warn('Video preview unavailable', error)
      if (isCurrent() && sidebar.value.mediaId === id) {
        sidebar.value.playbackUrl = ''
        sidebar.value.playbackError = error.message || '原视频暂时无法加载'
      }
    } finally {
      if (isCurrent() && sidebar.value.mediaId === id) sidebar.value.playbackLoading = false
    }
  }

  const refreshAgentMeta = async (
    id,
    goal,
    includeEvaluation,
    taskId = sidebar.value.taskId || ''
  ) => {
    const isCurrent = captureWorkspace()
    const version = ++metadataRequestVersion
    const params = new URLSearchParams({ id: String(id), goal, taskId })
    const requests = [
      apiRequest(`/analysis/agent-plan?${params}`),
      apiRequest(`/analysis/agent-trace?${params}`)
    ]
    if (includeEvaluation) requests.push(apiRequest(`/analysis/agent-evaluation?${params}`))

    const settled = await Promise.allSettled(requests)
    const [plan, trace, evaluation] = await Promise.all(settled.map(readSettledJson))
    if (!isCurrent() || version !== metadataRequestVersion
      || !isCurrentWorkspace(id, 'ai', goal, taskId)) return
    if (plan && !sidebar.value.editingPlan) sidebar.value.plan = plan
    if (trace) sidebar.value.trace = trace
    if (includeEvaluation && evaluation) sidebar.value.evaluation = evaluation
  }

  const appendCheck = async (id, goal, taskId, readOnly = false) => {
    const current = captureWorkspace()
    const version = ++checkVersion
    if (!readOnly) sidebar.value.checking = true
    const original = sidebar.value.content
    const note = await requestCheck({ id, goal, taskId }, readOnly)
    if (version === checkVersion && current() && isCurrentWorkspace(id, 'ai', goal, taskId)) {
      if (sidebar.value.content.startsWith(original)) {
        const oldNote = sidebar.value.checkNote
        const body = oldNote && original.endsWith(oldNote) ? original.slice(0, -oldNote.length) : original
        sidebar.value.content = body + note + sidebar.value.content.slice(original.length)
        sidebar.value.checkNote = note
      }
      sidebar.value.checking = false
    }
  }

  let checkVersion = 0
  const checkOriginal = () => {
    const { mediaId, goal, taskId, checking, followUpLoading } = sidebar.value
    if (!checking && !followUpLoading) return appendCheck(mediaId, goal, taskId)
  }

  const startTaskStream = (id, type, goal = '', taskId = '') => {
    const isCurrentSession = captureAuthSession()
    const streamId = taskId || ''
    const scope = type === 'ai' ? analysisScope(goal, streamId) : ''
    const isCurrentTask = () => isCurrentSession() && isCurrentWorkspace(
      id, type, type === 'ai' ? goal : null, type === 'ai' ? streamId : null)
      && (type !== 'ai' || sidebar.value.mode === 'result')
    const taskLabel = type === 'ai' ? 'AI 分析' : '文字提取'
    const finish = async (status, signal) => {
      if (!isCurrentSession() || signal?.aborted) return
      const failed = status.state === 'FAILED'
      const result = failed ? status.message || '任务执行失败' : status.result || (type === 'ai' ? '分析完成' : '')
      const notice = partialNotice(status)
      const watching = sidebar.value.visible && isCurrentTask()
      const check = type === 'ai' && !failed && requestedChecks.delete(checkKey(id, goal, streamId))
      if (check && !watching) requestCheck({ id, goal, taskId: streamId })
      if (watching) {
        sidebar.value.checkNote = ''
        sidebar.value.checking = false
        sidebar.value.content = failed ? '' : result
        sidebar.value.loading = false
        sidebar.value.statusMessage = notice
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.error = failed ? result : ''
        if (failed && type === 'ai') sidebar.value.mode = 'compose'
        if (type === 'ai' && !failed) {
          if (check) appendCheck(id, goal, streamId)
          await refreshAgentMeta(id, goal, true, streamId)
        }
      }
      if (!isCurrentSession() || signal?.aborted) return
      // 用户可能已经关掉面板去看别的视频，带上文件名才知道是哪个任务结束了。
      const filename = watching ? '' : findMediaItem(id)?.filename || ''
      const suffix = filename ? ` · ${filename}` : ''
      showMessage(
        failed
          ? `${taskLabel}失败${suffix}：${result || '请稍后重试'}`
          : `${taskLabel}${notice || '完成'}${suffix}`,
        failed
      )
    }

    const params = new URLSearchParams({ id: String(id) })
    if (type === 'ai') {
      params.set('goal', goal)
      params.set('taskId', streamId)
    }
    const path = type === 'ai'
      ? `/analysis/analysis-events?${params}`
      : `/analysis/transcription-events?${params}`

    const applyStatus = async (status, signal) => {
      if (!isCurrentSession() || signal?.aborted) return
      if (isCurrentTask()) {
        // 收到任何事件都说明连接是通的，先把“重连中”提示撤掉。
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        if (status.message && (status.state === 'PROCESSING' || status.state === 'QUEUED')) {
          sidebar.value.statusMessage = status.message
        }
      }
      if (type === 'ai' && status.stage && !['COMPLETED', 'PARTIAL'].includes(status.state) && isCurrentTask()) {
        await refreshAgentMeta(id, goal, false, streamId)
      }
      if (!isCurrentSession() || signal?.aborted) return
      if (['COMPLETED', 'PARTIAL'].includes(status.state)) {
        if (type === 'ai' && !status.result) {
          const response = await apiRequest('/analysis/analysis-status?' + params, { signal })
          if (!response.ok) throw new Error(await response.text())
          status = await response.json()
        }
        await refreshMediaList()
        await finish(status, signal)
      } else if (status.state === 'FAILED') {
        await finish(status, signal)
      }
    }
    const disconnected = async (error, attempt, terminal = false, signal) => {
      // isCurrentTask 保证用户已切换视频或关闭面板时，旧任务的错误不会写到新页面上。
      if (terminal) {
        console.warn('task event stream stopped', error)
        if (!isCurrentTask()) return
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.loading = false
        sidebar.value.error = error?.message || '任务事件流已断开，请稍后重试'
        sidebar.value.statusMessage = ''
        if (type === 'ai') sidebar.value.mode = 'compose'
        return
      }
      console.warn('task event stream reconnecting', error)
      if (!isCurrentTask()) return
      sidebar.value.streamOffline = true
      sidebar.value.streamRetry = attempt || 1
      if (type !== 'ai' || !streamId || signal?.aborted) return
      try {
        const response = await apiRequest('/analysis/analysis-status?' + params, { signal })
        if (!isCurrentSession() || signal?.aborted) return
        if (isTerminalStatus(response.status)) {
          const detail = await response.text()
          if (signal?.aborted || !isCurrentTask()) return
          taskStreams.stop(id, type, scope)
          return disconnected(new Error(detail), attempt, true)
        }
        if (!response.ok) return
        const latest = await response.json()
        if (['COMPLETED', 'PARTIAL', 'FAILED'].includes(latest.state)) {
          await applyStatus(latest, signal)
          if (!signal?.aborted) taskStreams.stop(id, type, scope)
        }
      } catch { /* The next SSE reconnect retries the status lookup. */ }
    }
    taskStreams.start(id, type, scope, path, applyStatus, disconnected)
  }

  const transcribe = async id => {
    const item = findMediaItem(id)
    if (demoMode) {
      openSidebar('text', 'ASR 转写结果')
      sidebar.value.content = item?.transcriptText || DEMO_ITEM.transcriptText
      sidebar.value.loading = false
      return
    }
    const panelTitle = item?.filename ? `全量文字提取 · ${item.filename}` : '全量文字提取'
    if (taskStreams.has(id, 'text')) {
      openSidebar('text', panelTitle)
      sidebar.value.mediaId = id
      sidebar.value.statusMessage = '文字提取正在后台继续，进度会自动同步'
      return
    }

    openSidebar('text', panelTitle)
    sidebar.value.mediaId = id
    const isCurrent = captureWorkspace()
    const isCurrentSession = captureAuthSession()
    sidebar.value.statusMessage = '提取任务已提交，正在识别语音'
    try {
      const current = await apiRequest(`/analysis/transcription-status?id=${id}`)
      if (!current.ok) throw new Error(await current.text())
      const currentStatus = await current.json()
      if (!isCurrentSession()) return
      if (currentStatus.state === 'COMPLETED') {
        if (isCurrent() && isCurrentWorkspace(id, 'text')) {
          sidebar.value.content = currentStatus.result || ''
          sidebar.value.statusMessage = ''
          sidebar.value.loading = false
        }
        return
      }
      if (currentStatus.state === 'QUEUED' || currentStatus.state === 'PROCESSING') {
        if (isCurrent() && isCurrentWorkspace(id, 'text') && currentStatus.message) {
          sidebar.value.statusMessage = currentStatus.message
        }
        startTaskStream(id, 'text')
        return
      }
      const response = await apiRequest(`/analysis/transcribe?id=${id}`, { method: 'POST' })
      if (!response.ok) throw new Error(await response.text())
      if (!isCurrentSession()) return
      startTaskStream(id, 'text')
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(id, 'text')) {
        sidebar.value.content = ''
        sidebar.value.statusMessage = ''
        sidebar.value.error = error.message || '文字提取失败，请稍后重试'
        sidebar.value.loading = false
      }
    }
  }

  const analyze = async (id, goal) => {
    const isCurrent = captureWorkspace()
    sidebar.value.loading = true
    sidebar.value.mode = 'result'
    sidebar.value.content = ''
    sidebar.value.statusMessage = '正在提交分析任务'
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
    try {
      const params = new URLSearchParams({ id: String(id), goal })
      const response = await apiRequest('/analysis/ai?' + params, { method: 'POST' })
      if (!response.ok) throw new Error(await response.text())
      const receipt = await response.json()
      if (!isCurrent() || !isCurrentWorkspace(id, 'ai', goal)) return
      if (!receipt?.taskId) throw new Error('未收到分析任务编号')
      const taskId = receipt.taskId
      sidebar.value.taskId = taskId
      saveTaskDraft(id, goal, taskId)
      rememberCheck(id, goal, taskId)
      startTaskStream(id, 'ai', goal, taskId)
      refreshAgentMeta(id, goal, false, taskId)
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(id, 'ai', goal)) {
        sidebar.value.mode = 'compose'
        sidebar.value.error = error.message || String(error)
        sidebar.value.loading = false
        sidebar.value.statusMessage = ''
      }
    }
  }

  const openAgent = async item => {
    workspaceVersion += 1
    const historyVersion = ++historyRequestVersion
    const isCurrent = captureWorkspace()
    evidenceRequestVersion += 1
    const goal = loadGoalDraft(item.id)
    const taskId = loadTaskDraft(item.id, goal)
    sidebar.value = {
      ...createSidebarState(),
      visible: true,
      title: `Video Agent · ${item.filename}`,
      mediaId: item.id,
      goal,
      taskId
    }
    if (demoMode) return

    loadPlayback(item.id)
    try {
      const params = new URLSearchParams({ id: String(item.id), goal, taskId: sidebar.value.taskId || '' })
      const response = await apiRequest(`/analysis/analysis-status?${params}`)
      if (!response.ok) {
        const detail = await response.text()
        throw new Error(detail || '历史分析状态加载失败')
      }
      const status = await response.json()
      if (!isCurrent() || historyVersion !== historyRequestVersion || sidebar.value.mediaId !== item.id
        || sidebar.value.goal !== goal
        || sidebar.value.taskId !== taskId) return

      if (['COMPLETED', 'PARTIAL'].includes(status.state)) {
        sidebar.value.mode = 'result'
        sidebar.value.content = status.result || ''
        sidebar.value.statusMessage = partialNotice(status)
        sidebar.value.loading = false
        appendCheck(item.id, goal, taskId, true)
        await refreshAgentMeta(item.id, goal, true, taskId)
      } else if (status.state === 'QUEUED' || status.state === 'PROCESSING') {
        sidebar.value.mode = 'result'
        sidebar.value.loading = true
        sidebar.value.statusMessage = status.message || '正在恢复上一次未完成的分析任务'
        startTaskStream(item.id, 'ai', goal, taskId)
        await refreshAgentMeta(item.id, goal, false, taskId)
      } else if (status.state === 'FAILED') {
        sidebar.value.error = status.message || '上次分析未完成，可以重新提交'
      }
    } catch (error) {
      console.warn('Previous analysis unavailable', error)
      if (isCurrent() && historyVersion === historyRequestVersion && sidebar.value.mediaId === item.id
        && sidebar.value.goal === goal
        && sidebar.value.taskId === taskId) {
        sidebar.value.error = error.message || '历史分析状态加载失败，可以重新提交'
      }
    }
  }

  const showDemoResult = () => {
    sidebar.value.mode = 'result'
    sidebar.value.loading = false
    sidebar.value.content = DEMO_RESULT
    if (!sidebar.value.plan) sidebar.value.plan = DEMO_PLAN
    sidebar.value.trace = DEMO_TRACE
    sidebar.value.evaluation = DEMO_EVALUATION
  }

  const submitAgent = async () => {
    const goal = sidebar.value.goal.trim()
    if (!goal || sidebar.value.loading) return
    historyRequestVersion += 1
    workspaceVersion += 1
    metadataRequestVersion += 1
    const isCurrent = captureWorkspace()
    const mediaId = sidebar.value.mediaId
    // 后端、SSE scope 与异步回调必须使用同一份归一化目标，否则前后空格会让当前任务判定失配。
    sidebar.value.goal = goal
    sidebar.value.error = ''
    saveGoalDraft(mediaId, goal)
    Object.assign(sidebar.value, {
      plan: null, trace: null, evaluation: null, feedback: null,
      followUp: '', followUpLoading: false, feedbackLoading: false,
      editingPlan: false, planDraft: [], rerunLoading: false
    })
    if (demoMode) {
      sidebar.value.mode = 'result'
      sidebar.value.loading = true
      sidebar.value.plan = DEMO_PLAN
      sidebar.value.trace = DEMO_TRACE
      setTimeout(() => { if (isCurrent()) showDemoResult() }, 450)
      return
    }
    await analyze(mediaId, goal)
  }

  const startNewAnalysis = () => {
    sidebar.value.checking = false
    sidebar.value.factCheck = false
    historyRequestVersion += 1
    workspaceVersion += 1
    sidebar.value.mode = 'compose'
    sidebar.value.loading = false
    sidebar.value.error = ''
  }

  const startPlanEdit = () => {
    sidebar.value.planDraft = [...(sidebar.value.plan?.tasks || [])]
    sidebar.value.editingPlan = true
  }

  const cancelPlanEdit = () => {
    sidebar.value.editingPlan = false
    sidebar.value.planDraft = []
  }

  const addPlanTask = () => {
    if (sidebar.value.planDraft.length < 5) sidebar.value.planDraft.push('')
  }

  const removePlanTask = index => {
    if (sidebar.value.planDraft.length > 1) sidebar.value.planDraft.splice(index, 1)
  }

  const rerunWithPlan = async () => {
    if (sidebar.value.rerunLoading) return
    const tasks = sidebar.value.planDraft.map(task => task.trim()).filter(Boolean)
    if (!tasks.length || tasks.length > 5) {
      showMessage('计划需保留 1 至 5 个有效任务', true)
      return
    }
    // A revised plan is a new generation even when media, goal and taskId are unchanged.
    workspaceVersion += 1
    historyRequestVersion += 1
    metadataRequestVersion += 1
    const isCurrent = captureWorkspace()
    const isCurrentSession = captureAuthSession()
    sidebar.value.followUpLoading = false
    sidebar.value.checking = false
    sidebar.value.feedbackLoading = false
    if (demoMode) {
      sidebar.value.plan = { ...DEMO_PLAN, tasks }
      cancelPlanEdit()
      sidebar.value.loading = true
      setTimeout(() => { if (isCurrent()) showDemoResult() }, 450)
      return
    }

    const mediaId = sidebar.value.mediaId
    const goal = sidebar.value.goal
    const taskId = sidebar.value.taskId || ''
    sidebar.value.rerunLoading = true
    try {
      const response = await apiRequest('/analysis/agent-revise', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          mediaId,
          goal,
          taskId,
          correctedTasks: tasks,
          comment: '用户调整 Planner 任务后重新执行'
        })
      })
      if (!response.ok) throw new Error(await response.text() || '重新提交失败')
      const receipt = await response.json()
      if (!receipt?.taskId) throw new Error('未收到修订任务编号')
      if (!isCurrentSession()) return
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) {
        sidebar.value.plan = { ...sidebar.value.plan, tasks }
        cancelPlanEdit()
        sidebar.value.content = ''
        metadataRequestVersion += 1
        sidebar.value.trace = null
        sidebar.value.evaluation = null
        sidebar.value.feedback = null
        sidebar.value.loading = true
        sidebar.value.statusMessage = '已按新计划重新提交，正在重新执行'
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.rerunLoading = false
        sidebar.value.taskId = receipt.taskId
        saveTaskDraft(mediaId, goal, receipt.taskId)
        rememberCheck(mediaId, goal, receipt.taskId)
        startTaskStream(mediaId, 'ai', goal, receipt.taskId)
      }
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) {
        showMessage(error.message || '重新提交失败', true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) sidebar.value.rerunLoading = false
    }
  }

  const submitFollowUp = async () => {
    const isCurrent = captureWorkspace()
    const question = sidebar.value.followUp.trim()
    if (!question || sidebar.value.checking || sidebar.value.followUpLoading || sidebar.value.loading || sidebar.value.rerunLoading) return
    if (demoMode) {
      sidebar.value.content += `\n\n## 追问\n${question}\n\n[08:42] 讲者假设期末市值为 15 万元，扣除累计投入的 12 万元，差额为 3 万元。这个差额取决于期末市值，单凭投入金额无法预测。`
      sidebar.value.followUp = ''
      onAnswerAppended()
      return
    }

    const mediaId = sidebar.value.mediaId
    const goal = sidebar.value.goal
    const taskId = sidebar.value.taskId || ''
    sidebar.value.followUpLoading = true
    try {
      const params = new URLSearchParams({
        id: String(mediaId),
        question,
        goal,
        taskId
      })
      if (wantsCheck(question, sidebar.value.factCheck)) params.set('factCheck', 'true')
      const response = await apiRequest(`/analysis/follow-up?${params}`, { method: 'POST' })
      const answer = await response.text()
      if (!response.ok) throw new Error(answer || '追问失败')
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) {
        sidebar.value.content += `\n\n## 追问\n${question}\n\n${answer}`
        sidebar.value.followUp = ''
        // 答案追加在长文末尾，主动带用户滚过去，否则会以为“点了没反应”。
        onAnswerAppended()
      }
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) {
        showMessage(`❌ ${error.message}`, true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) sidebar.value.followUpLoading = false
    }
  }

  const searchEvidence = async () => {
    const query = sidebar.value.evidenceQuery.trim()
    if (!query || sidebar.value.evidenceLoading) return
    const requestVersion = ++evidenceRequestVersion
    const mediaId = sidebar.value.mediaId
    sidebar.value.evidenceLoading = true
    sidebar.value.evidenceError = ''
    sidebar.value.evidenceResults = []
    try {
      if (demoMode) {
        const demoResults = [{
          startMs: 522000,
          endMs: 582000,
          source: 'ASR+OCR',
          snippet: '假设期末市值为 15 万元，减去累计投入的 12 万元，差额为 3 万元。',
          transcript: '假设十年后账户里有 15 万元，减去投入的 12 万元，差额是 3 万元。',
          ocrTexts: ['假设期末市值 15 万元', '15 万元 − 12 万元 = 3 万元']
        }]
        if (requestVersion === evidenceRequestVersion) {
          sidebar.value.evidenceResults = demoResults
        }
        return
      }
      const params = new URLSearchParams({
        id: String(mediaId),
        query
      })
      if (sidebar.value.evidenceSources.length) params.set('sources', sidebar.value.evidenceSources.join(','))
      const response = await apiRequest(`/analysis/evidence-search?${params}`)
      if (!response.ok) {
        const detail = await response.text()
        throw new Error(detail || '视频证据检索失败')
      }
      const results = await response.json()
      if (requestVersion !== evidenceRequestVersion || sidebar.value.mediaId !== mediaId) return
      sidebar.value.evidenceResults = Array.isArray(results) ? results : []
      if (!sidebar.value.evidenceResults.length) {
        sidebar.value.evidenceError = '没有匹配证据，所选来源可能尚未授权或已过期'
      }
    } catch (error) {
      if (requestVersion !== evidenceRequestVersion || sidebar.value.mediaId !== mediaId) return
      sidebar.value.evidenceResults = []
      sidebar.value.evidenceError = error.message || '视频证据检索失败'
    } finally {
      if (requestVersion === evidenceRequestVersion && sidebar.value.mediaId === mediaId) {
        sidebar.value.evidenceLoading = false
      }
    }
  }

  const sendFeedback = async rating => {
    const isCurrent = captureWorkspace()
    if (sidebar.value.feedbackLoading || sidebar.value.feedback === rating) return
    if (demoMode) {
      sidebar.value.feedback = rating
      showMessage('演示反馈已记录')
      return
    }
    const mediaId = sidebar.value.mediaId
    const goal = sidebar.value.goal
    const taskId = sidebar.value.taskId || ''
    sidebar.value.feedbackLoading = true
    try {
      const response = await apiRequest('/analysis/agent-feedback', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mediaId, goal, taskId, rating })
      })
      if (!response.ok) throw new Error(await response.text())
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) {
        sidebar.value.feedback = rating
        showMessage('反馈已记录')
      }
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) {
        showMessage(`❌ ${error.message}`, true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, taskId)) sidebar.value.feedbackLoading = false
    }
  }

  const retryPlayback = () => {
    if (sidebar.value.mediaId && !sidebar.value.playbackLoading) {
      loadPlayback(sidebar.value.mediaId)
    }
  }

  const handlePlaybackError = () => {
    if (!sidebar.value.playbackUrl) return
    sidebar.value.playbackUrl = ''
    sidebar.value.playbackError = '视频无法播放：可能是播放地址不可用，或视频编码不受当前浏览器支持。请重新加载；链接导入的视频可重新导入后再试。'
  }

  const resetWorkspace = () => {
    requestedChecks.clear()
    workspaceVersion += 1
    historyRequestVersion += 1
    evidenceRequestVersion += 1
    sidebar.value = createSidebarState()
  }

  const discardMediaWorkspace = mediaId => {
    taskStreams.stopMedia(mediaId)
    try {
      localStorage.removeItem(goalDraftKey(mediaId))
      localStorage.removeItem(taskDraftKey(mediaId))
    } catch {
      // Storage being unavailable should not block media deletion.
    }
    if (sidebar.value.mediaId === mediaId) resetWorkspace()
  }

  return {
    sidebar,
    goalPresets: GOAL_PRESETS,
    traceStages,
    renderedMarkdown,
    checkOriginal,
    transcribe,
    closeSidebar,
    openAgent,
    submitAgent,
    startNewAnalysis,
    showDemoResult,
    startPlanEdit,
    cancelPlanEdit,
    addPlanTask,
    removePlanTask,
    rerunWithPlan,
    submitFollowUp,
    searchEvidence,
    sendFeedback,
    retryPlayback,
    handlePlaybackError,
    resetWorkspace,
    discardMediaWorkspace,
    formatPercent: value => `${Math.round((Number(value) || 0) * 100)}%`
  }
}

async function readSettledJson(result) {
  if (result.status !== 'fulfilled' || !result.value.ok) return null
  try {
    return await result.value.json()
  } catch (error) {
    console.warn('Agent metadata response is invalid', error)
    return null
  }
}

function analysisScope(goal, taskId) {
  return taskId || goal
}

function formatDuration(value) {
  const milliseconds = Number(value) || 0
  if (milliseconds < 1000) return `${Math.round(milliseconds)} 毫秒`
  return `${(milliseconds / 1000).toFixed(milliseconds < 10_000 ? 1 : 0)} 秒`
}

function goalDraftKey(mediaId) {
  return `ai-video-analyzer:goal:${mediaId}`
}

function loadGoalDraft(mediaId) {
  try {
    return localStorage.getItem(goalDraftKey(mediaId)) || DEFAULT_GOAL
  } catch {
    return DEFAULT_GOAL
  }
}

function saveGoalDraft(mediaId, goal) {
  if (!mediaId || !goal?.trim()) return
  try {
    localStorage.setItem(goalDraftKey(mediaId), goal.trim())
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}

function taskDraftKey(mediaId) {
  return 'ai-video-analyzer:task:' + mediaId
}

function loadTaskDraft(mediaId, goal) {
  try {
    const draft = JSON.parse(localStorage.getItem(taskDraftKey(mediaId)))
    return draft?.goal === goal ? draft.taskId : ''
  } catch { return '' }
}

function saveTaskDraft(mediaId, goal, taskId) {
  try { localStorage.setItem(taskDraftKey(mediaId), JSON.stringify({ goal, taskId })) }
  catch { /* Private browsing can disable storage. */ }
}
