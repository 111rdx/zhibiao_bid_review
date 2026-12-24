<template>
  <div v-loading="loading">
    <div class="bid-bar">
      <el-button text icon="ArrowLeft" @click="emit('back')">我的项目</el-button>
      <span v-if="project" class="bid-muted">/　{{ project.projectCode }}</span>
      <div class="grow" />
      <el-button icon="Refresh" @click="refresh">刷新</el-button>
      <el-button v-if="project && writable(project, 'project:archive')" :loading="busy" @click="archive">归档项目</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <section v-if="project" class="bid-panel">
      <header class="bid-bar">
        <h1>{{ project.name }}</h1>
        <Status :value="project.status" />
        <div class="grow" />
        <span class="bid-muted">{{ roles[project.myRole] }}</span>
        <el-tag effect="plain">知识版本 V{{ project.knowledgeRevision }}</el-tag>
      </header>
      <el-alert v-if="project.archiveReason" type="info" :closable="false" :title="'已归档 · ' + project.archiveReason" />
      <nav class="bid-tabs" aria-label="项目功能">
        <button v-for="tab in tabs" :key="tab.key" :class="{selected:active===tab.key}" @click="go(tab.key)">
          <el-icon><component :is="tab.icon" /></el-icon>{{ tab.title }}
        </button>
      </nav>
      <component v-if="current" :is="current.view" :key="active + epoch" :project="project" :base="base"
        :selected="selected" @go="go" @changed="refresh" @track="track" />
      <el-empty v-else description="当前账号没有项目功能权限，请联系管理员。" />
    </section>
  </div>
</template>
<script setup>
import { request } from '@/api/bid'
import { can, roles, writable, reason, useAction } from './shared'
import Status from './Status.vue'
import Documents from './Documents.vue'
import SearchEvidence from './SearchEvidence.vue'
import Reviews from './Reviews.vue'
import Gaps from './Gaps.vue'
import Members from './Members.vue'
import Tasks from './Tasks.vue'
import { ElMessage } from 'element-plus'
const props = defineProps({ pid: String }), emit = defineEmits(['back'])
const base = '/' + props.pid
const all = [
  ['materials', '项目材料', 'FolderOpened', Documents, 'document:list'],
  ['search', '证据检索', 'Search', SearchEvidence, 'evidence:query'],
  ['reviews', '技术审查', 'DocumentChecked', Reviews, 'review:list'],
  ['gaps', '补证管理', 'Tickets', Gaps, 'gap:list'],
  ['tasks', '任务与导出', 'Finished', Tasks, 'task:query'],
  ['members', '项目成员', 'User', Members, 'member:list']
].map(([key,title,icon,view,permission]) => ({key,title,icon,view,permission}))
const tabs = computed(() => all.filter(t => can(t.permission)))
const project = ref(), loading = ref(false), error = ref(''), epoch = ref(0)
const route = useRoute(), router = useRouter()
const current = computed(() => tabs.value.find(t => t.key === route.query.tab) || tabs.value[0])
const active = computed(() => current.value?.key)
const selected = computed(() => /^\d{1,19}$/.test(route.query.item) ? String(route.query.item) : '')
const { run, busy } = useAction()
function go(tab, item) {
  router.push({ path: '/index', query: { project: props.pid, tab, item: item || undefined } })
}
function track(id) {
  if (can('task:query')) go('tasks', id)
  else { ElMessage.success('任务已受理'); refresh() }
}
async function refresh() {
  if (loading.value) return
  loading.value = true
  error.value = ''
  try { project.value = await request(base); epoch.value++ }
  catch (e) { error.value = e.message; project.value = null }
  finally { loading.value = false }
}
function archive() {
  run(async () => {
    const why = await reason('归档后项目只读，确认归档？')
    await request(base + '/archive', { reason: why, lockVersion: project.value.lockVersion })
    await refresh()
  })
}
refresh()
</script>
