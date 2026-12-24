import { API_BASE } from './lib/config.js'
import { normalizeHttpUrl, isSameVideo, parseVideoUrl, withTimestamp } from './lib/urlParser.js'
import { consumeTaskStream, isTerminalTaskEvent } from './lib/sseParser.js'
import { renderResult } from './lib/markdownView.js'
import { ANALYSIS_STAGES, analysisStageLabelOf, analysisStageOf } from './lib/stageProgress.js'

const TOKEN_KEY = 'authToken'
const TASK_KEY = 'ai-video-analyzer:sidepanel:analysis'
const DEFAULT_GOAL = '理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议'
const MAX_RECONNECT = 3
const STAGES = ANALYSIS_STAGES

const $ = id => document.getElementById(id)
const els = {
  topStatus: $('top-status'),
  notice: $('notice'),
  loginView: $('login-view'),
  loginForm: $('login-form'),
  loginUsername: $('login-username'),
  loginPassword: $('login-password'),
  loginSubmit: $('login-submit'),
  readyView: $('ready-view'),
  videoUrl: $('video-url'),
  grabBtn: $('grab-btn'),
  goal: $('goal'),
  submitBtn: $('submit-btn'),
  runningView: $('running-view'),
  stageList: $('stage-list'),
  statusMessage: $('status-message'),
  result: $('result'),
  backBtn: $('back-btn')
}

let onAuthExpired = () => {}
let streamController = null
let noticeTimer = null
let lastProgressStage = null
let operationVersion = 0
let prepared = null
let sourceVideoUrl = ''

async function getToken() {
  const data = await chrome.storage.local.get(TOKEN_KEY)
  return data[TOKEN_KEY] || null
}

async function setToken(token) {
  await chrome.storage.local.set({ [TOKEN_KEY]: token })
}

async function clearToken() {
  await chrome.storage.local.remove(TOKEN_KEY)
}

function isEnvelope(payload) {
  return payload !== null
    && typeof payload === 'object'
    && !Array.isArray(payload)
    && typeof payload.code === 'number'
    && 'message' in payload
}

function dataAsText(data) {
  if (data === null || data === undefined) return ''
  return typeof data === 'string' ? data : JSON.stringify(data)
}

function unwrap(response, envelope) {
  const payload = envelope.data ?? null
  return {
    ok: response.ok,
    status: response.status,
    headers: response.headers,
    json: async () => payload,
    text: async () => (response.ok ? dataAsText(payload) : (envelope.message || ''))
  }
}

async function apiRequest(path, options = {}) {
  const headers = new Headers(options.headers || {})
  const token = await getToken()
  if (token) headers.set('Authorization', `Bearer ${token}`)

  let response
  try {
    response = await fetch(`${API_BASE}${path}`, { ...options, headers })
  } catch (error) {
    if (error?.name === 'AbortError') throw error
    throw new Error(`无法连接后端服务（${API_BASE}），请先启动 server`, { cause: error })
  }
  if (response.status === 401 && token && token === await getToken() && !path.startsWith('/user/')) {
    await clearToken()
    onAuthExpired()
  }

  const contentType = response.headers.get('content-type') || ''
  if (!contentType.includes('application/json')) return response

  let envelope
  try {
    envelope = await response.clone().json()
  } catch {
    return response
  }
  if (!isEnvelope(envelope)) return response
  return unwrap(response, envelope)
}

async function requestJson(path, options) {
  const response = await apiRequest(path, options)
  if (!response.ok) {
    const error = new Error((await response.text()) || `请求失败（HTTP ${response.status}）`)
    error.status = response.status
    throw error
  }
  return response.json()
}

// 4xx 中除请求超时与限流外都不会自行恢复，继续重连只是空转（同 client 端策略）。
function isTerminalStatus(status) {
  return status >= 400 && status < 500 && status !== 408 && status !== 429
}

function showNotice(text, isError = false) {
  clearTimeout(noticeTimer)
  els.notice.textContent = text
  els.notice.classList.toggle('error', isError)
  els.notice.hidden = false
  if (!isError) {
    noticeTimer = setTimeout(() => {
      els.notice.hidden = true
    }, 4000)
  }
}

function showView(name) {
  els.loginView.hidden = name !== 'login'
  els.readyView.hidden = name !== 'ready'
  els.runningView.hidden = name !== 'running'
}

function setBusy(busy) {
  els.submitBtn.disabled = busy
  els.grabBtn.disabled = busy
  els.loginSubmit.disabled = busy
}

function renderStageList() {
  els.stageList.replaceChildren(...STAGES.map(([key, label]) => {
    const li = document.createElement('li')
    li.dataset.stage = key
    li.textContent = label
    return li
  }))
}

function markStages(currentStage, failed = false) {
  const currentIndex = STAGES.findIndex(([key]) => key === currentStage)
  for (const li of els.stageList.children) {
    const index = STAGES.findIndex(([key]) => key === li.dataset.stage)
    li.classList.toggle('done', !failed && currentIndex >= 0 && index < currentIndex)
    li.classList.toggle('active', !failed && index === currentIndex)
    li.classList.toggle('failed', failed && index === currentIndex)
  }
}

function resetRunningView() {
  els.statusMessage.textContent = ''
  els.result.replaceChildren()
  els.result.className = 'result'
  els.backBtn.hidden = true
  lastProgressStage = null
  markStages(null)
  setTopStatus('')
}

function stopStream() {
  streamController?.abort()
  streamController = null
}

function setTopStatus(text) {
  els.topStatus.textContent = text
}

function finishRunning({ failed, text, warning = '' }) {
  els.result.replaceChildren()
  if (failed) {
    // 失败信息是后端给的纯文本，直接作为文本节点放入，不做 Markdown 解析。
    els.result.textContent = text
  } else {
    els.result.append(renderResult(text, { onSeek: seekTo }))
  }
  els.result.className = `result visible${failed ? ' failed' : ''}`
  els.statusMessage.textContent = warning
  els.backBtn.hidden = false
  setBusy(false)
  setTopStatus(failed ? '分析失败' : warning ? '部分完成' : '分析完成')
}

/**
 * 点击结果里的时间戳胶囊时，把当前标签页跳到视频对应位置。
 * 跳转前先确认当前页确实是本次分析的那个视频 —— 分析期间用户可能已经切到别的页面，
 * 在无关页面上做 t 参数跳转既无意义也可能覆盖用户正在看的内容。
 */
async function seekTo(seconds) {
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true })
    if (!tab?.url || !isSameVideo(tab.url, sourceVideoUrl)) {
      showNotice('当前标签页不是本次分析的视频，无法跳转', true)
      return
    }
    const target = withTimestamp(tab.url, seconds)
    if (!target) {
      showNotice('无法为该地址生成跳转链接', true)
      return
    }
    await chrome.tabs.update(tab.id, { url: target })
  } catch {
    showNotice('无法访问当前标签页，请重新打开视频页面后重试', true)
  }
}

function handleTaskEvent(event) {
  const { state, stage, message, result } = event
  const progressStage = analysisStageOf(stage)
  if (progressStage) {
    lastProgressStage = progressStage
    markStages(progressStage)
  }
  if (['COMPLETED', 'PARTIAL'].includes(state)) {
    for (const li of els.stageList.children) {
      li.classList.remove('active', 'failed')
      li.classList.add('done')
    }
    stopStream()
    finishRunning({
      failed: false,
      warning: state === 'PARTIAL' ? message || '请核对来源说明' : '',
      text: typeof result === 'string' ? result : JSON.stringify(result, null, 2)
    })
  } else if (state === 'FAILED') {
    if (lastProgressStage) markStages(lastProgressStage, true)
    stopStream()
    finishRunning({ failed: true, text: message || '分析失败，请稍后重试' })
  } else {
    els.statusMessage.textContent = message
      || (state === 'QUEUED' ? '任务已受理，排队中…' : '分析进行中…')
    const stageLabel = analysisStageLabelOf(stage)
    setTopStatus(stageLabel || '处理中…')
  }
}

function sleep(delay, signal) {
  if (signal.aborted) return Promise.resolve()
  return new Promise(resolve => {
    const timer = setTimeout(finish, delay)
    signal.addEventListener('abort', finish, { once: true })

    function finish() {
      clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
  })
}

function startStream(mediaId, goal, taskId) {
  stopStream()
  const controller = new AbortController()
  streamController = controller
  const isActive = () => streamController === controller && !controller.signal.aborted
  let attempt = 0
  const params = new URLSearchParams({ id: String(mediaId), goal, taskId })

  const run = async () => {
    while (isActive() && attempt < MAX_RECONNECT) {
      try {
        const response = await apiRequest(`/analysis/analysis-events?${params}`, {
          headers: { Accept: 'text/event-stream' },
          signal: controller.signal
        })
        if (!isActive()) {
          await response.body?.cancel().catch(() => {})
          return
        }
        if (!response.ok) {
          const error = new Error(
            (await response.text()) || `事件流连接失败（HTTP ${response.status}）`)
          if (!isActive()) return
          if (isTerminalStatus(response.status)) {
            finishRunning({ failed: true, text: error.message })
            return
          }
          throw error
        }
        if (!response.body) throw new Error('服务端未返回事件流')
        const terminal = await consumeTaskStream(response.body, async event => {
          if (!isActive()) return
          attempt = 0
          if (['COMPLETED', 'PARTIAL'].includes(event.state) && !event.result) {
            event = await requestJson('/analysis/analysis-status?' + params, { signal: controller.signal })
          }
          if (isActive()) handleTaskEvent(event)
        }, controller.signal)
        if (terminal) return
      } catch (error) {
        if (!isActive() || error?.name === 'AbortError') return
      }
      try {
        const current = await requestJson('/analysis/analysis-status?' + params, { signal: controller.signal })
        if (isActive()) handleTaskEvent(current)
        if (!isActive()) return
      } catch (error) {
        if (!isActive()) return
        if (isTerminalStatus(error.status)) {
          rememberAnalysis(null)
          finishRunning({ failed: true, text: error.message })
          return
        }
      }
      const delay = Math.min(15000, 1000 * 2 ** attempt++)
      els.statusMessage.textContent = `连接中断，${Math.round(delay / 1000)} 秒后重连（第 ${attempt} 次）…`
      await sleep(delay, controller.signal)
    }
    if (isActive()) {
      finishRunning({ failed: true, text: '暂时无法读取进度，请刷新侧栏继续查询原任务' })
    }
  }

  run().catch(error => {
    if (isActive()) finishRunning({ failed: true, text: error.message || '任务连接异常，请稍后重试' })
  })
}

// 仅在当前侧栏会话保存回执，不缓存正文。刷新先按原任务 ID 查询，不重复提交。
function rememberAnalysis(receipt) {
  try {
    if (receipt) sessionStorage.setItem(TASK_KEY, JSON.stringify(receipt))
    else sessionStorage.removeItem(TASK_KEY)
  } catch { /* 存储不可用时仍可继续当前任务。 */ }
}

async function restoreAnalysis() {
  let receipt
  try { receipt = JSON.parse(sessionStorage.getItem(TASK_KEY)) } catch { return false }
  if (!receipt?.taskId) return false
  const { mediaId, taskId, goal, url } = receipt
  const version = ++operationVersion
  showView('running')
  setBusy(true)
  resetRunningView()
  els.statusMessage.textContent = '正在读取原任务…'
  sourceVideoUrl = url
  try {
    const params = new URLSearchParams({ id: String(mediaId), taskId, goal })
    const status = await requestJson('/analysis/analysis-status?' + params)
    if (version !== operationVersion) return true
    els.videoUrl.value = url
    els.goal.value = goal
    prepared = { id: mediaId, url }
    els.submitBtn.textContent = '提交分析'
    handleTaskEvent(status)
    if (isTerminalTaskEvent(status)) return true
  } catch (error) {
    if (version !== operationVersion) return true
    if (isTerminalStatus(error.status)) {
      rememberAnalysis(null)
      finishRunning({ failed: true, text: error.message })
      return true
    }
  }
  startStream(mediaId, goal, taskId)
  return true
}

async function prefillFromActiveTab() {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true })
  if (!tab?.url) return null
  const parsed = parseVideoUrl(tab.url)
  return parsed.ok ? parsed.url : null
}

async function enterReadyView({ silentPrefill = false } = {}) {
  const version = operationVersion
  const previousUrl = els.videoUrl.value
  showView('ready')
  if (!els.goal.value) els.goal.value = DEFAULT_GOAL
  try {
    const url = await prefillFromActiveTab()
    if (version !== operationVersion || els.readyView.hidden || els.videoUrl.value !== previousUrl) return
    if (url) {
      els.videoUrl.value = url
      if (!silentPrefill) showNotice('已抓取当前页视频链接')
    } else if (!silentPrefill) {
      showNotice('未能识别当前页面的视频链接，请手动粘贴', true)
    }
  } catch {
    if (version === operationVersion && !silentPrefill) {
      showNotice('无法读取当前标签页，请手动粘贴视频链接', true)
    }
  }
}

function clearPrepared() {
  prepared = null
  els.submitBtn.textContent = '导入视频'
}

async function importVideo(url, version) {
  const form = new FormData()
  form.append('url', url)
  const receipt = await requestJson('/media/upload-url', { method: 'POST', body: form })
  if (version !== operationVersion) return
  if (!receipt.importTaskId) return receipt.media || receipt
  const controller = new AbortController()
  streamController = controller
  const signal = controller.signal
  const path = '/media/imports/' + encodeURIComponent(receipt.importTaskId)
  let attempt = 0
  try {
    while (!signal.aborted && version === operationVersion) {
      let status
      try {
        status = await requestJson(path, { signal })
      } catch (error) {
        if (signal.aborted || version !== operationVersion) return
        if (isTerminalStatus(error.status)) throw error
        const delay = Math.min(15000, 1000 * 2 ** attempt++)
        els.statusMessage.textContent = `暂时无法读取导入进度，${delay / 1000} 秒后重试原任务…`
        els.backBtn.hidden = false
        await sleep(delay, signal)
        continue
      }
      if (signal.aborted || version !== operationVersion) return
      attempt = 0
      if (status.event.state === 'FAILED') throw new Error(status.event.message)
      if (status.media) return status.media
      els.statusMessage.textContent = status.event.message
      try {
        const response = await apiRequest(path + '/events', { headers: { Accept: 'text/event-stream' }, signal })
        if (!response.ok) {
          const error = new Error(await response.text())
          error.status = response.status
          throw error
        }
        const terminal = await consumeTaskStream(response.body, event => {
          if (!signal.aborted) els.statusMessage.textContent = event.message
        }, signal)
        if (!terminal) await sleep(1000, signal)
      } catch (error) {
        if (isTerminalStatus(error.status)) throw error
        await sleep(1000, signal)
      }
    }
  } finally { if (streamController === controller) stopStream() }
}

async function submitAnalysis() {
  if (els.submitBtn.disabled) return
  const url = normalizeHttpUrl(els.videoUrl.value)
  const goal = els.goal.value.trim()
  if (!url) {
    showNotice('请填写合法的 http/https 视频链接', true)
    return
  }
  if (prepared?.url !== url) clearPrepared()
  if (prepared && !goal) {
    showNotice('请填写分析目标', true)
    return
  }
  if (goal.length > 500) {
    showNotice('分析目标不能超过 500 字', true)
    return
  }
  const version = ++operationVersion
  sourceVideoUrl = url
  els.videoUrl.value = url
  setBusy(true)
  showView('running')
  resetRunningView()
  setTopStatus('处理中…')
  els.statusMessage.textContent = '正在登记视频链接…'
  try {
    if (!prepared) {
      const media = await importVideo(url, version)
      if (version !== operationVersion) return
      if (!media?.id) throw new Error('未收到视频编号')
      showView('ready')
      setBusy(false)
      if (media.status === 'REFERENCE') {
        setTopStatus('仅资料')
        showNotice('已登记来源，可在工作台查看资料。分析需要有权使用的原片。')
      } else {
        prepared = { url, id: media.id }
        els.submitBtn.textContent = '提交分析'
        setTopStatus('视频已就绪')
        showNotice('请确认分析目标，然后提交分析。')
      }
      return
    }
    const mediaId = prepared.id
    const params = new URLSearchParams({ id: String(mediaId), goal })
    const receipt = await requestJson('/analysis/ai?' + params, { method: 'POST' })
    if (version !== operationVersion) return
    if (!receipt?.taskId) throw new Error('未收到分析任务编号')
    rememberAnalysis({ mediaId, url, goal, taskId: receipt.taskId })
    els.statusMessage.textContent = '分析任务已提交'
    startStream(mediaId, goal, receipt.taskId)
  } catch (error) {
    if (version !== operationVersion) return
    showView('ready')
    setBusy(false)
    showNotice(error.message || String(error), true)
  }
}

async function handleLogin(event) {
  event.preventDefault()
  if (els.loginSubmit.disabled) return
  const username = els.loginUsername.value.trim()
  const password = els.loginPassword.value
  if (!username || !password) {
    showNotice('请输入用户名和密码', true)
    return
  }
  setBusy(true)
  const version = ++operationVersion
  try {
    const data = await requestJson('/user/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password })
    })
    if (version !== operationVersion) return
    if (!data?.token) throw new Error('登录接口未返回有效令牌')
    await setToken(data.token)
    els.loginPassword.value = ''
    await enterReadyView({ silentPrefill: true })
  } catch (error) {
    showNotice(error.message || String(error), true)
  } finally {
    setBusy(false)
  }
}

async function init() {
  renderStageList()
  onAuthExpired = () => {
    operationVersion += 1
    rememberAnalysis(null)
    clearPrepared()
    stopStream()
    resetRunningView()
    els.videoUrl.value = els.goal.value = sourceVideoUrl = ''
    setBusy(false)
    showView('login')
    showNotice('登录已过期，请重新登录', true)
  }
  chrome.storage.onChanged?.addListener((changes, area) => {
    const token = changes[TOKEN_KEY]
    if (area !== 'local' || !token?.oldValue || token.oldValue === token.newValue) return
    onAuthExpired()
    if (token.newValue) {
      showNotice('登录账号已变更')
      enterReadyView({ silentPrefill: true })
    }
  })

  els.loginForm.addEventListener('submit', handleLogin)
  els.grabBtn.addEventListener('click', () => enterReadyView())
  els.videoUrl.addEventListener('input', clearPrepared)
  els.submitBtn.addEventListener('click', submitAnalysis)
  els.backBtn.addEventListener('click', () => {
    operationVersion += 1
    rememberAnalysis(null)
    stopStream()
    setBusy(false)
    showView('ready')
  })

  if (await getToken()) {
    if (!await restoreAnalysis()) await enterReadyView({ silentPrefill: true })
  } else {
    rememberAnalysis(null)
    showView('login')
  }
}

init().catch(error => showNotice(error.message || '初始化失败，请重新打开扩展', true))
