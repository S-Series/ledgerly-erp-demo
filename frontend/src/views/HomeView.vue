<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, type AuditEntry, type Member, type Role, type Tenant } from '@/api/client'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const router = useRouter()
const tenant = ref<Tenant | null>(null)
const members = ref<Member[]>([])
const audit = ref<AuditEntry[]>([])
const error = ref('')
const roles: Role[] = ['ADMIN', 'SALES', 'WAREHOUSE', 'ACCOUNTING']

async function refresh() {
  error.value = ''
  try {
    tenant.value = await api<Tenant>('GET', '/api/tenant')
    members.value = session.can('members:manage') ? await api<Member[]>('GET', '/api/members') : []
    audit.value = session.can('audit:read') ? await api<AuditEntry[]>('GET', '/api/audit?limit=20') : []
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
}

async function changeRole(member: Member, role: Role) {
  try {
    await api<Member>('PATCH', `/api/members/${member.userId}/role`, { role })
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
  await session.load()
  await refresh()
}

async function logout() {
  await session.logout()
  await router.push({ name: 'login' })
}

onMounted(refresh)
</script>

<template>
  <section v-if="session.me">
    <strong>{{ session.me.displayName }}</strong> ({{ session.me.email }}, {{ session.me.role }})
    <button type="button" @click="logout">로그아웃</button>
    <p v-if="error" class="error">{{ error }}</p>
  </section>

  <section v-if="tenant">
    <h2>{{ tenant.name }}</h2>
    <table>
      <tbody>
        <tr><th>요금제</th><td>{{ tenant.plan }}</td></tr>
        <tr><th>통화</th><td>{{ tenant.currency }}</td></tr>
        <tr><th>세율</th><td>{{ tenant.taxRateBps / 100 }}%</td></tr>
        <tr><th>수주 승인 한도</th><td>{{ tenant.orderApprovalLimit.toLocaleString() }}</td></tr>
        <tr><th>문서 번호 접두어</th><td>{{ tenant.documentPrefix }}</td></tr>
      </tbody>
    </table>
  </section>

  <section v-if="session.can('members:manage')">
    <h2>구성원</h2>
    <table>
      <thead>
        <tr><th>이름</th><th>이메일</th><th>역할</th></tr>
      </thead>
      <tbody>
        <tr v-for="member in members" :key="member.userId">
          <td>{{ member.displayName }}</td>
          <td>{{ member.email }}</td>
          <td>
            <select
              :value="member.role"
              @change="changeRole(member, ($event.target as HTMLSelectElement).value as Role)"
            >
              <option v-for="role in roles" :key="role" :value="role">{{ role }}</option>
            </select>
          </td>
        </tr>
      </tbody>
    </table>
  </section>

  <section v-if="session.can('audit:read')">
    <h2>변경 이력</h2>
    <table>
      <thead>
        <tr><th>시각</th><th>작업</th><th>대상</th><th>이전</th><th>이후</th></tr>
      </thead>
      <tbody>
        <tr v-for="entry in audit" :key="entry.id">
          <td>{{ new Date(entry.createdAt).toLocaleString('ko-KR') }}</td>
          <td>{{ entry.action }}</td>
          <td>{{ entry.targetType }}</td>
          <td>{{ entry.beforeState }}</td>
          <td>{{ entry.afterState }}</td>
        </tr>
      </tbody>
    </table>
  </section>
</template>
