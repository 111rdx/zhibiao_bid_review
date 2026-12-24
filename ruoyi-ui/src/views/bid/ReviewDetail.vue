<template>
  <div class="bid-bar">
    <el-button link icon="ArrowLeft" @click="emit('go','reviews')">审查列表</el-button>
    <h3>审查单 #{{ id }}</h3>
    <template v-if="detail">
      <span>{{ detail.productCode }} {{ detail.productVersion }} · V{{ detail.knowledgeRevision }}</span>
      <Status :value="detail.status" /><div class="grow" />
      <el-button @click="history=true">复核记录</el-button>
      <el-button v-if="editable && write('review:submit')" type="primary" :loading="busy" :disabled="!!detail.blockers.length" @click="submit">提交复核</el-button>
      <el-button v-if="detail.status==='IN_REVIEW'" type="primary" :loading="busy" @click="snapshot(detail.currentSnapshotId)">查看送审快照</el-button>
      <el-button v-if="detail.status==='APPROVED' && write('export:add')" type="primary" :loading="busy" @click="exportFile">导出正式应答</el-button>
    </template>
  </div>
  <template v-if="detail">
    <p class="bid-muted">规则 {{ detail.runConfig.ruleVersion }} · {{ detail.runConfig.mode==='RULES_WITH_AI_DRAFT' ? 'AI 辅助起草' : '规则起草' }}
      · 材料版本 {{ detail.runConfig.versionIds.join('、') }} · 起草状态 {{ detail.runConfig.drafting?.reason }}</p>
    <el-alert v-if="detail.blockers.length" :closable="false" type="warning" :title="'送审阻塞项 · '+detail.blockers.length">
      <div v-for="(b,i) in detail.blockers" :key="i">{{ b.clauseNo }} {{ labels[b.code] || b.code }} {{ b.reason }}</div>
    </el-alert>
    <div class="bid-bar" style="margin-top:18px">
      <el-radio-group v-model="verdict" size="small">
        <el-radio-button value="">全部 {{ detail.runConfig.clauseCount }}</el-radio-button>
        <el-radio-button v-for="(name,k) in verdicts" :key="k" :value="k">{{ name }} {{ detail.counts[k] }}</el-radio-button>
      </el-radio-group>
      <el-input v-model="no" placeholder="完整条款编号" clearable class="bid-search" @clear="filter=''" @keyup.enter="filter=no.trim()" />
      <el-button @click="filter=no.trim()">查询</el-button>
    </div>
    <Paged :key="detail.lockVersion" :path="path+'/clauses'" :filters="{verdict,clauseNo:filter}" :size="5" empty="没有匹配的条款">
      <template #default="{rows}">
        <Clause v-for="row in rows" :key="row.clauseId" :row="row" :base="base" :edit="editable && write('review:edit')"
          :gap="editable && write('gap:add')" @edit="edit" @gap="gap" />
      </template>
    </Paged>
  </template>
  <el-dialog v-model="editing" width="min(640px,95vw)" :title="'编辑应答 · '+clause?.clauseNo" :close-on-click-modal="false">
    <el-form v-if="editing" label-position="top">
      <el-form-item label="技术应答" required><el-input v-model="draft.responseText" type="textarea" :rows="5" maxlength="12000" /></el-form-item>
      <el-form-item label="偏差说明"><el-input v-model="draft.deviationNote" type="textarea" maxlength="8000" placeholder="非强制项不满足时须披露偏差" /></el-form-item>
      <el-form-item label="选用引用">
        <el-checkbox-group v-model="draft.citationIds">
          <div v-for="c in clause.citations" :key="c.citationId">
            <el-checkbox :value="c.citationId">引用 #{{ c.citationId }} · {{ labels[c.relation] }}</el-checkbox>
            <p class="bid-text">{{ c.quote }}</p>
          </div>
        </el-checkbox-group>
      </el-form-item>
    </el-form>
    <template #footer><el-button type="primary" :loading="busy" :disabled="!draft.responseText?.trim()" @click="save">保存应答</el-button></template>
  </el-dialog>
  <el-dialog v-model="assigning" title="分派补证" width="min(480px,95vw)">
    <el-form label-position="top">
      <el-form-item label="经办人（项目负责人或编辑人）">
        <el-select v-if="members.length" v-model="assignment.assigneeId" filterable allow-create placeholder="选择成员或输入用户 ID">
          <el-option v-for="m in members" :key="m.userId" :label="m.displayName+' #'+m.userId" :value="m.userId" />
        </el-select>
        <el-input v-else v-model.trim="assignment.assigneeId" placeholder="经办人用户 ID" />
      </el-form-item>
      <el-form-item label="补证原因"><el-input v-model="assignment.reason" type="textarea" :rows="3" maxlength="4000" /></el-form-item>
    </el-form>
    <template #footer><el-button type="primary" :loading="busy" :disabled="!assignment.assigneeId || !assignment.reason?.trim()" @click="assign">确认分派</el-button></template>
  </el-dialog>
  <el-drawer v-model="history" title="复核记录" size="min(550px,96vw)" destroy-on-close>
    <Paged v-if="history" :path="path+'/decisions'">
      <template #default="{rows}">
        <article v-for="r in rows" :key="r.snapshotId" class="bid-box">
          <strong>第 {{ r.roundNo }} 轮 · {{ labels[r.decision] || '待复核' }}</strong>
          <p>提交人 #{{ r.submittedBy }}　{{ date(r.submittedAt) }}</p>
          <p v-if="r.decision">复核人 #{{ r.reviewerId }}　{{ date(r.decidedAt) }}</p>
          <p class="bid-text">{{ r.comment }}</p>
          <el-button link type="primary" @click="snapshot(r.snapshotId)">查看快照 #{{ r.snapshotId }}</el-button>
        </article>
      </template>
    </Paged>
  </el-drawer>
  <el-drawer v-model="reading" title="送审快照" size="min(800px,98vw)" destroy-on-close>
    <template v-if="frozen">
      <strong>第 {{ frozen.roundNo }} 轮 · 知识版本 V{{ frozen.payload.knowledgeRevision }} · 提交人 #{{ frozen.payload.submittedBy }}</strong>
      <p class="bid-muted">SHA-256 · {{ frozen.payloadHash }}</p>
      <Clause v-for="c in frozen.payload.clauses" :key="c.clauseId" :base="base" :row="c" />
      <template v-if="decidable">
        <el-input v-model.trim="comment" type="textarea" maxlength="4000" :rows="3" placeholder="填写复核意见" />
        <div class="bid-bar" style="margin-top:14px">
          <el-button :loading="busy" :disabled="!comment" @click="decide('RETURN')">退回修改</el-button>
          <el-button :loading="busy" :disabled="!comment" type="primary" @click="decide('APPROVE')">批准整单</el-button>
        </div>
      </template>
      <el-alert v-else-if="detail?.status==='IN_REVIEW'" title="仅独立复核人可对当前送审快照作出决定。" :closable="false" type="info" />
    </template>
  </el-drawer>
</template>
<script setup>
import { ElMessage, ElMessageBox } from 'element-plus'
import useUserStore from '@/store/modules/user'
import { request } from '@/api/bid'
import { date, writable, can, labels, verdicts, useAction } from './shared'
import Status from './Status.vue'
import Paged from './Paged.vue'
import Clause from './Clause.vue'
const props = defineProps({ id:String, project:Object, base:String })
const emit = defineEmits(['go','track'])
const user = useUserStore()
const path = props.base + '/reviews/' + props.id
const { busy, run } = useAction()
const write = code => writable(props.project,code)
const detail = ref(), no = ref(''), filter = ref(''), verdict = ref('')
const editable = computed(() => ['DRAFT','RETURNED'].includes(detail.value?.status))
const history = ref(false), reading = ref(false), frozen = ref(), comment = ref('')
const clause = ref(), draft = ref({}), editing = ref(false)
const assigning = ref(false), assignment = ref({}), members = ref([])
const decidable = computed(() => detail.value?.status==='IN_REVIEW' && write('review:approve') &&
  frozen.value?.snapshotId===detail.value.currentSnapshotId && frozen.value.payload.submittedBy!==String(user.id)
  && !frozen.value.payload.authorIds.includes(String(user.id)))
async function reload() {
  detail.value = null
  detail.value = await request(path)
}
run(reload)
function versions() {
  return { lockVersion: detail.value.lockVersion, knowledgeRevision:detail.value.knowledgeRevision }
}
function edit(row) {
  clause.value = row
  draft.value = { responseText:row.responseText, deviationNote:row.deviationNote || '',
    citationIds:row.citations.filter(c=>c.selected).map(c=>c.citationId), lockVersion:detail.value.lockVersion }
  editing.value = true
}
function save() {
  run(async () => {
    await request(path+'/clauses/'+clause.value.clauseId,draft.value,'PUT')
    editing.value = false
    await reload()
  })
}
function gap(row, q) {
  run(async () => {
    assignment.value = { clauseId:row.clauseId, requirementId:q.requirementId, assigneeId:'', reason:row.clauseNo+' · '+(q.reason || q.expectedText || labels[q.verdict]) }
    if (can('member:list')) members.value = (await request(props.base+'/members?pageSize=100')).rows.filter(m=>['OWNER','EDITOR'].includes(m.role))
    assigning.value = true
  })
}
function assign() {
  run(async () => {
    await request(path+'/gaps',assignment.value)
    assigning.value = false
    ElMessage.success('已分派补证')
    if (can('gap:list')) emit('go','gaps')
  })
}
function submit() {
  run(async () => {
    await ElMessageBox.confirm('提交后将冻结本轮应答和引用，交由独立复核人审查。','提交复核',{confirmButtonText:'确认送审'})
    await request(path+'/submit', versions())
    await reload()
  })
}
function snapshot(id) {
  run(async () => {
    frozen.value = await request(path+'/snapshots/'+id)
    history.value = false
    comment.value = ''
    reading.value = true
  })
}
function decide(decision) {
  run(async () => {
    await ElMessageBox.confirm('本轮复核意见将永久保留。','确认'+labels[decision]+'整单？',{confirmButtonText:'确认决定'})
    await request(path+'/decisions',{...versions(), snapshotId:frozen.value.snapshotId, decision, comment:comment.value})
    reading.value = false
    await reload()
  })
}
function exportFile() {
  run(async () => {
    const result = await request(path+'/exports',{...versions(), snapshotId:detail.value.currentSnapshotId,format:'XLSX'})
    emit('track',result.taskId)
  })
}
</script>
