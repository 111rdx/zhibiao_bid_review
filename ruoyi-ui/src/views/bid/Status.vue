<template>
  <span class="bid-status" :class="tone">{{ labels[value] || value }}</span>
</template>
<script setup>
import { labels } from './shared'
const props = defineProps({ value: String })
const tone = computed(() => {
  if (['MET', 'ACTIVE', 'PUBLISHED', 'APPROVED', 'SUCCEEDED', 'CLOSED', 'SUPPORT'].includes(props.value)) return 'good'
  if (['CONFLICT', 'NOT_MET', 'FAILED', 'REFUTE'].includes(props.value)) return 'bad'
  if (['OPEN', 'RETURNED', 'INSUFFICIENT', 'READY'].includes(props.value)) return 'warn'
  if (['PROCESSING', 'QUEUED', 'RUNNING', 'SUBMITTED', 'IN_REVIEW', 'DRAFT'].includes(props.value)) return 'info'
  return ''
})
</script>
<style scoped>
.bid-status { display:inline-flex; align-items:center; gap:6px; color:var(--el-text-color-secondary); white-space:nowrap; font-size:13px }
.bid-status::before { content:''; width:7px; height:7px; border-radius:50%; background:currentColor }
.good { color:#07816b } .bad { color:#cf4646 } .warn { color:#b76906 } .info { color:#386ad1 }
</style>
