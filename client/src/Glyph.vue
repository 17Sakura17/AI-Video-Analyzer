<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="1.8"
    stroke-linejoin="round"
    stroke-linecap="round"
    aria-hidden="true"
  >
    <path :d="paths[name]" />
  </svg>
</template>

<script setup>
defineProps({ name: String, size: { type: Number, default: 18 } })
const paths = {
  arrow: 'M4 12h16m-6-6 6 6-6 6',
  back: 'M20 12H4l6-6m-6 6 6 6',
  next: 'm9 5 7 7-7 7',
  play: 'M6 4v16l13-8z',
  reel: 'M2.5 4.5h19v15h-19zM10 9l5 3-5 3z',
  compare: 'M3 17V5h7v12H3Zm11 2V7h7v12h-7Z',
  edit: 'M14 6l4 4M4 20l1-5L17 3l4 4L9 19zm10 0h7',
  search: 'M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 0 1 15 0ZM16 16l5 5',
  upload: 'M4 15v5h16v-5M12 15V3M7 8l5-5 5 5',
  link: 'M10 13a5 5 0 0 0 7 0l3-3a5 5 0 0 0-7-7l-2 2m3 6a5 5 0 0 0-7 0l-3 3a5 5 0 0 0 7 7l2-2',
  copy: 'M9 9h12v12H9zM5 15H3V3h12v2',
  download: 'M4 15v5h16v-5M12 3v12M7 10l5 5 5-5',
  report: 'M5 3h14v18H5zM9 8h6M9 12h6M9 16h3',
  bars: 'M3 10v4m4-8v12m5-15v18m5-14v10m4-7v4',
  stack: 'M2 7l10-5 10 5-10 5zM2 12l10 5 10-5M2 17l10 5 10-5',
  tick: 'M4 12l5 5L20 6',
  send: 'M12 20V4M5 11l7-7 7 7',
  chat: 'M4 4h16v13H9l-5 4zM8 9h8M8 12h5',
  exit: 'M10 4H4v16h6m-2-8h13l-5-5m5 5-5 5',
  close: 'M5 5l14 14M5 19 19 5'
}
</script>
