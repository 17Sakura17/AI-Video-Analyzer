<template>
  <section class="kb" aria-labelledby="kb-title">
    <header class="page-heading">
      <div>
        <div class="kicker"><i></i>视频知识库</div>
        <h1 id="kb-title">跨视频对比</h1>
        <p>选择同一知识库中的视频，围绕一个问题对比分析。</p>
      </div>
      <button @click="$emit('close')">返回工作台</button>
    </header>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <button v-if="retryJob" :disabled="busy || saving" @click="restore(retryJob, epoch)">重新读取原任务</button>
    <div class="columns">
      <aside>
        <h2 class="collection">选择素材</h2>
        <form class="row" @submit.prevent="create">
          <input v-model.trim="name" aria-label="新知识库名称" maxlength="80" placeholder="新知识库名称" />
          <button :disabled="!name || saving" class="lime">创建</button>
        </form>
        <template v-if="current">
          <div class="row divider">
            <select aria-label="切换知识库" :value="current.id" :disabled="saving" @change="switchTo(Number($event.target.value))">
              <option v-for="lib in libraries" :key="lib.id" :value="lib.id">{{ lib.name }}</option>
            </select>
            <button class="delete" :disabled="saving || busy" @click="removeLibrary">删除库</button>
          </div>
          <div class="row">
            <select v-model="pick" aria-label="从视频资料库添加">
              <option value="">{{ available.length ? '从资料库添加视频' : '没有更多可添加视频' }}</option>
              <option v-for="m in available" :key="m.id" :value="m.id">{{ m.filename }}</option>
            </select>
            <button :disabled="!pick || saving || busy" @click="change(pick, true)">添加</button>
          </div>
          <div class="row summary"><h3>库内视频 · {{ current.mediaIds.length }}</h3><small>已选 {{ chosen.length }} / 3</small></div>
          <p v-if="!current.mediaIds.length">添加已有视频，再选择本次要分析的内容。</p>
          <div class="members">
            <div v-for="id in current.mediaIds" :key="id" class="member" :class="{ active: chosen.includes(id) }">
              <label>
                <input type="checkbox" v-model="chosen" :value="id"
                       :disabled="busy || saving || (!chosen.includes(id) && chosen.length >= 3)" />
                <span>
                  <b v-if="chosen.includes(id)">视频{{ chosen.indexOf(id) + 1 }} · </b>{{ mediaById.get(id)?.filename || '#' + id }}
                  <em v-if="mediaById.get(id)?.status === 'REFERENCE'">仅资料</em>
                </span>
              </label>
              <button :disabled="busy || saving" @click="change(id, false)" :aria-label="'移除 ' + mediaById.get(id)?.filename">移除</button>
            </div>
          </div>
        </template>
        <p v-else>创建知识库后，可以随时添加或移除视频。删除知识库会保留原视频。</p>
      </aside>
      <article>
        <form @submit.prevent="ask">
          <div class="row"><h2>希望对照哪些内容？</h2><small>自动选择策略</small></div>
          <textarea v-model="question" rows="3" maxlength="1000" :disabled="busy" aria-label="分析问题"
                    placeholder="例如，这些视频分别提出了哪些方案？对比它们的共同点和分歧。" />
          <label><input v-model="ordered" type="checkbox" :disabled="busy" /> 按勾选顺序分析</label>
          <FactToggle v-model="factCheck" :text="question" :disabled="busy" />
          <div class="row">
            <p>选择 1～3 个视频，按勾选顺序编号</p>
            <button class="lime" :disabled="busy || saving || !chosen.length || !question.trim()">
              {{ busy ? '分析中…' : '开始分析 →' }}
            </button>
          </div>
        </form>
        <div v-if="job" class="result">
          <p role="status" :class="{error: job.event.state === 'FAILED'}"><i v-if="busy"></i>{{ partialNotice(job.event) || job.event.message }}</p>
          <template v-if="job.answer">
            <div class="row divider">
              <small>{{ { STUFF: '证据问答 · Stuff', PEC: '深度分析 · PEC', MAP_REDUCE: '观点对比 · Map-Reduce' }[job.answer.strategy] }}</small>
              <button @click="copyLink">{{ linkLabel }}</button>
            </div>
            <h2>{{ job.request.question }}</h2>
            <p v-for="(id, i) in job.request.mediaIds" :key="id">视频{{ i + 1 }} · {{ mediaById.get(id)?.filename || '#' + id }}</p>
            <div v-for="(section,i) in job.answer.sections" :key="i" class="answer">
              <h3>{{ section.heading }}</h3>
              <div>{{ section.text }}</div>
              <button v-for="refId in section.refs" :key="refId" class="cite" @click="inspect(refId)">
                {{ label(byRef.get(refId)) }}
              </button>
            </div>
            <div class="divider" v-if="job.answer.notes.length">
              <h3>来源与限制</h3>
              <p v-for="note in job.answer.notes" :key="note">{{ note }}</p>
            </div>
            <details v-for="e in job.answer.evidence" :key="e.ref" :ref="el => register(e.ref, el)">
              <summary>{{ label(e) }} · {{ e.name }}</summary>
              <p class="quote">{{ e.original.content }}</p>
              <p>{{ e.original.evidenceId }}</p>
              <button v-if="e.original.startMs != null" @click="play(e)">从 {{ time(e.original.startMs) }} 回看 ↗</button>
            </details>
            <p v-if="checking" role="status">正在联网核查视频中的事实…</p>
            <div v-if="report" class="divider markdown-content" v-html="renderMarkdown(report)"></div>
            <button v-if="!checking" @click="checkOriginal(epoch, false)">{{ report ? '再次核查（优先复用缓存）' : '联网核查原回答' }}</button>
          </template>
        </div>
        <div class="hint" v-else>
          <h3>用一个具体问题试试</h3>
          <button type="button" class="suggestion" v-for="q in examples" :key="q" @click="question = q">{{ q }} <span>↗</span></button>
          <p>选中问题后可以编辑。引用会注明视频和来源，片中证据可以按时间戳回看。</p>
        </div>
      </article>
    </div>
    <dialog ref="dialog" @close="clip = ''">
      <div class="row"><h3>{{ clipName }}</h3><button @click="dialog.close()">关闭</button></div>
      <video v-if="clip" :src="clip" controls autoplay playsinline></video>
    </dialog>
  </section>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'
import { createTaskStreams } from './taskEvents.js'
import { isTerminalStatus, partialNotice } from './taskEventsPolicy.js'
import { readLibraryJob } from './libraryJob.js'
import FactToggle from './FactToggle.vue'
import { wantsCheck, requestCheck } from './factCheck.js'
import { renderMarkdown } from './markdown.js'

const props = defineProps({ userId: Number, media: Array })
defineEmits(['close'])
const examples = [
  '对比各视频的核心结论，分别给出支持它们的原话与时间戳。',
  '哪些数据采用了不同的前提或统计口径？请分开列出作者观点和观众意见。'
]
const root = '/media/libraries'
const libraries = ref([]), active = ref(null), chosen = ref([]), pick = ref('')
const ordered = ref(false)
const question = ref(''), name = ref(''), job = ref(null), error = ref('')
const retryJob = ref('')
const factCheck = ref(false), report = ref(''), checking = ref(false)
let submittedCheck = null
const busy = ref(false), saving = ref(false), linkLabel = ref('复制结果链接')
const dialog = ref(null), clip = ref(''), clipName = ref('')
const current = computed(() => libraries.value.find(l => l.id === active.value))
const mediaById = computed(() => new Map(props.media.map(m => [m.id, m])))
const available = computed(() => props.media.filter(m => !current.value?.mediaIds.includes(m.id)))
const byRef = computed(() => new Map((job.value?.answer?.evidence || []).map(e => [e.ref, e])))
const details = new Map()
const streams = createTaskStreams()
const session = captureAuthSession()
const url = new URL(location.href)
let epoch = 0
const storeKey = () => 'library:last:' + props.userId + ':' + active.value
const register = (key, el) => el ? details.set(key, el) : details.delete(key)
const time = ms => [Math.floor(ms / 60000), Math.floor(ms / 1000) % 60].map(n => String(n).padStart(2,'0')).join(':')
function label(e) {
  if (!e) return ''
  const item = e.original
  return e.video + ' · ' + item.sourceType + (item.startMs == null ? '' : ' ' + time(item.startMs))
}
function inspect(id) {
  const el = details.get(id)
  if (el) { el.open = true; el.scrollIntoView({ block: 'center', behavior: 'smooth' }) }
}
async function request(path, options) {
  const response = await apiRequest(path, options)
  if (!response.ok) throw new Error((await response.text()) || '请求失败')
  if (!session()) throw new Error('登录状态已变更')
  return response.json()
}
function reset() {
  retryJob.value = ''
  submittedCheck = null
  report.value = ''
  checking.value = false
  epoch++
  streams.stopAll()
  busy.value = false
  error.value = ''
  job.value = null
  linkLabel.value = '复制结果链接'
}
function switchTo(id, task) {
  reset()
  factCheck.value = false
  active.value = id
  chosen.value = []
  ordered.value = false
  pick.value = question.value = ''
  const last = task || sessionStorage.getItem(storeKey())
  if (current.value && last && /^(?:[a-f0-9]{64}|[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})$/.test(last)) restore(last, epoch)
}
async function mutate(action) {
  if (saving.value) return
  saving.value = true
  error.value = ''
  try { await action() } catch (e) { error.value = e.message }
  finally { saving.value = false }
}
function create() {
  mutate(async () => {
    const created = await request(root + '?name=' + encodeURIComponent(name.value), { method: 'POST' })
    libraries.value.unshift(created)
    name.value = ''
    switchTo(created.id)
  })
}
function removeLibrary() {
  if (!confirm('确定删除“' + current.value.name + '”？原视频将保留。')) return
  mutate(async () => {
    await request(root + '/' + active.value, { method: 'DELETE' })
    sessionStorage.removeItem(storeKey())
    libraries.value = libraries.value.filter(l => l.id !== active.value)
    switchTo(libraries.value[0]?.id)
  })
}
function change(id, add) {
  mutate(async () => {
    await request(root + '/' + active.value + '/members/' + id, { method: add ? 'POST' : 'DELETE' })
    if (add) current.value.mediaIds.push(id)
    else {
      current.value.mediaIds = current.value.mediaIds.filter(n => n !== id)
      chosen.value = chosen.value.filter(n => n !== id)
      if (job.value?.request.mediaIds.includes(id)) { sessionStorage.removeItem(storeKey()); reset() }
    }
    pick.value = ''
  })
}
let checkVersion = 0
async function checkOriginal(version, readOnly) {
  const pending = ++checkVersion
  checking.value = !readOnly
  const note = await requestCheck({ library: active.value, job: job.value.id }, readOnly)
  if (version !== epoch || pending !== checkVersion || !session()) return
  report.value = note
  checking.value = false
}
function follow(data, version) {
  if (version !== epoch) return
  job.value = data
  sessionStorage.setItem(storeKey(), data.id)
  busy.value = !['COMPLETED','PARTIAL','FAILED'].includes(data.event.state)
  if (!busy.value) {
    if (data.answer && submittedCheck !== false) {
      checkOriginal(version, submittedCheck === null)
    }
    return
  }
  const path = root + '/' + active.value + '/jobs/' + data.id
  streams.start(active.value, 'library', data.id, path + '/events', async event => {
    if (version !== epoch) return
    job.value.event = event
    error.value = ''
    if (['COMPLETED', 'PARTIAL'].includes(event.state)) await restore(data.id, version)
    if (event.state === 'FAILED') busy.value = false
  }, async (e, attempt, terminal) => {
    if (version !== epoch) return
    error.value = terminal ? e.message : '正在重新连接进度…'
    if (terminal) { busy.value = false; return }
    const activeJob = () => version === epoch && session()
    try {
      const latest = await readLibraryJob(active.value, data.id, storeKey(), activeJob)
      if (!activeJob() || !latest.event) return
      if (['COMPLETED', 'PARTIAL', 'FAILED'].includes(latest.event.state)) {
        streams.stop(active.value, 'library', data.id)
        error.value = ''
        follow(latest, version)
      }
    } catch (errorReadingJob) {
      if (!activeJob() || !isTerminalStatus(errorReadingJob.status)) return
      streams.stop(active.value, 'library', data.id)
      error.value = errorReadingJob.message
      busy.value = false
    }
  })
}
async function restore(id, version) {
  const current = () => version === epoch && session()
  retryJob.value = ''
  error.value = ''
  busy.value = true
  try {
    const data = await readLibraryJob(active.value, id, storeKey(), current)
    if (!current()) return
    chosen.value = [...data.request.mediaIds]
    ordered.value = Boolean(data.request.ordered)
    question.value = data.request.question
    follow(data, version)
  } catch (e) {
    if (!current()) return
    if (!isTerminalStatus(e.status)) retryJob.value = id
    error.value = e.message
    busy.value = false
  }
}
async function ask() {
  if (busy.value || !chosen.value.length || !question.value.trim()) return
  reset()
  submittedCheck = wantsCheck(question.value, factCheck.value)
  const version = epoch
  busy.value = true
  try {
    const data = await request(root + '/' + active.value + '/jobs', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mediaIds: chosen.value, ordered: ordered.value, question: question.value.trim() })
    })
    follow(data, version)
  } catch (e) {
    if (version === epoch) { busy.value = false; error.value = e.message }
  }
}
async function play(e) {
  try {
    const version = epoch
    const src = await request('/media/playback?id=' + e.original.mediaId)
    if (version !== epoch) return
    clipName.value = e.name
    clip.value = src + '#t=' + e.original.startMs / 1000
    dialog.value.showModal()
  } catch (e) { error.value = e.message }
}
async function copyLink() {
  try {
    await navigator.clipboard.writeText(location.origin + location.pathname + '?library=' + active.value + '&task=' + job.value.id)
    linkLabel.value = '已复制 · 仅本人可查看'
  } catch { error.value = '无法写入剪贴板' }
}
onMounted(() => mutate(async () => {
  libraries.value = await request(root)
  const target = libraries.value.find(l => l.id === Number(url.searchParams.get('library')))
  switchTo(target?.id || libraries.value[0]?.id, target && url.searchParams.get('task'))
  if (!target && url.searchParams.has('task')) error.value = '当前账号无法打开这个知识库，请确认登录账号或检查知识库是否已删除。'
}))
onUnmounted(reset)
</script>

<style scoped>
.kb { color: var(--text-main); overflow-wrap: anywhere; }
header, .row, .member, label { display:flex; align-items:center; justify-content:space-between; gap:12px; }
header { flex-wrap: wrap; }
h2 { font-size:19px; line-height:1.55; }
h3 { font-size:16px; }
small, b { color:var(--accent-lime); font-weight:600; }
small { letter-spacing:.06em; font-size:12px; }
.columns { display:grid; grid-template-columns:minmax(280px, .8fr) minmax(0, 1.7fr); gap:22px; align-items:start; }
aside, article, dialog { background:var(--bg-card); border:1px solid var(--border-tech); border-radius:var(--radius); box-shadow:var(--shadow-float); padding:24px; color:inherit; }
p, em { color:var(--text-sub); font-size:13px; line-height:1.8; margin:8px 0; }
.error { color:var(--danger); }
button, input, textarea, select { color:inherit; font:inherit; font-size:14px; padding:10px 12px; border:1px solid var(--border-tech); border-radius:8px; background:var(--bg-card); min-width:0; }
button { cursor:pointer; flex:none; }
button:hover, summary:hover { color:var(--accent-lime); border-color:var(--accent-lime); }
button:disabled { cursor:default; opacity:.45; }
input, select { flex:1; }
input:not([type=checkbox]), select, textarea { background:var(--bg-deep); }
button.lime:enabled:hover { background:#004b3c; }
.collection { margin-bottom:16px }
.suggestion { display:flex; justify-content:space-between; align-items:center; text-align:left; width:100%; margin-top:12px; gap:8px; line-height:1.7; background:var(--bg-deep) }
.suggestion span { color:var(--accent-lime) }
aside,article, .row { min-width:0 }
@media(max-width:600px) { .row { flex-wrap:wrap; gap:9px } .row input:not([type=checkbox]), .row select { width:100px } }
input[type=checkbox] { accent-color:var(--accent-lime); width:16px; height:16px; flex:none; }
button.lime { background:var(--accent-lime); border-color:var(--accent-lime); color:var(--text-inverse); font-weight:bold; }
textarea { resize:vertical; width:100%; margin:18px 0 8px; font-size:14px; line-height:1.65; padding:16px; }
.divider, .summary, details, .result, .hint { border-top:1px solid var(--border-tech); padding-top:18px; margin:18px 0; }
.members { max-height:55vh; overflow:auto; }
.member { border:1px solid transparent; padding:10px; border-radius:8px; font-size:14px; }
.member.active { background:var(--accent-soft); border-color:var(--accent-lime); }
label { cursor:pointer; flex:1; justify-content:flex-start; line-height:1.7; }
.member button, .delete { color:var(--text-sub); background:none; border:0; padding:5px; }
.member button:hover,.delete:hover { color:var(--danger); }
.answer { margin:24px 0; line-height:1.95; font-size:15px; }
.answer h3 { margin-bottom:6px; }
.cite { font-size:12px; color:var(--accent-lime); background:var(--accent-soft); border:none; padding:4px 9px; margin:10px 6px 0 0; }
summary { cursor:pointer; font-size:14px; }
.quote { font-size:15px; white-space:pre-wrap; color:var(--text-main); }
dialog { width:min(860px, 95%); margin:auto; }
dialog::backdrop { background:#000b; }
video { display:block; width:100%; max-height:70vh; margin-top:14px; }
i { display:inline-block; width:10px; height:10px; background:var(--accent-lime); border-radius:50%; margin-right:9px; }
@media(max-width:800px){ .columns { grid-template-columns:minmax(0, 1fr); } aside,article{ padding:16px; } }
</style>
