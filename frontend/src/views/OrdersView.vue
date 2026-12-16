<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ORDER_STATUS_LABELS, type OrderStatus, type OrderSummary, type Page } from '@/api/client'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const statuses = Object.keys(ORDER_STATUS_LABELS) as OrderStatus[]

const status = ref<OrderStatus | ''>('')
const orders = ref<OrderSummary[]>([])
const next = ref<string | null>(null)
const error = ref('')

async function load(more: boolean) {
  error.value = ''
  const query = new URLSearchParams({ limit: '50' })
  if (status.value) {
    query.set('status', status.value)
  }
  if (more && next.value) {
    query.set('after', next.value)
  }
  try {
    const page = await api<Page<OrderSummary>>('GET', `/api/orders?${query}`)
    orders.value = more ? [...orders.value, ...page.items] : page.items
    next.value = page.nextCursor
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
}

watch(status, () => load(false))
onMounted(() => load(false))
</script>

<template>
  <section>
    <h2>수주</h2>
    <p v-if="error" class="error">{{ error }}</p>
    <label>
      상태
      <select v-model="status">
        <option value="">전체</option>
        <option v-for="s in statuses" :key="s" :value="s">{{ ORDER_STATUS_LABELS[s] }}</option>
      </select>
    </label>
    <p v-if="session.can('sales:order')"><RouterLink to="/orders/new">새 수주 작성</RouterLink></p>
    <table>
      <thead>
        <tr><th>수주번호</th><th>상태</th><th>거래처</th><th>창고</th><th>합계</th><th>작성 시각</th></tr>
      </thead>
      <tbody>
        <tr v-for="order in orders" :key="order.id">
          <td><RouterLink :to="`/orders/${order.id}`">{{ order.orderNo }}</RouterLink></td>
          <td>{{ ORDER_STATUS_LABELS[order.status] }}</td>
          <td>{{ order.customerCode }} {{ order.customerName }}</td>
          <td>{{ order.warehouseCode }}</td>
          <td>{{ order.total.toLocaleString() }} {{ order.currency }}</td>
          <td>{{ new Date(order.createdAt).toLocaleString('ko-KR') }}</td>
        </tr>
        <tr v-if="orders.length === 0"><td colspan="6">수주가 없어요.</td></tr>
      </tbody>
    </table>
    <button v-if="next" type="button" @click="load(true)">더 보기</button>
  </section>
</template>
