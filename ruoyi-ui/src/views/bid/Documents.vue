<template>
  <div class="bid-bar">
    <el-select v-model="kind" class="bid-select" placeholder="全部类型" clearable>
      <el-option v-for="(name,key) in kinds" :key="key" :label="name" :value="key" />
    </el-select>
    <el-input v-model="text" clearable class="bid-search" placeholder="材料标题" @clear="keyword=''" @keyup.enter="keyword=text.trim()" />
    <el-button @click="keyword=text.trim()">查询</el-button>
    <div class="grow" />
    <el-button v-if="can('review:add') && can('review:list') && project.knowledgeRevision" @click="emit('go','reviews')">前往审查</el-button>
    <el-button v-if="write('document:add')" type="primary" icon="Upload" @click="upload()">上传材料</el-button>
  </div>
  <p class="bid-muted">上传后请在「版本与发布」核对解析原文。只有已发布的版本会参与研判。</p>
  <Paged :path="base+'/documents'" :filters="{kind,keyword}" empty="暂无材料，先上传招标文件和对应产品的证明材料。">
    <template #default="{rows}">
      <el-table :data="rows">
        <el-table-column label="材料标题" min-width="190"><template #default="{row}">
          <strong>{{ row.title }}</strong><div class="bid-muted">{{ kinds[row.kind] }} · {{ date(row.updatedAt) }}</div>
        </template></el-table-column>
        <el-table-column label="最新修订" width="145"><template #default="{row}">V{{ row.latestVersionNo }}　<Status :value="row.latestStatus" /></template></el-table-column>
        <el-table-column label="生效版本 ID" min-width="110"><template #default="{row}">{{ row.currentVersionId || '尚未发布' }}</template></el-table-column>
        <el-table-column fixed="right" width="164" align="right"><template #default="{row}">
          <el-button v-if="can('document:query')" link type="primary" @click="history=row">版本与发布</el-button>
          <el-button v-if="write('document:add')" link @click="upload(row)">修订</el-button>
        </template></el-table-column>
      </el-table>
    </template>
  </Paged>
  <el-dialog v-model="show" :title="original ? '上传修订版 · '+original.title : '上传项目材料'" width="min(540px,95vw)" destroy-on-close>
    <el-form label-position="top" @submit.prevent>
      <el-form-item v-if="!original" label="材料类型">
        <el-radio-group v-model="form.kind">
          <el-radio-button v-for="(name,key) in kinds" :key="key" :value="key">{{ name }}</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="文件（PDF 或 DOCX，最大 10 MB）" required>
        <input type="file" accept=".pdf,.docx" aria-label="选择文件" @change="choose" />
      </el-form-item>
      <el-form-item v-if="!original" label="材料标题" required><el-input v-model.trim="form.title" maxlength="255" /></el-form-item>
      <template v-if="form.kind==='EVIDENCE'">
        <el-form-item label="产品编码与版本" required><Product v-model="product" /></el-form-item>
        <el-form-item label="证据类型" required>
          <el-select v-model="form.evidenceType">
            <el-option label="第三方检测报告" value="THIRD_PARTY_REPORT" />
            <el-option label="其他材料（仅供检索）" value="OTHER" />
          </el-select>
        </el-form-item>
        <el-form-item label="测试工况"><el-input v-model.trim="form.testContext" maxlength="64" placeholder="可选，如标准负载" /></el-form-item>
        <el-form-item label="有效期至（UTC，含当日）"><el-date-picker v-model="form.validUntil" value-format="YYYY-MM-DD" placeholder="长期有效可留空" /></el-form-item>
      </template>
      <template v-if="form.kind==='AMENDMENT'">
        <el-form-item label="被更正的招标文件生效版本 ID" required><el-input v-model.trim="form.targetVersionId" placeholder="见材料列表的生效版本 ID" /></el-form-item>
        <el-form-item label="生效时间" required><el-date-picker v-model="form.effectiveAt" type="datetime" placeholder="按本地时间选择" /></el-form-item>
        <el-form-item label="影响条款编号" required><el-input v-model.trim="form.numbers" placeholder="多个编号用逗号分隔，如 T-3.2,T-3.3" /></el-form-item>
      </template>
    </el-form>
    <template #footer><el-button @click="show=false">取消</el-button>
      <el-button type="primary" :loading="busy" @click="send">上传并解析</el-button></template>
  </el-dialog>
  <el-drawer :model-value="!!history" title="版本与发布" size="min(680px,98vw)" @close="history=null" destroy-on-close>
    <template v-if="history">
      <h3>{{ history.title }}</h3>
      <Paged :path="base+'/documents/'+history.documentId+'/versions'">
        <template #default="{rows}">
          <article v-for="v in rows" :key="v.versionId" class="bid-box">
            <div class="bid-bar">
              <strong>V{{ v.versionNo }} · ID {{ v.versionId }}</strong><Status :value="v.status" />
              <div class="grow" />
              <el-button v-if="can('task:query') && v.taskId" link @click="emit('track',v.taskId)">解析任务</el-button>
              <el-button v-if="v.status==='READY' && write('document:publish')" type="primary" :loading="busy" @click="publish(v)">发布版本</el-button>
            </div>
            <div class="bid-muted">{{ date(v.createdAt) }} · {{ v.metadata.format }}　{{ v.metadata.productCode }} {{ v.metadata.productVersion }}
              <span v-if="v.metadata.evidenceType">{{ v.metadata.evidenceType==='THIRD_PARTY_REPORT' ? '第三方报告' : '其他' }} {{ v.metadata.testContext }}</span>
              <span v-if="v.metadata.validUntil"> · 失效于 {{ date(v.metadata.validUntil) }}</span>
              <span v-if="v.metadata.targetVersionId">更正 #{{ v.metadata.targetVersionId }} · {{ v.metadata.affectedClauseNos.join('、') }} · {{ date(v.metadata.effectiveAt) }}</span>
            </div>
            <div class="bid-muted">SHA-256 · {{ v.contentHash }}</div>
            <el-alert v-if="v.error" :closable="false" type="error" :title="v.error.message" />
            <el-collapse v-if="can('evidence:query') && v.textHash" v-model="expanded">
              <el-collapse-item title="核对原文片段" :name="v.versionId">
                <Paged v-if="expanded.includes(v.versionId)" :path="base+'/versions/'+v.versionId+'/chunks'" :size="5">
                  <template #default="{rows: chunks}">
                    <div v-for="part in chunks" :key="part.chunkId">
                      <div class="bid-muted">片段 #{{ part.chunkId }} · {{ part.sectionPath || '正文' }} {{ part.page ? '第 '+part.page+' 页' : '' }} · 字符 {{ part.charStart }}–{{ part.charEnd }}</div>
                      <p class="bid-text">{{ part.body }}</p>
                    </div>
                  </template>
                </Paged>
              </el-collapse-item>
            </el-collapse>
          </article>
        </template>
      </Paged>
    </template>
  </el-drawer>
</template>
<script setup>
import { ElMessage, ElMessageBox } from 'element-plus'
import { request } from '@/api/bid'
import { useAction, kinds, date, can, writable } from './shared'
import Status from './Status.vue'
import Paged from './Paged.vue'
import Product from './Product.vue'
const props = defineProps({ base:String, project:Object, selected:String })
const emit = defineEmits(['go','track','changed'])
const write = code => writable(props.project, code)
const { busy, run } = useAction()
const kind = ref(''), text = ref(''), keyword = ref(''), history = ref(), expanded = ref([])
const form = ref({}), original = ref(), product = ref({}), file = ref(), show = ref(false)
function upload(doc) {
  original.value = doc
  file.value = null
  product.value = {}
  form.value = { kind:doc?.kind || 'TENDER', title:doc?.title || '', evidenceType:'THIRD_PARTY_REPORT' }
  show.value = true
}
function choose(event) {
  file.value = event.target.files[0]
  if (file.value && !form.value.title) form.value.title = file.value.name.replace(/\.(pdf|docx)$/i,'')
}
function send() {
  run(async () => {
    const f = form.value, old = original.value
    if (!file.value || !/\.(pdf|docx)$/i.test(file.value.name) || !file.value.size || file.value.size > 10485760)
      throw new Error('请选择不超过 10 MB 的非空 PDF 或 DOCX。')
    if (!f.title) throw new Error('请填写材料标题。')
    const body = new FormData()
    body.append('file',file.value)
    if (old) body.append('lockVersion',old.lockVersion)
    else { body.append('kind',f.kind); body.append('title',f.title) }
    if (f.kind === 'EVIDENCE') {
      if (!product.value.productCode || !product.value.productVersion) throw new Error('请填写产品编码和版本。')
      for (const [k, v] of Object.entries({ ...product.value, evidenceType:f.evidenceType, validUntil:f.validUntil, testContext:f.testContext }))
        if (v) body.append(k,v)
    } else if (f.kind === 'AMENDMENT') {
      if (!/^[1-9]\d*$/.test(f.targetVersionId) || !f.effectiveAt || !f.numbers) throw new Error('请补全更正信息。')
      body.append('targetVersionId', f.targetVersionId)
      body.append('effectiveAt', f.effectiveAt.toISOString())
      body.append('affectedClauseNos', JSON.stringify(f.numbers.split(/[,，、\s]+/).filter(Boolean)))
    }
    const result = await request(props.base+'/documents'+(old ? '/'+old.documentId+'/versions' : ''),body)
    show.value = false
    emit('track', result.taskId)
  })
}
function publish(v) {
  run(async () => {
    await ElMessageBox.confirm('请确认原文解析完整。发布将更新项目知识版本，旧审查单和导出文件将失效。','确认发布 V'+v.versionNo,
      { confirmButtonText:'确认发布', cancelButtonText:'取消', type:'warning' })
    const result = await request(props.base+'/versions/'+v.versionId+'/publish',{
      lockVersion:v.lockVersion, knowledgeRevision:props.project.knowledgeRevision
    })
    ElMessage.success('已发布至 V'+result.knowledgeRevision+'，失效审查单 '+result.staleReviewCount+' 份')
    history.value = null
    emit('changed')
  })
}
</script>
