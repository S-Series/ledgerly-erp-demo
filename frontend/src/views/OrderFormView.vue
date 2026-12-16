<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { api, ApiError, type Customer, type Item, type Order, type Page, type Warehouse } from '@/api/client'

/** Without an id this is a new order; with one it edits that draft. */
const props = defineProps<{ id?: string }>()
const router = useRouter()

const customers = ref<Customer[]>([])
const warehouses = ref<Warehouse[]>([])
const items = ref<Item[]>([])
/** The order as the server last returned it. Its amounts are the only amounts shown. */
const saved = ref<Order | null>(null)
const error = ref('')
const notice = ref('')
const busy = ref(false)

const form = reactive({
  customerId: '',
  warehouseId: '',
  note: '',
  lines: [] as { itemId: string; quantity: number }[],
})
const pick = reactive({ itemId: '', quantity: 1 })

const editable = computed(() => saved.value === null || saved.value.status === 'DRAFT')
const unused = computed(() => items.value.filter((item) => !form.lines.some((line) => line.itemId === item.id)))

function item(id: string): Item | undefined {
  return items.value.find((candidate) => candidate.id === id)
}

function show(order: Order) {
  saved.value = order
  form.customerId = order.customerId
  form.warehouseId = order.warehouseId
  form.note = order.note ?? ''
  form.lines = order.lines.map((line) => ({ itemId: line.itemId, quantity: line.quantity }))
}

function addLine() {
  if (pick.itemId && pick.quantity > 0) {
    form.lines.push({ itemId: pick.itemId, quantity: pick.quantity })
    pick.itemId = ''
    pick.quantity = 1
  }
}

async function save() {
  busy.value = true
  error.value = ''
  notice.value = ''
  const body = {
    customerId: form.customerId,
    warehouseId: form.warehouseId,
    note: form.note.trim() || undefined,
    lines: form.lines,
  }
  try {
    if (saved.value) {
      show(await api<Order>('PUT', `/api/orders/${saved.value.id}`, { ...body, version: saved.value.version }))
      notice.value = '저장했어요. 금액은 서버가 다시 계산한 값이에요.'
    } else {
      const created = await api<Order>('POST', '/api/orders', body)
      await router.replace(`/orders/${created.id}/edit`)
    }
  } catch (e) {
    if (e instanceof ApiError && e.code === 'STALE_VERSION' && saved.value) {
      // Someone else saved this draft first. Take their version; what was typed here is dropped.
      show(await api<Order>('GET', `/api/orders/${saved.value.id}`))
      error.value = '다른 사람이 먼저 수정했어요. 최신 내용을 불러왔으니 다시 수정해 주세요.'
    } else {
      error.value = e instanceof Error ? e.message : String(e)
    }
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  try {
    const [customerPage, warehousePage, itemPage] = await Promise.all([
      api<Page<Customer>>('GET', '/api/customers?limit=200'),
      api<Page<Warehouse>>('GET', '/api/warehouses?limit=200'),
      api<Page<Item>>('GET', '/api/items?limit=200'),
    ])
    customers.value = customerPage.items.filter((customer) => customer.status === 'ACTIVE')
    warehouses.value = warehousePage.items
    items.value = itemPage.items.filter((candidate) => candidate.status === 'ACTIVE')
    if (props.id) {
      show(await api<Order>('GET', `/api/orders/${props.id}`))
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
})
</script>

<template>
  <section>
    <h2>{{ saved ? `수주 수정 ${saved.orderNo}` : '새 수주' }}</h2>
    <p><RouterLink :to="saved ? `/orders/${saved.id}` : '/orders'">{{ saved ? '상세로' : '목록으로' }}</RouterLink></p>
    <p v-if="error" class="error">{{ error }}</p>
    <p v-if="!editable" class="error">작성 중인 수주만 수정할 수 있어요.</p>
    <form v-else @submit.prevent="save">
      <label>
        거래처
        <select v-model="form.customerId" required>
          <option v-for="customer in customers" :key="customer.id" :value="customer.id">
            {{ customer.code }} {{ customer.name }}
          </option>
        </select>
      </label>
      <label>
        출고 창고
        <select v-model="form.warehouseId" required>
          <option v-for="warehouse in warehouses" :key="warehouse.id" :value="warehouse.id">
            {{ warehouse.code }} {{ warehouse.name }}
          </option>
        </select>
      </label>
      <label>
        메모
        <input v-model="form.note" type="text" maxlength="500" />
      </label>

      <table>
        <thead>
          <tr><th>품목</th><th>현재 단가</th><th>수량</th><th></th></tr>
        </thead>
        <tbody>
          <tr v-for="(line, index) in form.lines" :key="line.itemId">
            <td>{{ item(line.itemId)?.sku }} {{ item(line.itemId)?.name ?? '(비활성 품목)' }}</td>
            <td>{{ item(line.itemId)?.unitPrice.toLocaleString() }}</td>
            <td><input v-model.number="line.quantity" type="number" min="1" required /></td>
            <td><button type="button" @click="form.lines.splice(index, 1)">삭제</button></td>
          </tr>
          <tr>
            <td>
              <select v-model="pick.itemId" aria-label="추가할 품목">
                <option value="">품목 선택</option>
                <option v-for="candidate in unused" :key="candidate.id" :value="candidate.id">
                  {{ candidate.sku }} {{ candidate.name }}
                </option>
              </select>
            </td>
            <td>{{ item(pick.itemId)?.unitPrice.toLocaleString() }}</td>
            <td><input v-model.number="pick.quantity" type="number" min="1" aria-label="추가할 수량" /></td>
            <td><button type="button" :disabled="!pick.itemId" @click="addLine">줄 추가</button></td>
          </tr>
        </tbody>
      </table>
      <p>
        <button type="submit" :disabled="busy || form.lines.length === 0">{{ saved ? '저장' : '작성' }}</button>
        <span v-if="notice"> {{ notice }}</span>
      </p>
    </form>
  </section>

  <section v-if="saved">
    <h2>저장된 금액</h2>
    <p>단가와 세율은 저장할 때의 값으로 수주에 복사돼요. 제출한 뒤에는 바뀌지 않아요.</p>
    <table>
      <thead>
        <tr><th>품목</th><th>단가</th><th>수량</th><th>금액</th></tr>
      </thead>
      <tbody>
        <tr v-for="line in saved.lines" :key="line.id">
          <td>{{ line.sku }} {{ line.itemName }}</td>
          <td>{{ line.unitPrice.toLocaleString() }}</td>
          <td>{{ line.quantity.toLocaleString() }} {{ line.unit }}</td>
          <td>{{ line.lineTotal.toLocaleString() }}</td>
        </tr>
        <tr><td colspan="3">공급가액</td><td>{{ saved.subtotal.toLocaleString() }}</td></tr>
        <tr><td colspan="3">세액 ({{ saved.taxRateBps / 100 }}%)</td><td>{{ saved.tax.toLocaleString() }}</td></tr>
        <tr><td colspan="3">합계</td><td>{{ saved.total.toLocaleString() }} {{ saved.currency }}</td></tr>
      </tbody>
    </table>
  </section>
</template>
