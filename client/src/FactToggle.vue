<template>
  <label class="fact-toggle">
    <input type="checkbox" role="switch" v-model="enabled" :disabled="disabled">
    <strong>联网核查</strong>
    <span>{{ automatic ? '已识别核查请求' : '明确要求核查也会触发' }} · 默认核查 1 条核心事实，发送公开关键词</span>
  </label>
</template>

<script setup>
import { computed } from 'vue'
import { wantsCheck } from './factCheck.js'
const props = defineProps({ text: String, disabled: Boolean })
const enabled = defineModel({ type: Boolean, default: false })
const automatic = computed(() => wantsCheck(props.text || ''))
</script>

<style scoped>
.fact-toggle { display:flex; align-items:center; gap:9px; margin:14px 0; cursor:pointer; font-size:14px; line-height:1.5; }
.fact-toggle strong { flex:none; color:var(--text-main); }
.fact-toggle span { color:var(--text-sub); font-size:12px; }
.fact-toggle input { appearance:none; cursor:pointer; width:32px; height:18px; flex:none; background:#94a3b8; border-radius:12px; padding:3px; }
.fact-toggle input::after { display:block; content:''; width:12px; height:12px; border-radius:50%; background:white; }
.fact-toggle input:checked { background:var(--accent-lime); }
.fact-toggle input:checked::after { transform:translateX(14px); background:var(--text-inverse); }
</style>
