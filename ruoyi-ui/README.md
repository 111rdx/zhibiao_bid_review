# 智标研判 · 企业智能投标技术应答与偏差审查平台

管理端基于若依官方 [RuoYi-Vue3](https://github.com/yangzongzhuan/RuoYi-Vue3/tree/2bdbc4b845194759001237fe0a0472509a057e52) 3.9.3，保留上游 [MIT 许可](LICENSE)。当前提供账号登录、个人中心及按菜单权限显示的工作台入口。

在本目录执行 `npm ci` 安装锁定版本的依赖，执行 `npm run dev` 后访问 [本地工作台](http://127.0.0.1:5173)。开发服务仅监听当前电脑。使用登录、验证码和菜单接口前需运行项目后端。

开发环境将 `/dev-api` 转发至 `http://127.0.0.1:8080`，并移除该路径前缀。若后端使用其他端口，在本目录新建 `.env.development.local` 并设置 `VITE_API_TARGET=http://127.0.0.1:端口号` 后重启开发服务。不要在前端环境变量中存放模型密钥。

使用 `npm run build:prod` 构建到 `dist/`。生产服务器需要为前端路由配置 `index.html` 回退，并将 `/prod-api/` 请求去掉前缀后转发给后端。
