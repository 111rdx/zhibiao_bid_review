<template>
  <div class="bid-bar">
    <h3>项目成员</h3><div class="grow" />
    <el-button v-if="edit" type="primary" icon="Plus" @click="open()">添加成员</el-button>
  </div>
  <Paged :path="base+'/members'">
    <template #default="{rows}">
      <el-table :data="rows">
        <el-table-column prop="displayName" label="成员" min-width="110" />
        <el-table-column prop="userId" label="用户 ID" min-width="100" />
        <el-table-column label="项目角色" min-width="100"><template #default="{row}">{{ roles[row.role] }}</template></el-table-column>
        <el-table-column v-if="edit" fixed="right" width="148" align="right"><template #default="{row}">
          <el-button link type="primary" @click="open(row)">调整角色</el-button>
          <el-button link type="danger" @click="remove(row)">移除</el-button>
        </template></el-table-column>
      </el-table>
    </template>
  </Paged>
  <el-dialog v-model="show" :title="existing?'调整项目角色':'添加项目成员'" width="min(440px,94vw)">
    <el-form label-position="top" @submit.prevent="save">
      <el-form-item label="若依用户 ID"><el-input v-model.trim="userId" :disabled="existing" maxlength="19" placeholder="请填写用户管理中的用户编号" /></el-form-item>
      <el-form-item label="项目角色"><el-select v-model="role"><el-option v-for="(name,key) in roles" :key="key" :label="name" :value="key" /></el-select></el-form-item>
      <p class="bid-muted">成员还需具备对应的系统权限。复核人不能审批自己提交或编辑的应答。</p>
    </el-form>
    <template #footer><el-button type="primary" :loading="busy" @click="save">保存成员</el-button></template>
  </el-dialog>
</template>
<script setup>
import { ElMessageBox } from 'element-plus'
import { request } from '@/api/bid'
import { writable, roles, useAction } from './shared'
import Paged from './Paged.vue'
const props = defineProps({ base:String, project:Object, selected:String })
const emit = defineEmits(['changed','go','track'])
const edit = computed(() => writable(props.project,'member:edit'))
const role = ref(), userId = ref(), existing = ref(false), show = ref(false)
const { busy, run } = useAction()
function open(member) {
  role.value = member?.role || 'VIEWER'
  userId.value = member?.userId || ''
  existing.value = !!member
  show.value = true
}
function save() {
  run(async () => {
    if (!/^[1-9]\d{0,18}$/.test(userId.value)) throw new Error('请输入有效的用户 ID。')
    await request(props.base+'/members/'+userId.value, { lockVersion:props.project.lockVersion, role:role.value },'PUT')
    emit('changed')
  })
}
function remove(member) {
  run(async () => {
    await ElMessageBox.confirm('移除后将立即撤销该成员的项目访问权限。', '移除 '+member.displayName+'？')
    await request(props.base+'/members/'+member.userId+'/remove',{lockVersion:props.project.lockVersion})
    emit('changed')
  })
}
</script>
