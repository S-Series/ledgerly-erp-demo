<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, INVOICE_STATUS_LABELS, type InvoiceStatus, type InvoiceSummary, type Page } from '@/api/client'

const statuses = Object.keys(INVOICE_STATUS_LABELS) as InvoiceStatus[]

const status = ref<InvoiceStatus | ''>('')
const invoices = ref<InvoiceSummary[]>([])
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
    const page = await api<Page<InvoiceSummary>>('GET', `/api/invoices?${query}`)
    invoices.value = more ? [...invoices.value, ...page.items] : page.items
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
    <h2>청구</h2>
    <p v-if="error" class="error">{{ error }}</p>
    <p>청구는 출고된 수주의 상세 화면에서 만들어요.</p>
    <label>
      상태
      <select v-model="status">
        <option value="">전체</option>
        <option v-for="s in statuses" :key="s" :value="s">{{ INVOICE_STATUS_LABELS[s] }}</option>
      </select>
    </label>
    <table>
      <thead>
        <tr>
          <th>청구번호</th><th>청구일</th><th>상태</th><th>거래처</th><th>수주</th><th>합계</th><th>수금</th><th>감액</th><th>잔액</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="invoice in invoices" :key="invoice.id">
          <td><RouterLink :to="`/invoices/${invoice.id}`">{{ invoice.invoiceNo }}</RouterLink></td>
          <td>{{ invoice.invoiceDate }}</td>
          <td>{{ INVOICE_STATUS_LABELS[invoice.status] }}</td>
          <td>{{ invoice.customerCode }} {{ invoice.customerName }}</td>
          <td><RouterLink :to="`/orders/${invoice.orderId}`">{{ invoice.orderNo }}</RouterLink></td>
          <td>{{ invoice.total.toLocaleString() }}</td>
          <td>{{ invoice.paidAmount.toLocaleString() }}</td>
          <td>{{ invoice.creditedAmount.toLocaleString() }}</td>
          <td>{{ invoice.openAmount.toLocaleString() }} {{ invoice.currency }}</td>
        </tr>
        <tr v-if="invoices.length === 0"><td colspan="9">청구가 없어요.</td></tr>
      </tbody>
    </table>
    <button v-if="next" type="button" @click="load(true)">더 보기</button>
  </section>
</template>
