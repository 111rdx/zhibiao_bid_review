<template>
  <ReviewDetail v-if="selected && can('review:query')" :key="selected" :base="base" :project="project" :id="selected"
    @go="(...args)=>emit('go',...args)" @track="id=>emit('track',id)" />
  <template v-else>
    <div class="bid-bar">
      <el-select v-model="status" class="bid-select" clearable placeholder="全部状态">
        <el-option v-for="s in ['DRAFT','IN_REVIEW','APPROVED','RETURNED','STALE']" :key="s" :label="labels[s]" :value="s" />
      </el-select>
      <el-checkbox v-model="latest">仅看当前知识版本</el-checkbox>
      <div class="grow" />
      <el-button v-if="writable(project,'review:add')" type="primary" icon="Plus" :disabled="!project.knowledgeRevision" @click="show=true">发起研判</el-button>
    </div>
    <Paged :path="base+'/reviews'" :filters="{status, knowledgeRevision:latest?project.knowledgeRevision:null}"
      :empty="project.knowledgeRevision ? '暂无匹配的审查单' : '请先发布招标文件和证明材料。'">
      <template #default="{rows}">
        <el-table :data="rows">
          <el-table-column label="审查单" min-width="170"><template #default="{row}">
            <strong>#{{ row.reviewId }}　{{ row.productCode }} {{ row.productVersion }}</strong>
            <div class="bid-muted">{{ date(row.createdAt) }}</div>
          </template></el-table-column>
          <el-table-column label="知识版本" width="110"><template #default="{row}">V{{ row.knowledgeRevision }}</template></el-table-column>
          <el-table-column label="状态" min-width="125"><template #default="{row}"><Status :value="row.status" /></template></el-table-column>
          <el-table-column v-if="can('review:query')" fixed="right" align="right" width="108">
            <template #default="{row}"><el-button link type="primary" @click="emit('go','reviews',row.reviewId)">查看审查单</el-button></template>
          </el-table-column>
        </el-table>
      </template>
    </Paged>
    <el-dialog v-model="show" title="发起技术研判" width="min(480px,95vw)">
      <p>将按知识版本 V{{ project.knowledgeRevision }} 核对以下产品，生成新的审查单。</p>
      <Product v-model="product" />
      <template #footer><el-button type="primary" :loading="busy" :disabled="!product.productCode || !product.productVersion" @click="start">开始研判</el-button></template>
    </el-dialog>
  </template>
</template>
<script setup>
import { request } from '@/api/bid'
import { useAction, date, can, writable, labels } from './shared'
import Paged from './Paged.vue'
import Status from './Status.vue'
import Product from './Product.vue'
import ReviewDetail from './ReviewDetail.vue'
const props = defineProps({ base:String, project:Object, selected:String })
const emit = defineEmits(['track','go','changed'])
const { run, busy } = useAction()
const status = ref(''), latest = ref(false), product = ref({}), show = ref(false)
function start() {
  run(async () => {
    const res = await request(props.base+'/reviews', { ...product.value, knowledgeRevision:props.project.knowledgeRevision })
    show.value = false
    emit('track',res.taskId)
  })
}
</script>
