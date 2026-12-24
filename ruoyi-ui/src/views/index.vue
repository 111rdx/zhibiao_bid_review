<template>
  <Workspace v-if="can('project:list') || can('project:add')" />
  <main v-else class="app-container workspace">
    <div class="heading">
      <div>
        <h1>投标工作台</h1>
        <p>{{ user.nickName || user.name }}，欢迎使用智标研判。</p>
      </div>
      <router-link class="account" to="/user/profile">个人中心 <el-icon><ArrowRight /></el-icon></router-link>
    </div>
    <section aria-labelledby="shortcuts">
      <h2 id="shortcuts">常用功能</h2>
      <nav v-if="shortcuts.length" aria-label="常用功能">
        <router-link v-for="item in shortcuts" :key="item.path" :to="item.path">
          <el-icon class="symbol"><component :is="item.icon" /></el-icon>
          <div>
            <strong>{{ item.title }}</strong>
            <p>{{ item.description }}</p>
          </div>
          <el-icon class="next"><ArrowRight /></el-icon>
        </router-link>
      </nav>
      <p v-else>当前账号暂无常用功能权限。可在个人中心查看账号信息，或联系管理员开通菜单权限。</p>
    </section>
  </main>
</template>

<script setup name="Index">
import Workspace from './bid/Workspace.vue'
import { can } from './bid/shared'
import { ArrowRight, User, Key, Bell, Tickets, Monitor, OfficeBuilding } from '@element-plus/icons-vue'
import useUserStore from '@/store/modules/user'
import usePermissionStore from '@/store/modules/permission'

const user = useUserStore()
const permissions = usePermissionStore()

// 快捷入口只从当前账号可见的菜单中选择。
const entries = [
  ['/system/user', User, '维护成员账号与角色分配'],
  ['/system/role', Key, '设置菜单权限与数据范围'],
  ['/system/dept', OfficeBuilding, '维护团队与部门层级'],
  ['/system/notice', Bell, '编写和发布内部通知'],
  ['/monitor/log/operlog', Tickets, '按操作人和时间查询记录'],
  ['/monitor/server', Monitor, '查看服务运行与资源使用情况']
]
const shortcuts = computed(() => {
  const titles = new Map()
  function collect(routes, parent = '') {
    for (const item of routes) {
      if (item.hidden) continue
      const path = item.path.startsWith('/') ? item.path : parent + '/' + item.path
      if (item.children?.length) collect(item.children, path)
      else if (item.meta?.title) titles.set(path, item.meta.title)
    }
  }
  collect(permissions.sidebarRouters)
  return entries
    .filter(([path]) => titles.has(path))
    .map(([path, icon, description]) => ({ path, icon, description, title: titles.get(path) }))
})
</script>

<style scoped>
.workspace {
  max-width: 1240px;
  margin: 0 auto;
  padding: clamp(20px, 4vw, 56px);
  color: var(--el-text-color-primary);
}
.heading, .account, nav a {
  display: flex;
  align-items: center;
  gap: 12px;
}
.heading {
  justify-content: space-between;
  flex-wrap: wrap;
  margin-bottom: 40px;
}
h1, h2, strong {
  margin: 0;
  font-weight: 600;
}
h1 { font-size: 26px; }
h2 { font-size: 18px; margin-bottom: 20px; }
p {
  margin: 8px 0 0;
  color: var(--el-text-color-regular);
  line-height: 1.6;
  font-size: 14px;
}
.account {
  color: var(--el-color-primary);
  gap: 6px;
}
nav {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 270px), 1fr));
  gap: 16px;
}
nav a {
  padding: 22px 16px;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-light);
  border-radius: 10px;
}
nav a:hover, nav a:focus-visible {
  border-color: var(--el-color-primary);
}
.symbol {
  width: 42px;
  height: 42px;
  border-radius: 10px;
  color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
  font-size: 21px;
}
.next {
  color: var(--el-text-color-secondary);
  margin-left: auto;
}
</style>
