<template>
  <div class="bid-bar">
    <el-select v-model="status" class="bid-select" clearable placeholder="全部状态">
      <el-option v-for="s in ['OPEN','SUBMITTED','CLOSED','CANCELLED']" :key="s" :value="s" :label="labels[s]" />
    </el-select>
    <el-checkbox v-model="mine">只看我经办的</el-checkbox>
    <div class="grow" />
    <el-button v-if="can('document:list')" @click="emit('go','materials')">前往材料库</el-button>
  </div>
  <Paged ref="list" :path="base+'/gaps'" :filters="{status,assigneeId:mine ? user.id : null}" empty="暂无补证任务，可在审查单中按条件分派。">
    <template #default="{rows}">
      <article v-for="g in rows" :key="g.gapId" class="bid-box">
        <div class="bid-bar">
          <strong>补证 #{{ g.gapId }}</strong><Status :value="g.status" />
          <span class="bid-muted">经办人 #{{ g.assigneeId }} · 条件 #{{ g.requirementId }}</span>
          <div class="grow" />
          <el-button v-if="can('review:list') && can('review:query')" link type="primary" @click="emit('go','reviews',g.reviewId)">审查单 #{{ g.reviewId }}</el-button>
        </div>
        <p class="bid-text">{{ g.reason }}</p>
        <div v-for="(s,i) in g.submissions" :key="i" class="bid-muted">第 {{ i+1 }} 次提交 · 版本 #{{ s.versionId }} · {{ s.note }}</div>
        <p v-if="g.resolutionNote" class="bid-text">{{ g.resolutionNote }} {{ g.newReviewId ? ' · 新审查单 #'+g.newReviewId : '' }}</p>
        <div v-if="['OPEN','SUBMITTED'].includes(g.status)" class="bid-bar" style="margin:12px 0 0">
          <el-button v-if="write('gap:submit') && String(user.id)===g.assigneeId" type="primary" @click="open(g,'SUBMIT')">提交补证</el-button>
          <template v-if="write('gap:resolve')">
            <el-button v-if="g.status==='SUBMITTED'" @click="open(g,'CLOSE')">关联新单办结</el-button>
            <el-button v-if="g.status==='SUBMITTED'" @click="open(g,'REOPEN')">退回补充</el-button>
            <el-button link type="danger" @click="open(g,'CANCEL')">取消补证</el-button>
          </template>
        </div>
      </article>
    </template>
  </Paged>
  <el-dialog v-model="show" :title="actions[action]" width="min(500px,95vw)">
    <el-form label-position="top">
      <el-form-item v-if="action==='SUBMIT'" label="证明材料版本 ID" required>
        <el-input v-model.trim="id" placeholder="在材料库查看待发布或已发布的版本 ID" />
        <div class="bid-muted">提交后还需发布该材料并重新研判。</div>
      </el-form-item>
      <el-form-item v-if="action==='CLOSE'" label="新审查单 ID" required><el-input v-model.trim="id" placeholder="填写使用补充材料重新研判的审查单 ID" /></el-form-item>
      <el-form-item :label="action==='SUBMIT'?'补充说明':'处理原因'" :required="action!=='SUBMIT'">
        <el-input v-model.trim="note" type="textarea" :rows="3" maxlength="4000" />
      </el-form-item>
    </el-form>
    <template #footer><el-button type="primary" :loading="busy" @click="save">确认提交</el-button></template>
  </el-dialog>
</template>
<script setup>
import useUserStore from '@/store/modules/user'
import { request } from '@/api/bid'
import { labels, writable, useAction, can } from './shared'
import Paged from './Paged.vue'
import Status from './Status.vue'
const props = defineProps({ base:String, project:Object, selected:String })
const emit = defineEmits(['go','track','changed'])
const user = useUserStore()
const { run, busy } = useAction()
const write = code => writable(props.project,code)
const list = ref(), status = ref(''), mine = ref(false)
const actions = { SUBMIT:'提交补证', CANCEL:'取消补证', CLOSE:'关联新单办结', REOPEN:'退回补充' }
const current = ref(), action = ref(), note = ref(''), id = ref(''), show = ref(false)
function open(g, key) {
  current.value = g
  action.value = key
  id.value = note.value = ''
  show.value = true
}
function save() {
  run(async () => {
    if (['SUBMIT','CLOSE'].includes(action.value) && !/^[1-9]\d{0,18}$/.test(id.value)) throw new Error('请填写有效的 ID。')
    const submit = action.value==='SUBMIT'
    if (!submit && !note.value) throw new Error('请填写处理原因。')
    const body = submit ? { versionId:id.value, note:note.value } : { action:action.value, reason:note.value }
    if (action.value==='CLOSE') body.newReviewId = id.value
    await request(props.base+'/gaps/'+current.value.gapId+(submit?'/submit':'/resolve'),{...body,lockVersion:current.value.lockVersion})
    show.value = false
    list.value?.reload()
  })
}
</script>
