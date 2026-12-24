<template>
  <article class="bid-box">
    <div class="bid-bar">
      <strong>{{ row.clauseNo }}</strong><el-tag v-if="row.mandatory" size="small" type="danger" effect="plain">强制</el-tag>
      <Status :value="row.verdict" /><div class="grow" />
      <Source v-if="can('evidence:query')" :base="base" :item="{versionId:row.sourceVersionId,chunkId:row.sourceChunkId}">招标原文</Source>
    </div>
    <p class="bid-text">{{ row.sourceText }}</p>
    <section v-for="q in row.requirements" :key="q.requirementId" class="condition">
      <div class="bid-bar">
        <strong>{{ q.expectedText || [q.metric,q.operator,q.threshold,q.unit].join(' ') }}</strong>
        <Status :value="q.verdict" /><div class="grow" />
        <el-button v-if="gap && q.verdict!=='MET'" link type="primary" @click="emit('gap',row,q)">分派补证</el-button>
      </div>
      <div v-if="q.reason" class="bid-muted">{{ q.reason }}</div>
      <div v-for="c in row.citations.filter(c=>c.requirementId===q.requirementId)" :key="c.citationId" class="reference">
        <div class="bid-bar"><Status :value="c.relation" />
          <span>{{ c.observedValue }} {{ c.observedUnit }}</span>
          <span class="bid-muted">引用 #{{ c.citationId }} · 版本 #{{ c.versionId }} · {{ c.selected?'已选用':'未选用' }}</span>
          <Source v-if="can('evidence:query')" :base="base" :item="c" />
        </div>
        <div class="bid-text">{{ c.quote }}</div>
      </div>
    </section>
    <div class="bid-bar"><strong>技术应答</strong><div class="grow" />
      <el-button v-if="edit" link type="primary" icon="Edit" @click="emit('edit',row)">编辑应答</el-button></div>
    <p class="bid-text">{{ row.responseText || '尚未填写' }}</p>
    <div v-if="row.deviationNote" class="bid-text">偏差说明　{{ row.deviationNote }}</div>
  </article>
</template>
<script setup>
import { can } from './shared'
import Status from './Status.vue'
import Source from './Source.vue'
defineProps({ row:Object, base:String, edit:Boolean, gap:Boolean })
const emit = defineEmits(['edit','gap'])
</script>
<style scoped>
.condition { background:var(--el-fill-color-light); padding:14px; margin-bottom:14px; border-radius:7px }
.reference { border-left:3px solid var(--el-border-color); padding-left:12px; margin-top:8px }
.bid-bar, .bid-text { margin:0 0 6px }
</style>
