<template>
  <ExampleNav compare />
  <main class="wrap compare-page">
    <header class="report-head">
      <div>
        <div class="kicker">
          <i></i>
          跨视频对比
          <span>预设示例 · 2 部短片</span>
        </div>
        <h1>同样是 12 万元，投入方式有何不同？</h1>
      </div>
      <a class="button primary" href="?library">
        打开我的知识库
        <Glyph name="arrow" />
      </a>
    </header>
    <div class="pair">
      <article v-for="(film, i) in films" :key="film.src">
        <video
          :ref="(el) => (players[i] = el)"
          :src="film.src"
          :poster="film.poster"
          :aria-label="film.title"
          playsinline
          controls
          preload="metadata"
          @play="pauseOther(i)"
          @error="errors[i] = true"
        ></video>
        <div class="film-meta">
          <b>{{ i ? 'B' : 'A' }}</b>
          <h2>{{ film.title }}</h2>
          <small>{{ stamp(film.duration) }}</small>
        </div>
        <p v-if="errors[i]" role="alert">
          视频无法播放，
          <a :href="film.src" download>下载原片</a>
          查看。
        </p>
      </article>
    </div>
    <section class="paper compare-sheet">
      <div class="sheet-heading">
        <h2>
          <Glyph name="compare" />
          按同一问题对照
        </h2>
        <span>点时间戳回看对应视频</span>
      </div>
      <div class="row" v-for="row in rows" :key="row.title">
        <h3>{{ row.title }}</h3>
        <div v-for="([cue, text], i) in row.answers" :key="i">
          <button
            type="button"
            @click="jump(i, cue)"
            :aria-label="'回看片段 ' + (i ? 'B' : 'A') + ' ' + stamp(cue)"
          >
            {{ i ? 'B' : 'A' }} · {{ stamp(cue) }}
          </button>
          {{ text }}
        </div>
      </div>
      <aside>
        <strong>能得出什么结论？</strong>
        两种方式累计投入相同，但资金入场时间不同。两片均未给出完整的成交价格与期末价格，无法据此比较收益高低。
      </aside>
      <p>这里展示预设对照结果。登录后可在知识库选择 1–3 个视频，提交自己的问题。</p>
    </section>
  </main>
</template>

<script setup>
import { ref } from 'vue'
import ExampleNav from './ExampleNav.vue'
import Glyph from './Glyph.vue'
import { lesson, alternative, stamp } from './demoData'
const films = [lesson, alternative]
const players = []
const errors = ref([false, false])
const rows = [
  {
    title: '投入节奏',
    answers: [
      [12, '每月投入 1,000 元，连续 120 期。'],
      [0, '第一天投入 12 万元，此后不追加。']
    ]
  },
  {
    title: '累计本金',
    answers: [
      [24, '第 120 个月才累计达到 12 万元。'],
      [12, '本金从第一天起就是 12 万元。']
    ]
  },
  {
    title: '数字的依据',
    answers: [
      [36, '15 万元是为了演算设置的期末市值。'],
      [24, '缺少买入价和期末价格，无法推算市值。']
    ]
  }
]
const pauseOther = (i) => players[1 - i]?.pause()
function jump(i, seconds) {
  const player = players[i]
  pauseOther(i)
  player.currentTime = seconds
  player.play().catch(() => {})
  player.scrollIntoView({ block: 'nearest' })
}
</script>

<style scoped>
.compare-page {
  padding-bottom: 64px;
}
.pair {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 24px;
}
.pair article {
  background: white;
  border: 1px solid var(--border-tech);
  border-radius: 18px;
  overflow: hidden;
}
video {
  display: block;
  width: 100%;
  aspect-ratio: 16/9;
  background: var(--text-main);
}
.film-meta {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 16px 20px;
}
.film-meta b {
  display: grid;
  place-items: center;
  min-width: 26px;
  height: 26px;
  background: var(--accent-soft);
  color: var(--accent-lime);
  border-radius: 7px;
}
.film-meta small {
  margin-left: auto;
  color: var(--text-sub);
}
h2 {
  font-size: 16px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.pair article + article b,
.row div + div button {
  color: #564992;
  background: #eeebfe;
}
.compare-sheet {
  margin-top: 22px;
  padding: 24px 30px;
}
.sheet-heading {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 19px;
}
.sheet-heading h2 {
  font-size: 20px;
}
.sheet-heading span,
p {
  font-size: 13px;
  color: var(--text-sub);
}
.row {
  display: grid;
  grid-template-columns: 120px 1fr 1fr;
  gap: 18px;
  padding: 15px 0;
  border-top: 1px solid var(--border-tech);
  align-items: baseline;
  line-height: 1.9;
  font-size: 14px;
}
.row h3 {
  font-size: 14px;
}
.row button {
  color: var(--accent-lime);
  background: var(--accent-soft);
  padding: 1px 9px;
  font-size: 13px;
  font-weight: 650;
  font-variant-numeric: tabular-nums;
  border-radius: 5px;
  margin-right: 10px;
}
.row button:hover {
  text-decoration: underline;
}
aside {
  margin: 8px 0 16px;
  padding: 16px 20px;
  color: #164f45;
  background: #eaf7f0;
  border-radius: 10px;
  font-size: 15px;
  line-height: 1.85;
}
aside strong {
  margin-right: 10px;
}
@media (max-width: 800px) {
  .pair,
  .row {
    grid-template-columns: minmax(0, 1fr);
    gap: 12px;
  }
  .compare-sheet,
  .film-meta {
    padding: 16px;
  }
  .film-meta h2 {
    font-size: 14px;
  }
  .row h3 {
    font-size: 16px;
  }
  .row {
    gap: 6px;
  }
}
</style>
