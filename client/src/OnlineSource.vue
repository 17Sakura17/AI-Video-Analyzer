<template>
  <details class="source" :open="initiallyOpen" @toggle="toggle">
    <summary>{{ platformName }} · 视频资料与评论</summary>
    <div class="body">
      <div class="bar">
        <a v-if="data" :href="data.originalUrl" target="_blank" rel="noopener noreferrer">原视频 ↗ {{ data.platformVideoId }}</a>
        <button :disabled="busy || data?.status === 'PENDING'" @click="load(0, !!data)">
          {{ data ? '重新采集' : '读取资料' }}
        </button>
      </div>
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="busy" role="status">加载中…</p>
      <template v-if="data">
        <p v-if="data.downloadStatus === 'DOWNLOADING'" role="status">原片下载中，资料可独立查看。</p>
        <p v-else-if="data.downloadStatus === 'FAILED'" role="alert">原片接入失败，资料采集不受影响。可重新提交同一链接重试下载。</p>
        <p v-else-if="data.downloadStatus === 'COMPLETED'" role="status">原片已就绪</p>
        <p v-if="data.status !== 'OK'" role="status">{{ label(data.status) }}</p>
        <template v-if="data.video">
          <h4>{{ data.video.title }}</h4>
          <small>{{ data.video.author }} · {{ date(data.video.publishedAtMs) }}</small>
          <p class="text" :class="{ truncated: !expanded }">{{ data.video.description || '暂无简介' }}</p>
          <button v-if="data.video.description?.length > 100 || data.video.description?.split('\n').length > 3"
                  class="expand" :aria-expanded="expanded" @click="expanded = !expanded">
            {{ expanded ? '收起简介' : '展开完整简介' }}
          </button>
          <small>{{ platformName }} 数据采集于 {{ date(data.fetchedAtMs) }}，保留 24 小时</small>
          <h4 ref="heading">用户评论 · 仅顶层</h4>
          <div v-if="offset || data.hasMore" class="bar">
            <button :disabled="busy || !offset" @click="load(offset - size)">上一页</button>
            <small aria-live="polite">第 {{ offset / size + 1 }} 页 · {{ offset + 1 }}–{{ offset + data.comments.length }} 条</small>
            <button :disabled="busy || !data.hasMore" @click="load(offset + size)">下一页</button>
          </div>
          <p v-if="data.commentStatus !== 'OK'">{{ label(data.commentStatus) }}</p>
          <p v-else-if="!data.comments.length">本页没有评论</p>
          <article v-for="row in data.comments" :key="row.commentId">
            <p class="text">{{ row.content }}</p>
            <small>{{ date(row.publishedAtMs) }}<template v-if="platform === 'YOUTUBE'"> · {{ row.likeCount }} 赞</template></small>
          </article>
          <div v-if="(offset || data.hasMore) && data.comments.length > 2" class="bar">
            <button :disabled="busy || !offset" @click="load(offset - size)">上一页</button>
            <button :disabled="busy || !data.hasMore" @click="load(offset + size)">下一页</button>
          </div>
        </template>
      </template>
      <small>展示 {{ platformName }} 公开资料。分析结果由本平台生成。删除条目只清除本地数据。</small>
    </div>
  </details>
</template>

<script setup>
import { computed, ref, onUnmounted, nextTick } from 'vue'
import { apiRequest, captureAuthSession } from './api'

const props = defineProps({ id: Number, initiallyOpen: Boolean, platform: String })
const platformName = computed(() => props.platform === 'BILIBILI' ? 'B 站' : 'YouTube')
const data = ref(null)
const busy = ref(false)
const error = ref('')
const offset = ref(0)
const expanded = ref(false)
const heading = ref(null)
const size = 10
let timer, version = 0
const date = ms => ms ? new Date(ms).toLocaleString('zh-CN') : '发布时间未知'
const label = status => ({
  NEW: '等待采集，可手动重试', PENDING: '正在采集…', NO_KEY: '服务端未配置 YouTube API Key',
  DISABLED: '视频评论已关闭', SKIPPED: '未采集评论', QUOTA: 'YouTube 配额不足或请求受限',
  DENIED: '接口访问被拒绝，请检查权限', UNAVAILABLE: '视频不可用或未公开',
  EMPTY: '暂无评论', UNKNOWN: '暂时无法确认评论是否可用', TIMEOUT: '采集超时，请稍后重试',
  PARTIAL: '采集提前结束，仅显示已获取的评论', FAILED: '采集失败，请稍后重试',
  RATE_LIMITED: '采集过于频繁，请稍后重试', EXPIRED: '资料已过期，请重新采集',
  PAGE_LIMIT: '已达到分页上限'
})[status] || '采集未完成，请稍后重试'

function cancel() {
  version++
  clearTimeout(timer)
  busy.value = false
  data.value = null
  expanded.value = false
  offset.value = 0
}
function toggle(event) {
  cancel()
  if (event.target.open) load(0)
}
onUnmounted(cancel)

async function load(start, refresh = false) {
  clearTimeout(timer)
  const session = captureAuthSession()
  const request = ++version
  const current = () => request === version && session()
  busy.value = true
  error.value = ''
  try {
    if (refresh) {
      const res = await apiRequest('/media/source/refresh?id=' + props.id, { method: 'POST' })
      if (!res.ok) throw new Error(await res.text())
      if (!current()) return
      data.value = null
    }
    const res = await apiRequest(`/media/source?id=${props.id}&offset=${start}&limit=${size}`)
    if (!res.ok) throw new Error(await res.text())
    const detail = await res.json()
    if (!current()) return
    const pageChanged = !refresh && data.value && start !== offset.value
    data.value = detail
    offset.value = start
    if (pageChanged) {
      await nextTick()
      if (!current()) return
      heading.value?.scrollIntoView({ block: 'nearest' })
    }
    if (detail.status === 'PENDING' || detail.downloadStatus === 'DOWNLOADING')
      timer = setTimeout(() => load(start), 2500)
    else if (detail.fetchedAtMs) timer = setTimeout(() => load(0),
      Math.max(60000, detail.fetchedAtMs + 86400000 - Date.now()))
  } catch (e) {
    if (current()) error.value = e.message
  } finally {
    if (current()) busy.value = false
  }
}
</script>

<style scoped>
.source { border-top: 1px solid var(--border-tech); font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; }
summary { padding: 14px 18px; cursor: pointer; color: var(--accent-lime); }
.body { padding: 0 18px 18px; max-height: 460px; overflow-y: auto; }
.bar { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 8px; }
a, button { color: var(--accent-lime); }
button { border: 1px solid var(--border-tech); padding: 5px 10px; border-radius: 6px; background: transparent; cursor: pointer; }
button:disabled { opacity: .45; cursor: default; }
h4 { margin: 14px 0 4px; font-size: 16px; }
small { color: var(--text-sub); }
article { border-top: 1px solid var(--border-tech); padding: 8px 0; }
.text { white-space: pre-wrap; margin: 6px 0; }
.truncated:has(+ .expand) { display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 3; overflow: hidden; }
.expand { display: block; padding: 0; border: none; margin-bottom: 8px; }
[role=alert] { color: var(--danger); }
</style>
