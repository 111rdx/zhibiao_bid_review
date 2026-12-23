<template>
  <div class="login">
    <el-form ref="loginRef" :model="loginForm" :rules="loginRules" class="login-form">
      <header class="title">
        <img src="/zhibiao.svg" alt="" width="38" height="38">
        <h1>{{ title }}</h1>
      </header>
      <p class="subtitle">企业智能投标技术应答与偏差审查平台</p>
      <el-form-item prop="username">
        <el-input
          v-model="loginForm.username"
          type="text"
          size="large"
          autocomplete="username"
          placeholder="账号"
        >
          <template #prefix><svg-icon icon-class="user" class="el-input__icon input-icon" /></template>
        </el-input>
      </el-form-item>
      <el-form-item prop="password">
        <el-input
          v-model="loginForm.password"
          type="password"
          size="large"
          autocomplete="current-password"
          placeholder="密码"
          @keyup.enter="handleLogin"
        >
          <template #prefix><svg-icon icon-class="password" class="el-input__icon input-icon" /></template>
        </el-input>
      </el-form-item>
      <el-form-item prop="code" v-if="captchaEnabled">
        <el-input
          v-model="loginForm.code"
          size="large"
          auto-complete="off"
          placeholder="验证码"
          style="width: 63%"
          @keyup.enter="handleLogin"
        >
          <template #prefix><svg-icon icon-class="validCode" class="el-input__icon input-icon" /></template>
        </el-input>
        <div class="login-code">
          <button type="button" class="captcha" @click="getCode" aria-label="刷新验证码">
            <img v-if="codeUrl" :src="codeUrl" alt="验证码" />
            <span v-else>重新加载</span>
          </button>
        </div>
      </el-form-item>
      <el-form-item style="width:100%;">
        <el-button
          :loading="loading"
          size="large"
          type="primary"
          style="width:100%;"
          @click.prevent="handleLogin"
        >
          <span v-if="!loading">登 录</span>
          <span v-else>登 录 中...</span>
        </el-button>
        <div style="float: right;" v-if="register">
          <router-link class="link-type" :to="'/register'">立即注册</router-link>
        </div>
      </el-form-item>
    </el-form>
  </div>
</template>

<script setup>
import { getCodeImg } from "@/api/login"
import useUserStore from '@/store/modules/user'

const title = import.meta.env.VITE_APP_TITLE
const userStore = useUserStore()
const route = useRoute()
const router = useRouter()
const { proxy } = getCurrentInstance()

const loginForm = ref({
  username: "",
  password: "",
  code: "",
  uuid: ""
})

const loginRules = {
  username: [{ required: true, trigger: "blur", message: "请输入您的账号" }],
  password: [{ required: true, trigger: "blur", message: "请输入您的密码" }],
  code: [{ required: true, trigger: "change", message: "请输入验证码" }]
}

const codeUrl = ref("")
const loading = ref(false)
// 验证码开关
const captchaEnabled = ref(true)
// 注册开关
const register = ref(false)
const redirect = ref(undefined)

watch(route, (newRoute) => {
    redirect.value = newRoute.query && newRoute.query.redirect
}, { immediate: true })

function handleLogin() {
  proxy.$refs.loginRef.validate(valid => {
    if (valid) {
      loading.value = true
      // 调用action的登录方法
      userStore.login(loginForm.value).then(() => {
        const query = route.query
        const otherQueryParams = Object.keys(query).reduce((acc, cur) => {
          if (cur !== "redirect") {
            acc[cur] = query[cur]
          }
          return acc
        }, {})
        router.push({ path: redirect.value || "/", query: otherQueryParams })
      }).catch(() => {
        loading.value = false
        // 重新获取验证码
        if (captchaEnabled.value) {
          getCode()
        }
      })
    }
  })
}

function getCode() {
  codeUrl.value = ""
  loginForm.value.code = ""
  loginForm.value.uuid = ""
  getCodeImg().then(res => {
    captchaEnabled.value = res.captchaEnabled !== false
    if (captchaEnabled.value) {
      codeUrl.value = "data:image/gif;base64," + res.img
      loginForm.value.uuid = res.uuid
    }
  }).catch(() => {
    // 接口错误由请求拦截器提示，保留验证码重试入口。
    captchaEnabled.value = true
  })
}

getCode()
</script>

<style scoped>
.login {
  display: grid;
  place-items: center;
  min-height: 100%;
  padding: 24px 16px;
  background-color: #112845;
  background-image: linear-gradient(#ffffff06 1px, transparent 1px),
    linear-gradient(90deg, #ffffff06 1px, transparent 1px),
    radial-gradient(ellipse at 70% 10%, #214c72, transparent 72%);
  background-size: 48px 48px, 48px 48px, cover;
}
.login-form {
  width: min(408px, 100%);
  min-width: 0;
  padding: 36px clamp(24px, 6vw, 40px) 22px;
  border-radius: 16px;
  background: var(--el-bg-color-overlay);
  box-shadow: 0 24px 72px #0013284d;
}
.title {
  display: flex;
  align-items: center;
  gap: 12px;
}
.title h1 {
  margin: 0;
  font-size: 26px;
  font-weight: 650;
  letter-spacing: 2px;
  color: var(--el-text-color-primary);
}
.subtitle {
  margin: 12px 0 28px;
  color: var(--el-text-color-regular);
  font-size: 14px;
}
.login-form :deep(.el-form-item) {
  margin-bottom: 22px;
}
.login-code {
  width: 37%;
  padding-left: 12px;
}
.captcha {
  width: 100%;
  height: 40px;
  display: grid;
  place-items: center;
  border: 0;
  padding: 0;
  background: var(--el-fill-color-light);
  color: var(--el-color-primary);
  font-size: 13px;
  border-radius: 4px;
  cursor: pointer;
  overflow: hidden;
}
.captcha img {
  width: 100%;
  height: 40px;
}
</style>
