<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const router = useRouter()
const email = ref('admin@moa.example')
const password = ref('demo1234')
const error = ref('')
const busy = ref(false)

async function submit() {
  busy.value = true
  error.value = ''
  try {
    await session.login(email.value, password.value)
    await router.push({ name: 'home' })
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section>
    <h1>Ledgerly</h1>
    <form @submit.prevent="submit">
      <label>이메일 <input v-model="email" type="email" autocomplete="username" required /></label>
      <label>비밀번호 <input v-model="password" type="password" autocomplete="current-password" required /></label>
      <button type="submit" :disabled="busy">로그인</button>
      <p v-if="error" class="error">{{ error }}</p>
    </form>
    <p>
      데모 계정: admin, sales, warehouse, accounting @ moa.example 또는 nuri.example. 비밀번호는 모두 demo1234.
    </p>
  </section>
</template>
