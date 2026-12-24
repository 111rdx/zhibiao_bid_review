<template>
  <main class="bid-app">
    <Project v-if="pid" :key="pid" :pid="pid" @back="navigate()" />
    <template v-else>
      <header class="bid-banner">
        <div>
          <small>智标研判　 / 　技术应答与偏差审查</small>
          <h1>投标工作台</h1>
          <p>管理招标依据，逐条核验证据，跟进补证与复核。</p>
        </div>
        <svg viewBox="0 0 320 160" fill="none" aria-hidden="true">
          <g stroke="#93ded5" stroke-linejoin="round">
            <path v-for="i in 4" :key="i" :transform="'translate(0,'+i*10+')'" d="M50 66 169 9 273 57 154 117Z" fill="#126763" opacity=".68"/>
            <path d="M50 66 169 9 273 57 154 117Z" fill="#22837e"/>
            <path d="m87 65 77-37 16 7-76 37zm31 15 76-37m-59 44 45-22" stroke-width="3"/>
          </g>
          <circle cx="230" cy="75" r="31" fill="#c0f4de"/><path d="m215 75 10 10 20-22" stroke="#126763" stroke-width="6" stroke-linecap="round"/>
        </svg>
        <el-button v-if="can('project:add')" icon="Plus" @click="create">新建项目</el-button>
      </header>
      <section v-if="can('project:list')" class="bid-panel">
        <div class="bid-bar">
          <h2>我的项目</h2>
          <el-radio-group v-model="status" size="small">
            <el-radio-button value="">全部</el-radio-button>
            <el-radio-button value="ACTIVE">进行中</el-radio-button>
            <el-radio-button value="ARCHIVED">已归档</el-radio-button>
          </el-radio-group>
          <div class="grow"></div>
          <el-input v-model="keyword" clearable prefix-icon="Search" maxlength="160" placeholder="搜索项目名称或编号"
            class="bid-search" @keyup.enter="filter = keyword.trim()" @clear="filter = ''" />
          <el-button @click="filter = keyword.trim()">查询</el-button>
          <el-button icon="Refresh" aria-label="刷新项目列表" @click="list.reload()" />
        </div>
        <Paged ref="list" path="" :filters="{ status, keyword: filter }"
          :empty="status || filter ? '没有匹配的项目' : '还没有参与的项目，创建项目或请负责人添加你为成员。'">
          <template #default="{ rows }">
            <el-table :data="rows" row-key="projectId">
              <el-table-column label="项目名称 / 编号" min-width="220">
                <template #default="{row}">
                  <button class="bid-link" :disabled="!can('project:query')" @click="navigate(row.projectId)">{{ row.name }}</button>
                  <div class="bid-muted">{{ row.projectCode }}</div>
                </template>
              </el-table-column>
              <el-table-column label="我的角色" width="110"><template #default="{row}">{{ roles[row.myRole] }}</template></el-table-column>
              <el-table-column label="知识版本" width="125"><template #default="{row}">{{ row.knowledgeRevision ? 'V' + row.knowledgeRevision : '尚未发布' }}</template></el-table-column>
              <el-table-column label="项目状态" width="110"><template #default="{row}"><Status :value="row.status" /></template></el-table-column>
              <el-table-column v-if="can('project:query')" fixed="right" align="right" width="90">
                <template #default="{row}"><el-button link type="primary" @click="navigate(row.projectId)">进入项目</el-button></template>
              </el-table-column>
            </el-table>
          </template>
        </Paged>
      </section>
      <el-dialog v-model="show" title="新建投标项目" width="min(460px,94vw)">
        <el-form label-position="top" @submit.prevent="save">
          <el-form-item label="项目名称" required><el-input v-model.trim="form.name" maxlength="160" placeholder="填写招标项目名称" /></el-form-item>
          <el-form-item label="项目编号" required><el-input v-model.trim="form.projectCode" maxlength="64" placeholder="填写唯一编号" /></el-form-item>
          <span class="bid-muted">创建后你将成为项目负责人。</span>
        </el-form>
        <template #footer><el-button @click="show=false">取消</el-button>
          <el-button type="primary" :loading="busy" :disabled="!form.name || !form.projectCode" @click="save">创建并进入</el-button>
        </template>
      </el-dialog>
    </template>
  </main>
</template>
<script setup>
import { request } from '@/api/bid'
import { can, roles, useAction } from './shared'
import Paged from './Paged.vue'
import Project from './Project.vue'
import Status from './Status.vue'
import './bid.scss'
const route = useRoute(), router = useRouter()
const pid = computed(() => /^\d{1,19}$/.test(route.query.project) && can('project:query') ? String(route.query.project) : '')
const keyword = ref(''), filter = ref(''), status = ref(''), list = ref()
const form = ref({}), show = ref(false)
const { run, busy } = useAction()
function navigate(id) {
  router.push({ path: '/index', query: id ? { project: id } : {} })
}
function create() {
  form.value = { name: '', projectCode: '' }
  show.value = true
}
function save() {
  if (!form.value.name || !form.value.projectCode) return
  run(async () => {
    const { projectId } = await request('', form.value)
    show.value = false
    keyword.value = filter.value = status.value = ''
    if (can('project:query')) navigate(projectId)
    else list.value?.reload()
  })
}
</script>
