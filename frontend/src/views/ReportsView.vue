<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  api,
  type AgingReport,
  type MonthlySalesReport,
  type Page,
  type StockReport,
  type Warehouse,
} from '@/api/client'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
// The same rules as the server: each report belongs to the roles that own its data.
const canAging = computed(() => session.can('ledger:read'))
const canStock = computed(() => session.can('inventory:adjust') || session.can('ledger:read'))
const canSales = computed(() => session.can('sales:order') || session.can('ledger:read'))

const error = ref('')
const asOf = ref('')
const aging = ref<AgingReport | null>(null)
const warehouses = ref<Warehouse[]>([])
const warehouseId = ref('')
const stock = ref<StockReport | null>(null)
const from = ref('')
const to = ref('')
const sales = ref<MonthlySalesReport | null>(null)

const won = (value: number) => value.toLocaleString()

async function run<T>(work: () => Promise<T>): Promise<T | null> {
  error.value = ''
  try {
    return await work()
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
    return null
  }
}

async function loadAging() {
  const query = asOf.value ? `?asOf=${asOf.value}` : ''
  aging.value = await run(() => api<AgingReport>('GET', `/api/reports/ar-aging${query}`))
}

async function loadStock() {
  const query = warehouseId.value ? `?warehouseId=${warehouseId.value}` : ''
  stock.value = await run(() => api<StockReport>('GET', `/api/reports/stock${query}`))
}

async function loadSales() {
  const query = new URLSearchParams()
  if (from.value) {
    query.set('from', from.value)
  }
  if (to.value) {
    query.set('to', to.value)
  }
  sales.value = await run(() => api<MonthlySalesReport>('GET', `/api/reports/monthly-sales?${query}`))
}

onMounted(async () => {
  if (canAging.value) {
    await loadAging()
  }
  if (canStock.value) {
    const page = await run(() => api<Page<Warehouse>>('GET', '/api/warehouses?limit=200'))
    warehouses.value = page?.items ?? []
    await loadStock()
  }
  if (canSales.value) {
    await loadSales()
  }
})
</script>

<template>
  <p v-if="error" class="error">{{ error }}</p>

  <section v-if="canAging">
    <h2>미수금 연령 분석</h2>
    <label>
      기준일
      <input v-model="asOf" type="date" />
      <button type="button" @click="loadAging">조회</button>
    </label>
    <template v-if="aging">
      <p>
        {{ aging.asOf }} 기준 미수금 합계 {{ won(aging.total) }}. 같은 날 원장의 외상매출금(1200) 잔액은
        {{ won(aging.ledgerBalance) }}이고 차이는 {{ won(aging.difference) }}이에요. 만기일 기준이고, 청구에 적용하지 않은 입금(선수금)은
        들어 있지 않아요.
      </p>
      <table>
        <thead>
          <tr>
            <th>거래처</th><th>청구 수</th><th>가장 이른 만기</th><th>만기 전</th><th>1~30일</th><th>31~60일</th><th>61~90일</th>
            <th>90일 초과</th><th>합계</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in aging.customers" :key="row.customerId">
            <td>{{ row.customerCode }} {{ row.customerName }}</td>
            <td>{{ row.invoices }}</td>
            <td>{{ row.oldestDueDate }}</td>
            <td>{{ won(row.current) }}</td>
            <td>{{ won(row.days1to30) }}</td>
            <td>{{ won(row.days31to60) }}</td>
            <td>{{ won(row.days61to90) }}</td>
            <td>{{ won(row.over90) }}</td>
            <td>{{ won(row.total) }}</td>
          </tr>
          <tr v-if="aging.customers.length === 0"><td colspan="9">미수금이 없어요.</td></tr>
        </tbody>
        <tfoot>
          <tr>
            <th>합계</th><th></th><th></th><th>{{ won(aging.current) }}</th><th>{{ won(aging.days1to30) }}</th>
            <th>{{ won(aging.days31to60) }}</th><th>{{ won(aging.days61to90) }}</th><th>{{ won(aging.over90) }}</th>
            <th>{{ won(aging.total) }}</th>
          </tr>
        </tfoot>
      </table>
    </template>
  </section>

  <section v-if="canStock">
    <h2>재고 현황과 평가</h2>
    <label>
      창고
      <select v-model="warehouseId" @change="loadStock">
        <option value="">전체</option>
        <option v-for="w in warehouses" :key="w.id" :value="w.id">{{ w.code }} {{ w.name }}</option>
      </select>
    </label>
    <template v-if="stock">
      <p>
        평가액은 현재 수량 × 품목의 표준원가예요. 이동평균이나 선입선출이 아니고, 원장에 재고 계정과 매출원가 전표가 없어서 장부와 맞춰 볼
        수 없어요. 수량만 재고 이동 내역과 일치해요. 표준원가가 0인 품목 {{ stock.itemsWithoutCost }}개는 평가액에 들어가지 않았어요.
      </p>
      <p>
        수량 {{ won(stock.onHand) }}, 예약 {{ won(stock.reserved) }}, 원가 기준 {{ won(stock.costValue) }}, 판매가 기준
        {{ won(stock.saleValue) }}
      </p>
      <table>
        <thead>
          <tr>
            <th>SKU</th><th>품목</th><th>수량</th><th>예약</th><th>가용</th><th>표준원가</th><th>평가액</th><th>판매가 기준</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in stock.items" :key="row.itemId">
            <td>{{ row.sku }}</td>
            <td>{{ row.name }}</td>
            <td>{{ won(row.onHand) }} {{ row.unit }}</td>
            <td>{{ won(row.reserved) }}</td>
            <td>{{ won(row.available) }}</td>
            <td>{{ won(row.standardCost) }}</td>
            <td>{{ won(row.costValue) }}</td>
            <td>{{ won(row.saleValue) }}</td>
          </tr>
          <tr v-if="stock.items.length === 0"><td colspan="8">재고가 없어요.</td></tr>
        </tbody>
      </table>
    </template>
  </section>

  <section v-if="canSales">
    <h2>월별 매출</h2>
    <label>
      기간
      <input v-model="from" type="month" /> ~ <input v-model="to" type="month" />
      <button type="button" @click="loadSales">조회</button>
    </label>
    <template v-if="sales">
      <p>
        수주는 취소를 뺀 작성 월 기준(세금 포함), 출고와 반품은 수주 단가 기준(세금 제외), 청구와 감액은 청구일·감액일 기준(세금 포함),
        수금은 입금일 기준이에요. 기간을 비우면 최근 12개월이에요.
      </p>
      <table>
        <thead>
          <tr>
            <th>월</th><th>수주 건</th><th>수주액</th><th>출고액</th><th>반품액</th><th>청구 건</th><th>청구액</th><th>감액</th>
            <th>수금</th><th>수금 취소</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in sales.months" :key="row.month">
            <td>{{ row.month }}</td>
            <td>{{ won(row.orders) }}</td>
            <td>{{ won(row.ordered) }}</td>
            <td>{{ won(row.shipped) }}</td>
            <td>{{ won(row.returned) }}</td>
            <td>{{ won(row.invoices) }}</td>
            <td>{{ won(row.invoiced) }}</td>
            <td>{{ won(row.credited) }}</td>
            <td>{{ won(row.collected) }}</td>
            <td>{{ won(row.collectionsReversed) }}</td>
          </tr>
        </tbody>
      </table>
    </template>
  </section>

  <section v-if="!canAging && !canStock && !canSales">
    <p>볼 수 있는 보고서가 없어요.</p>
  </section>
</template>