<template>
  <section class="source-box" aria-label="多源证据">
    <div class="source-head">
      <h2>
        <Glyph name="stack" />
        多源证据
      </h2>
      <button v-if="filtered" :disabled="panel.evidenceLoading" class="subtle" @click="clear">清除筛选</button>
      <span v-else>{{ demo ? '5 类示例来源' : '按可用来源检索' }}</span>
    </div>
    <form class="search-field" @submit.prevent="submit">
      <Glyph name="search" />
      <input
        v-model="panel.evidenceQuery"
        aria-label="视频证据检索"
        type="search"
        :readonly="panel.evidenceLoading"
        maxlength="500"
        :placeholder="demo ? '搜索“本金”“市值”或“保证”' : '检索视频、简介或评论'"
      />
      <button type="submit" :disabled="panel.evidenceLoading || !panel.evidenceQuery.trim()">
        {{ panel.evidenceLoading ? '检索中' : '定位证据' }}
      </button>
    </form>
    <div class="source-filters" role="group" aria-label="证据来源">
      <label
        v-for="(label, type) in sources"
        :key="type"
        :class="{ selected: panel.evidenceSources.includes(type) }"
      >
        <input
          type="checkbox"
          :disabled="panel.evidenceLoading"
          v-model="panel.evidenceSources"
          :value="type"
          @change="refine"
        />
        <Glyph v-if="panel.evidenceSources.includes(type)" name="tick" :size="13" />
        {{ label }}
      </label>
    </div>
    <p class="source-note" v-if="!demo && panel.evidenceSources.length">
      仅查勾选的来源。标题、简介和评论需相应资料和授权。
    </p>
    <div class="hits" aria-live="polite">
      <p v-if="panel.evidenceError">{{ panel.evidenceError }}</p>
      <template v-for="hit in matches" :key="hit.evidenceId || hit.source + hit.snippet">
        <component
          :is="hit.startMs == null ? 'div' : 'button'"
          class="hit"
          @click="hit.startMs == null || emit('seek', hit.startMs / 1000)"
        >
          <b v-if="hit.startMs != null">{{ stamp(hit.startMs / 1000) }}</b>
          <span>
            <small>
              {{ sources[hit.source] || hit.source || '视频证据'
              }}{{ demo && hit.source === 'COMMENT' ? ' · 示例' : '' }}
            </small>
            {{ hit.snippet || '该片段暂无文字' }}
          </span>
        </component>
      </template>
    </div>
    <p v-if="demo && !filtered" class="source-note">选择来源展开原文，或输入关键词检索。评论为演示数据。</p>
  </section>
</template>

<script setup>
import { computed, watch } from 'vue'
import { lesson, sampleNotes, stamp } from './demoData'
import Glyph from './Glyph.vue'
const props = defineProps({ panel: { type: Object, required: true }, demo: Boolean })
const emit = defineEmits(['search', 'seek'])
const sources = { ASR: '语音', OCR: '画面', TITLE: '标题', DESCRIPTION: '简介', COMMENT: '评论' }
const filtered = computed(() => props.panel.evidenceSources.length > 0 || props.panel.evidenceQuery.length > 0)
const matches = computed(() => {
  const p = props.panel
  if (!props.demo || p.evidenceQuery.trim()) return p.evidenceResults
  const fragments = lesson.chapters.flatMap((c) => [
    { source: 'ASR', snippet: c.voice, startMs: c.at * 1000 },
    { source: 'OCR', snippet: c.visual, startMs: c.at * 1000 }
  ])
  return [...fragments, ...sampleNotes].filter((v) => p.evidenceSources.includes(v.source))
})
function resetResults() {
  props.panel.evidenceResults = []
  props.panel.evidenceError = ''
}
function submit() {
  if (props.panel.evidenceQuery.trim()) emit('search')
}
function refine() {
  resetResults()
  submit()
}
function clear() {
  props.panel.evidenceQuery = ''
  props.panel.evidenceSources = []
  resetResults()
}
watch(() => props.panel.evidenceQuery, resetResults, { flush: 'sync' })
</script>

<style scoped>
.source-box {
  padding: 20px 22px;
}
.source-head,
.search-field,
.source-filters,
.source-filters label,
h2 {
  display: flex;
  align-items: center;
}
.source-head {
  justify-content: space-between;
  margin-bottom: 14px;
  font-size: 12px;
  color: var(--text-sub);
}
h2 {
  font-size: 17px;
  color: var(--text-main);
  gap: 8px;
}
h2 svg {
  color: var(--accent-lime);
}
.search-field {
  background: var(--bg-deep);
  border: 1px solid var(--border-tech);
  border-radius: 9px;
  padding: 6px 8px 6px 12px;
  gap: 8px;
  color: var(--text-sub);
}
.search-field:focus-within {
  border-color: var(--accent-lime);
}
.search-field input {
  border: 0;
  outline: 0;
  background: none;
  color: var(--text-main);
  flex: 1;
  min-width: 0;
  font-size: 14px;
}
.search-field button {
  color: var(--accent-lime);
  font-size: 13px;
  font-weight: 650;
  padding: 4px;
}
.source-filters {
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 12px;
}
.source-filters label {
  cursor: pointer;
  position: relative;
  font-size: 13px;
  border-radius: 7px;
  border: 1px solid var(--border-tech);
  padding: 5px 11px;
  gap: 4px;
  color: #465454;
}
.source-filters label:hover,
.source-filters .selected {
  background: var(--accent-soft);
  color: var(--accent-lime);
  border-color: #7ebcae;
}
.source-filters label:focus-within {
  outline: 2px solid var(--accent-lime);
}
.source-filters input {
  position: absolute;
  opacity: 0;
  height: 1px;
  width: 1px;
}
.source-note,
.hits p {
  font-size: 12px;
  color: var(--text-sub);
  margin-top: 12px;
  line-height: 1.7;
}
.hits {
  max-height: 265px;
  overflow: auto;
}
.hit {
  display: flex;
  gap: 10px;
  align-items: baseline;
  text-align: left;
  font-size: 13px;
  line-height: 1.65;
  border-top: 1px solid var(--border-tech);
  padding-top: 10px;
  margin-top: 11px;
  width: 100%;
  overflow-wrap: anywhere;
}
.hit b,
small,
button.hit:hover {
  color: var(--accent-lime);
}
.hit b {
  font-variant-numeric: tabular-nums;
}
small {
  font-size: 12px;
  display: block;
  font-weight: 650;
}
@media (max-width: 600px) {
  .source-box {
    padding: 16px;
  }
  .source-filters label {
    padding: 5px 9px;
  }
}
</style>
