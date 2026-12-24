<template>
  <div v-loading="loading" class="paged">
    <el-alert v-if="error" type="error" :closable="false" :title="error">
      <el-button link @click="reload">重新加载</el-button>
    </el-alert>
    <slot v-else-if="rows.length" :rows="rows" />
    <el-empty v-else-if="!loading" :image-size="70" :description="empty"><slot name="empty" /></el-empty>
    <el-pagination v-if="total > size" v-model:current-page="page" layout="prev, pager, next" :pager-count="5"
      :total="total" :page-size="size" small />
  </div>
</template>
<script setup>
import { usePage } from './shared'
const props = defineProps({
  path: { type: String, required: true }, filters: Object, size: { type: Number, default: 10 },
  empty: { type: String, default: '暂无记录' }
})
const { page, rows, total, error, loading, reload } = usePage(() => props.path, () => props.filters, props.size)
watch(() => [props.path, JSON.stringify(props.filters)], () => page.value = 1)
defineExpose({ reload })
</script>
<style scoped>
.paged { min-height:100px }
.el-pagination { margin:18px 0 0; justify-content:center }
</style>
