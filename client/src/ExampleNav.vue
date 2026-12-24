<template>
  <header class="mast">
    <div class="wrap nav-inner">
      <a class="brand" href="./">
        <img src="/mark.svg" alt="" />
        AI-Video-Analyzer
      </a>
      <nav aria-label="体验示例">
        <a href="?demo" :aria-current="compare ? null : 'page'">
          <Glyph name="reel" />
          单视频分析
        </a>
        <a href="?demo=compare" :aria-current="compare ? 'page' : null">
          <Glyph name="compare" />
          跨视频对比
        </a>
      </nav>
      <a href="./" class="nav-end">
        <Glyph name="exit" />
        退出示例
      </a>
    </div>
  </header>
</template>
<script setup>
import Glyph from './Glyph.vue'
defineProps({ compare: Boolean })
</script>
