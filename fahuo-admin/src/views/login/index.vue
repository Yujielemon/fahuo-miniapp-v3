<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'

import { useAuthStore } from '../../stores/auth'
import { useBrandingStore } from '../../stores/branding'
import { onMounted } from 'vue'
import { getErrorMessage } from '../../api/error'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()
const branding = useBrandingStore()
onMounted(() => { void branding.loadPublic(form.merchantCode || undefined) })

const formRef = ref<FormInstance>()

const form = reactive({
  merchantCode: import.meta.env.DEV ? 'fahuo' : '',
  username: import.meta.env.DEV ? 'admin' : '',
  password: '',
})

const rules: FormRules = {
  merchantCode: [
    {
      required: true,
      message: '请输入商家编码',
      trigger: 'blur',
    },
    {
      pattern: /^[A-Za-z0-9_-]{2,32}$/,
      message: '商家编码格式不正确',
      trigger: 'blur',
    },
  ],
  username: [
    {
      required: true,
      message: '请输入管理员账号',
      trigger: 'blur',
    },
    {
      min: 3,
      max: 32,
      message: '账号长度为3至32位',
      trigger: 'blur',
    },
  ],
  password: [
    {
      required: true,
      message: '请输入登录密码',
      trigger: 'blur',
    },
    {
      min: 1,
      max: 72,
      message: '密码长度不正确',
      trigger: 'blur',
    },
  ],
}

function resolveRedirectTarget(raw: unknown): string {
  if (typeof raw !== 'string') return '/dashboard'
  const isSafe =
    raw.startsWith('/') &&
    !raw.startsWith('//') &&
    !raw.startsWith('/\\') &&
    !raw.startsWith('/login')
  return isSafe ? raw : '/dashboard'
}

async function handleLogin(): Promise<void> {
  if (!formRef.value) return

  try {
    await formRef.value.validate()
  } catch {
    return
  }

  try {
    await auth.login({
      merchantCode: form.merchantCode,
      username: form.username,
      password: form.password,
    })

    ElMessage.success('登录成功')

    await router.replace(
      resolveRedirectTarget(route.query.redirect)
    )
  } catch (error) {
    ElMessage.error(getErrorMessage(error))
  }
}
</script>

<template>
  <div class="login-page">
    <div class="login-decoration" aria-hidden="true">
      <div class="login-decoration-content">
        <div class="brand-mark"><img v-if="branding.logoUrl" :src="branding.logoUrl" alt="" style="width:100%;height:100%;object-fit:contain;border-radius:inherit" /><span v-else>{{ branding.systemName.slice(0, 1) }}</span></div>
        <h1>{{ branding.systemName }}</h1>
        <p>让订单、仓储、发货与经营管理更简单</p>
        <div class="login-decoration-line"></div>
        <span>FAHUO V3.0 MANAGEMENT PLATFORM</span>
      </div>
    </div>

    <div class="login-panel">
      <div class="login-card">
        <div class="login-heading">
          <h2>欢迎登录</h2>
          <p>请使用商家管理员账号登录系统</p>
        </div>

        <el-form
          ref="formRef"
          :model="form"
          :rules="rules"
          label-position="top"
          size="large"
          @submit.prevent="handleLogin"
          @keydown.enter.prevent="handleLogin"
        >
          <el-form-item label="商家编码" prop="merchantCode">
            <el-input
              v-model.trim="form.merchantCode"
              placeholder="请输入商家编码"
              autocomplete="organization"
            />
          </el-form-item>

          <el-form-item label="管理员账号" prop="username">
            <el-input
              v-model.trim="form.username"
              placeholder="请输入管理员账号"
              autocomplete="username"
            />
          </el-form-item>

          <el-form-item label="登录密码" prop="password">
            <el-input
              v-model="form.password"
              type="password"
              placeholder="请输入登录密码"
              show-password
              autocomplete="current-password"
            />
          </el-form-item>

          <el-button
            class="login-submit"
            type="primary"
            size="large"
            native-type="submit"
            :loading="auth.loading"
          >
            登 录
          </el-button>
        </el-form>

        <div class="login-footer">
          发货小程序 V3.0 · 商家管理平台
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
.login-page {
  min-height: 100vh;
  display: grid;
  grid-template-columns: 1fr 1fr;
  background: #fff;
}

.login-decoration {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 60px;
  color: #fff;
  background: linear-gradient(145deg, #172b4d, #2457a7);
}

.login-decoration-content {
  max-width: 460px;

  h1 {
    margin: 28px 0 14px;
    font-size: 36px;
    font-weight: 700;
  }

  p {
    color: #d5e2f5;
    font-size: 16px;
  }

  span {
    color: #b9cbe5;
    font-size: 11px;
    letter-spacing: 2px;
  }
}

.brand-mark {
  display: grid;
  width: 58px;
  height: 58px;
  place-items: center;
  border-radius: 16px;
  background: rgba(255, 255, 255, 0.17);
  font-size: 30px;
  font-weight: 700;
}

.login-decoration-line {
  width: 60px;
  height: 3px;
  margin: 36px 0 18px;
  background: #7eb3ff;
}

.login-panel {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 36px;
}

.login-card {
  width: 100%;
  max-width: 400px;
}

.login-heading {
  margin-bottom: 34px;

  h2 {
    margin: 0 0 12px;
    color: #202939;
    font-size: 29px;
  }

  p {
    margin: 0;
    color: #8490a3;
    font-size: 14px;
  }
}

.login-submit {
  width: 100%;
  margin-top: 12px;
}

.login-footer {
  margin-top: 34px;
  color: #a0a8b5;
  font-size: 12px;
  text-align: center;
}

@media (max-width: 768px) {
  .login-page {
    grid-template-columns: 1fr;
  }

  .login-decoration {
    display: none;
  }

  .login-panel {
    min-height: 100vh;
    padding: 24px;
  }
}
</style>
