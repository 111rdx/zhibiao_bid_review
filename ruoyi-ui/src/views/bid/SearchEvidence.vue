<template>
  <form @submit.prevent="search">
    <div class="bid-bar">
      <div class="product"><Product v-model="product" /></div>
      <el-input v-model.trim="term" class="term" clearable placeholder="输入核查内容，如响应时间" maxlength="200" />
      <el-button native-type="submit" :loading="busy" :disabled="!term || !product.productCode || !product.productVersion" type="primary" icon="Search">检索证据</el-button>
    </div>
  </form>
  <p class="bid-muted">按产品编码与版本检索当前已发布的有效证明材料。候选片段需结合原文核实。</p>
  <template v-if="result">
    <div class="bid-muted">知识版本 V{{ result.knowledgeRevision }} · {{ result.ranking }} · 返回 {{ result.rows.length }} 条</div>
    <el-alert v-if="result.degraded" type="info" :closable="false" :title="'已使用备用检索方式 · '+result.degradationReason" />
    <el-empty v-if="!result.rows.length" description="未找到相关证据，请检查产品版本和材料发布状态。" />
    <article v-for="hit in result.rows" :key="hit.chunkId" class="bid-box">
      <div class="bid-bar"><strong>{{ hit.rank }}. {{ hit.title }}</strong>
        <el-tag v-for="channel in hit.channels" :key="channel" size="small">{{ channel }}</el-tag>
        <div class="grow" /><Source :base="base" :item="hit" />
      </div>
      <div class="bid-muted">版本 #{{ hit.versionId }} · 片段 #{{ hit.chunkId }} · {{ hit.sectionPath || '正文' }} {{ hit.page ? '第 '+hit.page+' 页' : '' }}</div>
      <p class="bid-text">{{ hit.body }}</p>
    </article>
  </template>
</template>
<script setup>
import { request } from '@/api/bid'
import { useAction } from './shared'
import Product from './Product.vue'
import Source from './Source.vue'
const props = defineProps({ base:String, project:Object, selected:String })
defineEmits(['go','track','changed'])
const product = ref({}), term = ref(''), result = ref()
const { busy, run } = useAction()
function search() {
  run(async () => {
    result.value = null
    result.value = await request(props.base + '/search', { ...product.value, query:term.value, knowledgeRevision:props.project.knowledgeRevision, topK:10 })
  })
}
</script>
<style scoped>
.product { max-width:420px; flex:1 1 300px }
.term { flex:1 1 200px }
</style>
