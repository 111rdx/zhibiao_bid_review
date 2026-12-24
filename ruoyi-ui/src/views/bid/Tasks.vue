<template>
  <div v-if="selected" class="bid-box" v-loading="!task && !failure">
    <el-alert v-if="failure" type="error" :closable="false" :title="failure" />
    <template v-if="task">
      <div class="bid-bar">
        <strong>{{ labels[task.kind] }} #{{ task.taskId }}</strong><Status :value="task.status" />
        <div class="grow" />
        <el-button v-if="running(task) && write('task:cancel')" :loading="busy" @click="cancel">取消任务</el-button>
        <el-button v-if="task.status==='FAILED' && task.error?.retryable && write('task:retry')" :loading="busy" @click="retry">重试任务</el-button>
        <el-button v-if="task.result?.versionId && can('document:list')" type="primary" @click="emit('go','materials')">返回材料库</el-button>
        <el-button v-if="task.result?.reviewId && can('review:list') && can('review:query')" type="primary" @click="emit('go','reviews',task.result.reviewId)">查看研判结果</el-button>
        <el-button v-if="file?.downloadable && write('export:download')" type="primary" icon="Download" :loading="busy" @click="download">下载 XLSX</el-button>
      </div>
      <el-progress :percentage="task.progress" :status="task.status==='FAILED'?'exception':task.status==='SUCCEEDED'?'success':undefined" />
      <div class="bid-muted">{{ task.stage }} · 已尝试 {{ task.attempts }} 次 · 追踪号 {{ task.traceId }}</div>
      <p v-if="task.result?.versionId">材料版本 #{{ task.result.versionId }} 已解析，请在材料库核对后发布。</p>
      <el-alert v-if="task.error" type="error" :title="task.error.message" :closable="false" />
      <div v-if="file">导出 #{{ file.exportId }} · 审查单 #{{ file.reviewId }} · 快照 #{{ file.snapshotId }}　{{ file.reason }}</div>
    </template>
  </div>
  <div class="bid-bar"><h3>任务记录</h3><div class="grow" /><el-button icon="Refresh" @click="list.reload()">刷新记录</el-button></div>
  <Paged ref="list" :path="base+'/tasks'" empty="上传材料、发起研判或导出后，可在此跟踪进度。">
    <template #default="{rows}">
      <el-table :data="rows">
        <el-table-column label="任务" min-width="155"><template #default="{row}">
          <strong>{{ labels[row.kind] }} #{{ row.taskId }}</strong>
          <div class="bid-muted">{{ date(row.createdAt) }}</div>
        </template></el-table-column>
        <el-table-column label="状态" min-width="110"><template #default="{row}"><Status :value="row.status" /></template></el-table-column>
        <el-table-column label="进度" min-width="125"><template #default="{row}"><el-progress :percentage="row.progress" /></template></el-table-column>
        <el-table-column fixed="right" width="100" align="right"><template #default="{row}">
          <el-button link type="primary" @click="select(row.taskId)">{{ row.exportId ? '导出详情' : '任务详情' }}</el-button>
        </template></el-table-column>
      </el-table>
    </template>
  </Paged>
</template>
<script setup>
import { request, events } from '@/api/bid'
import { labels, date, can, writable, useAction, reason } from './shared'
import Paged from './Paged.vue'
import Status from './Status.vue'
const props = defineProps({ base:String, project:Object, selected:String })
const emit = defineEmits(['go','track','changed'])
const { run, busy } = useAction()
const write = code => writable(props.project,code)
const list = ref(), task = ref(), file = ref(), failure = ref(''), refresh = ref(0)
const running = row => ['RUNNING','QUEUED'].includes(row.status)
const taskPath = id => props.base+'/tasks/'+id
function select(id) {
  if (id===props.selected) refresh.value++
  else emit('track',id)
}
watch([() => props.selected, refresh], async ([id], _, cleanup) => {
  task.value = file.value = null
  failure.value = ''
  if (!id) return
  const ctrl = new AbortController()
  const timeout = setTimeout(() => ctrl.abort(), 35000)
  let active = true, timer
  cleanup(() => { active = false; ctrl.abort(); clearTimeout(timeout); clearTimeout(timer) })
  const path = taskPath(id)
  async function load(stream) {
    try {
      const row = await request(path)
      if (!active) return
      task.value = row
      if (running(row)) {
        if (stream) {
          await events(path, ctrl.signal, update => {
            if (active) task.value = { ...task.value, ...update }
          })
          if (active) await load(false)
        } else timer = setTimeout(() => load(false),2500)
      } else {
        clearTimeout(timeout)
        list.value?.reload()
        if (row.result?.exportId && can('export:query')) {
          const info = await request(props.base+'/exports/'+row.result.exportId)
          if (active) file.value = info
        }
      }
    } catch (e) { if (active) failure.value = e.message }
  }
  await load(true)
}, { immediate:true })
function cancel() {
  const row = task.value
  run(async () => {
    const why = await reason('取消任务 #'+row.taskId)
    await request(taskPath(row.taskId)+'/cancel',{reason:why,lockVersion:row.lockVersion})
    refresh.value++
  })
}
function retry() {
  const row = task.value
  run(async () => {
    const result = await request(taskPath(row.taskId)+'/retry',{lockVersion:row.lockVersion})
    list.value?.reload()
    emit('track',result.taskId)
  })
}
function download() {
  run(() => request(props.base+'/exports/'+file.value.exportId+'/file'))
}
</script>
