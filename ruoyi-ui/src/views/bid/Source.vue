<template>
  <el-button link type="primary" @click="open" :loading="busy"><slot>原文定位</slot></el-button>
  <el-dialog v-model="visible" append-to-body width="min(680px,94vw)" title="原文定位" destroy-on-close>
    <div v-if="chunk" class="bid-source">
      <div>版本 #{{ chunk.versionId }} · 片段 #{{ chunk.chunkId }} · {{ chunk.sectionPath || '正文' }}
        {{ chunk.page ? ' · 第 ' + chunk.page + ' 页' : '' }} · 字符 {{ chunk.charStart }}–{{ chunk.charEnd }}</div>
      <el-alert v-if="chunk.superseded" title="此版本已被替代，以下为历史原文。" type="warning" :closable="false" />
      <p>{{ chunk.body.slice(0, start) }}<mark>{{ chunk.body.slice(start, end) }}</mark>{{ chunk.body.slice(end) }}</p>
      <small>SHA-256 · {{ chunk.chunkHash }}</small>
    </div>
  </el-dialog>
</template>
<script setup>
import { request } from '@/api/bid'
import { useAction } from './shared'
const props = defineProps({ base: String, item: Object })
const visible = ref(false), chunk = ref(null), start = ref(0), end = ref(0)
const { busy, run } = useAction()
function open() {
  run(async () => {
    const { versionId, chunkId, charStart, charEnd } = props.item
    const row = await request(props.base + '/versions/' + versionId + '/chunks/' + chunkId)
    start.value = (charStart ?? row.charStart) - row.charStart
    end.value = (charEnd ?? row.charEnd) - row.charStart
    chunk.value = row
    visible.value = true
  })
}
</script>
<style scoped>
.bid-source { overflow-wrap:anywhere; line-height:1.8 }
p { white-space:pre-wrap; background:var(--el-fill-color-light); padding:18px }
mark { background:#ffebac; color:#573801 }
</style>
