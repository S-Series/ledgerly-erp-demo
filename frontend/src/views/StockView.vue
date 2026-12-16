<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { api, type Balance, type Item, type Movement, type Page, type Warehouse } from '@/api/client'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const canAdjust = computed(() => session.can('inventory:adjust'))

const balances = ref<Balance[]>([])
const nextBalances = ref<string | null>(null)
const movements = ref<Movement[]>([])
const items = ref<Item[]>([])
const warehouses = ref<Warehouse[]>([])
const error = ref('')
const notice = ref('')
const busy = ref(false)

const form = reactive({ kind: 'receipts' as 'receipts' | 'adjustments', itemId: '', warehouseId: '', quantity: 1, reason: '' })

/**
 * One key per submission attempt. It is kept when a request fails without a clear answer, so
 * pressing the button again repeats the same request and the server moves stock at most once.
 * Editing the form makes it a different request, which gets a new key.
 */
let idempotencyKey: string | null = null
watch(form, () => {
  idempotencyKey = null
})

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

async function loadBalances(more: boolean) {
  const query = new URLSearchParams({ limit: '50' })
  if (more && nextBalances.value) {
    query.set('after', nextBalances.value)
  }
  const page = await api<Page<Balance>>('GET', `/api/inventory/balances?${query}`)
  balances.value = more ? [...balances.value, ...page.items] : page.items
  nextBalances.value = page.nextCursor
}

async function refresh() {
  error.value = ''
  try {
    await loadBalances(false)
    movements.value = (await api<Page<Movement>>('GET', '/api/inventory/movements?limit=20')).items
  } catch (e) {
    error.value = message(e)
  }
}

async function submit() {
  busy.value = true
  error.value = ''
  notice.value = ''
  idempotencyKey ??= crypto.randomUUID()
  try {
    const body = {
      itemId: form.itemId,
      warehouseId: form.warehouseId,
      quantity: form.quantity,
      reason: form.reason.trim() || undefined,
    }
    const movement = await api<Movement>('POST', `/api/inventory/${form.kind}`, body, { 'Idempotency-Key': idempotencyKey })
    notice.value = `${movement.sku} / ${movement.warehouseCode}: 재고 ${movement.onHandAfter.toLocaleString()}`
    idempotencyKey = null
    await refresh()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  await refresh()
  if (canAdjust.value) {
    try {
      items.value = (await api<Page<Item>>('GET', '/api/items?limit=200')).items
      warehouses.value = (await api<Page<Warehouse>>('GET', '/api/warehouses?limit=200')).items
    } catch (e) {
      error.value = message(e)
    }
  }
})
</script>

<template>
  <section>
    <h2>재고</h2>
    <p v-if="error" class="error">{{ error }}</p>
    <table>
      <thead>
        <tr><th>SKU</th><th>품목</th><th>창고</th><th>재고</th><th>예약</th><th>가용</th></tr>
      </thead>
      <tbody>
        <tr v-for="row in balances" :key="row.itemId + row.warehouseId">
          <td>{{ row.sku }}</td>
          <td>{{ row.itemName }}</td>
          <td>{{ row.warehouseCode }}</td>
          <td>{{ row.onHand.toLocaleString() }} {{ row.unit }}</td>
          <td>{{ row.reserved.toLocaleString() }}</td>
          <td>{{ row.available.toLocaleString() }}</td>
        </tr>
      </tbody>
    </table>
    <button v-if="nextBalances" type="button" @click="loadBalances(true)">더 보기</button>
  </section>

  <section v-if="canAdjust">
    <h2>입고 / 조정</h2>
    <form @submit.prevent="submit">
      <label>
        구분
        <select v-model="form.kind">
          <option value="receipts">입고</option>
          <option value="adjustments">조정</option>
        </select>
      </label>
      <label>
        품목
        <select v-model="form.itemId" required>
          <option v-for="item in items" :key="item.id" :value="item.id">{{ item.sku }} {{ item.name }}</option>
        </select>
      </label>
      <label>
        창고
        <select v-model="form.warehouseId" required>
          <option v-for="warehouse in warehouses" :key="warehouse.id" :value="warehouse.id">
            {{ warehouse.code }} {{ warehouse.name }}
          </option>
        </select>
      </label>
      <label>
        수량
        <input v-model.number="form.quantity" type="number" :min="form.kind === 'receipts' ? 1 : undefined" required />
      </label>
      <label>
        사유
        <input v-model="form.reason" type="text" maxlength="200" :required="form.kind === 'adjustments'" />
      </label>
      <button type="submit" :disabled="busy">저장</button>
      <span v-if="notice"> {{ notice }}</span>
    </form>
  </section>

  <section>
    <h2>최근 재고 이동</h2>
    <table>
      <thead>
        <tr><th>시각</th><th>구분</th><th>SKU</th><th>창고</th><th>수량</th><th>이동 후 재고</th><th>이동 후 예약</th><th>사유</th></tr>
      </thead>
      <tbody>
        <tr v-for="movement in movements" :key="movement.id">
          <td>{{ new Date(movement.createdAt).toLocaleString('ko-KR') }}</td>
          <td>{{ movement.type }}</td>
          <td>{{ movement.sku }}</td>
          <td>{{ movement.warehouseCode }}</td>
          <td>{{ movement.quantity.toLocaleString() }}</td>
          <td>{{ movement.onHandAfter.toLocaleString() }}</td>
          <td>{{ movement.reservedAfter.toLocaleString() }}</td>
          <td>{{ movement.reason }}</td>
        </tr>
      </tbody>
    </table>
  </section>
</template>
