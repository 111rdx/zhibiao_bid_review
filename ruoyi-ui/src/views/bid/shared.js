import { computed, ref, onScopeDispose, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { request, query } from '@/api/bid'
import useUserStore from '@/store/modules/user'

export const roles = { OWNER: '负责人', EDITOR: '编辑人', REVIEWER: '复核人', VIEWER: '观察员' }
export const kinds = { TENDER: '招标文件', EVIDENCE: '证明材料', AMENDMENT: '更正公告' }
export const verdicts = { MET: '满足', NOT_MET: '不满足', CONFLICT: '证据冲突', INSUFFICIENT: '证据不足' }
export const labels = {
  ...roles, ...kinds, ...verdicts, ACTIVE: '进行中', ARCHIVED: '已归档', PROCESSING: '解析中',
  READY: '待发布', PUBLISHED: '已发布', SUPERSEDED: '已替代', DRAFT: '草稿', RETURNED: '已退回',
  IN_REVIEW: '待复核', APPROVED: '已批准', STALE: '依据已变更', OPEN: '待补证', SUBMITTED: '已提交',
  CLOSED: '已办结', CANCELLED: '已取消', QUEUED: '排队中', RUNNING: '执行中', FAILED: '失败',
  SUCCEEDED: '已完成', INGEST: '材料解析', REVIEW: '技术研判', EXPORT: '正式导出',
  APPROVE: '通过', RETURN: '退回', SUPPORT: '支持', REFUTE: '反驳', INCONCLUSIVE: '无法确定',
  KNOWLEDGE_CHANGED: '材料已更新，请重新研判', CITATION_REQUIRED: '需勾选有效引用',
  RESPONSE_REQUIRED: '请补充技术应答', MANDATORY_NOT_MET: '强制项不满足',
  DEVIATION_REQUIRED: '请说明偏差', EVIDENCE_EXPIRED: '证明已过期', NO_CLAUSES: '未识别条款',
  INCOMPLETE_CLAUSES: '条款不完整'
}

export function date(value) {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

export function can(code) {
  const granted = useUserStore().permissions
  return granted.includes('*:*:*') || granted.includes('bid:' + code)
}

export function writable(project, code) {
  if (project.status !== 'ACTIVE' || !can(code)) return false
  if (['member:edit', 'project:archive'].includes(code)) return project.myRole === 'OWNER'
  if (code === 'review:approve') return project.myRole === 'REVIEWER'
  return ['OWNER', 'EDITOR'].includes(project.myRole)
}

export function message(error) {
  if (['cancel', 'close'].includes(error)) return
  const { blockers, traceId, errorCode } = error.details || {}
  const reason = Array.isArray(blockers)
    ? blockers.slice(0, 4).map(b => [b.clauseNo, labels[b.code] || b.code].join(' ')).join('，')
    : blockers ? '任务 ' + blockers.tasks + '，补证 ' + blockers.gaps + '，待审 ' + blockers.reviews : ''
  const hint = ['VERSION_CONFLICT', 'KNOWLEDGE_CHANGED'].includes(errorCode) ? '请刷新并核对修改。' : ''
  ElMessage.error({ message: [error.message, reason, hint, traceId].filter(Boolean).join(' · '), duration: 6000, showClose: true })
}

export function useAction() {
  const busy = ref(false)
  let disposed = false
  onScopeDispose(() => { disposed = true })
  async function run(action) {
    if (busy.value || disposed) return
    busy.value = true
    try { await action() } catch (error) { if (!disposed) message(error) }
    finally { busy.value = false }
  }
  return { busy, run }
}

export async function reason(title) {
  const result = await ElMessageBox.prompt('请填写原因，操作将保留记录。', title, {
    inputType: 'textarea', inputValidator: val => !!val?.trim() && val.length <= 500 || '请输入 1 至 500 个字符',
    confirmButtonText: '确认', cancelButtonText: '取消'
  })
  return result.value.trim()
}

// 切换项目、筛选或翻页时丢弃迟到结果。
export function usePage(path, filters = () => ({}), size = 10) {
  const page = ref(1), total = ref(0), rows = ref([]), loading = ref(false), error = ref('')
  const url = computed(() => path() == null ? null : path() + query({ ...filters(), pageNum: page.value, pageSize: size }))
  let generation = 0
  async function reload() {
    const token = ++generation
    rows.value = []
    error.value = ''
    loading.value = false
    if (url.value == null) { total.value = 0; return }
    loading.value = true
    try {
      const result = await request(url.value)
      if (token !== generation) return
      total.value = result.total
      if (!result.rows.length && page.value > 1) page.value = 1
      else rows.value = result.rows
    } catch (e) {
      if (token === generation) { error.value = e.message; total.value = 0 }
    } finally {
      if (token === generation) loading.value = false
    }
  }
  watch(url, reload, { immediate: true })
  onScopeDispose(() => { generation++ })
  return { page, total, rows, loading, error, reload }
}
