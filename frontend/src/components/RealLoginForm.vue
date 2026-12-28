<script setup lang="ts">
import { ref } from 'vue'
import { useRealAuth, type RealLoginSession } from '@/composables/useRealAuth'
import type { WorkstationMode } from '@/types/api'

const props = defineProps<{
  workstation: WorkstationMode
}>()

const emit = defineEmits<{
  success: [session: RealLoginSession]
}>()

const realAuth = useRealAuth()
const username = ref('')
const password = ref('')
const validationMessage = ref('')

async function submit() {
  validationMessage.value = ''
  if (!username.value.trim()) {
    validationMessage.value = '请输入账号'
    return
  }
  if (!password.value) {
    validationMessage.value = '请输入密码'
    return
  }
  try {
    const session = await realAuth.login(username.value, password.value, props.workstation)
    password.value = ''
    emit('success', session)
  } catch {
    // 中文错误已由 composable 写入 errorMessage 并在表单内展示。
  }
}
</script>

<template>
  <form class="real-login-form" @submit.prevent="submit">
    <el-alert
      v-if="validationMessage || realAuth.errorMessage.value"
      class="real-login-form__alert"
      type="error"
      show-icon
      :closable="false"
      :title="validationMessage || realAuth.errorMessage.value"
    />
    <label class="real-login-form__field">
      <span>账号</span>
      <el-input
        v-model="username"
        size="large"
        autocomplete="username"
        placeholder="请输入账号"
        :disabled="realAuth.loginLoading.value"
      />
    </label>
    <label class="real-login-form__field">
      <span>密码</span>
      <el-input
        v-model="password"
        size="large"
        type="password"
        show-password
        autocomplete="current-password"
        placeholder="请输入密码"
        :disabled="realAuth.loginLoading.value"
      />
    </label>
    <el-button
      class="real-login-form__submit"
      type="primary"
      size="large"
      native-type="submit"
      :loading="realAuth.loginLoading.value"
    >
      登录
    </el-button>
  </form>
</template>

<style scoped>
.real-login-form {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.real-login-form__field {
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 14px;
  font-weight: 600;
}
.real-login-form__submit {
  width: 100%;
  margin-top: 4px;
}
</style>
