<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  ApiError,
  INVOICE_STATUS_LABELS,
  ORDER_STATUS_LABELS,
  type Invoice,
  type InvoiceSummary,
  type Order,
  type Page,
  type Shipment,
  type TimelineEntry,
} from '@/api/client'
import { useSessionStore } from '@/stores/session'

const props = defineProps<{ id: string }>()
const session = useSessionStore()

const order = ref<Order | null>(null)
const shipments = ref<Shipment[]>([])
const timeline = ref<TimelineEntry[]>([])
const invoices = ref<InvoiceSummary[]>([])
const error = ref('')
const notice = ref('')
const busy = ref(false)
const reason = ref('')
/** Quantity to ship per order line id, and to return per shipment line id. */
const shipQty = reactive<Record<string, number>>({})
const returnQty = reactive<Record<string, number>>({})
const returnReason = ref('')

/**
 * One key per shipment or return attempt, kept until the server gives a clear answer. Pressing
 * the button again after a timeout repeats the same request, and the server posts it once.
 */
const keys: Record<string, string> = {}

const ACTION_LABELS: Record<string, string> = {
  ORDER_CREATED: '작성',
  ORDER_UPDATED: '수정',
  ORDER_SUBMITTED: '제출',
  ORDER_APPROVED: '승인',
  ORDER_REJECTED: '반려',
  ORDER_ALLOCATED: '재고 할당',
  ORDER_SHIPPED: '출고',
  ORDER_RETURNED: '반품',
  ORDER_INVOICED: '청구',
  ORDER_CANCELLED: '취소',
  ORDER_CLOSED: '마감',
}
const APPROVAL_REASON_LABELS: Record<string, string> = {
  ORDER_LIMIT: '수주 금액이 승인 한도를 넘어요',
  CREDIT_LIMIT: '거래처의 여신 한도를 넘어요',
}

const status = computed(() => order.value?.status)
const canOrder = computed(() => session.can('sales:order'))
const canApprove = computed(() => session.can('sales:approve'))
const canShip = computed(() => session.can('inventory:ship'))
/** Something has shipped; whether any of it is still uninvoiced is the server's answer. */
const canInvoice = computed(
  () => session.can('billing:invoice') && ['PARTIALLY_SHIPPED', 'SHIPPED', 'CLOSED'].includes(status.value ?? ''),
)
const isOwn = computed(
  () => order.value?.createdBy === session.me?.userId || order.value?.submittedBy === session.me?.userId,
)
const open = computed(() => status.value === 'CONFIRMED' || status.value === 'PARTIALLY_SHIPPED')
const hasBackorder = computed(() => order.value?.lines.some((line) => line.backorderedQty > 0) ?? false)
const hasReserved = computed(() => order.value?.lines.some((line) => line.reservedQty > 0) ?? false)
const canCancel = computed(
  () => canOrder.value && ['DRAFT', 'PENDING_APPROVAL', 'CONFIRMED'].includes(status.value ?? ''),
)
const canClose = computed(() => canOrder.value && status.value === 'PARTIALLY_SHIPPED')

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

async function load() {
  const [loaded, shipmentList, entries, invoiceList] = await Promise.all([
    api<Order>('GET', `/api/orders/${props.id}`),
    api<Shipment[]>('GET', `/api/orders/${props.id}/shipments`),
    api<TimelineEntry[]>('GET', `/api/orders/${props.id}/timeline`),
    api<Page<InvoiceSummary>>('GET', `/api/invoices?orderId=${props.id}&limit=200`),
  ])
  order.value = loaded
  invoices.value = invoiceList.items
  shipments.value = shipmentList
  timeline.value = entries
  for (const line of loaded.lines) {
    shipQty[line.id] = line.reservedQty
  }
  for (const shipment of shipmentList) {
    for (const line of shipment.lines) {
      returnQty[line.id] = 0
    }
  }
}

/** Runs one action, then shows the order as it is now, whether the action worked or not. */
async function run(done: string, action: () => Promise<unknown>) {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await action()
    notice.value = done
    reason.value = ''
  } catch (e) {
    error.value =
      e instanceof ApiError && e.code === 'STALE_VERSION'
        ? '그 사이에 수주가 바뀌었어요. 최신 내용을 불러왔으니 확인하고 다시 눌러 주세요.'
        : message(e)
  }
  try {
    await load()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

function act(action: string, done: string, withReason = false) {
  const current = order.value
  if (!current) {
    return
  }
  const body = withReason ? { version: current.version, reason: reason.value } : { version: current.version }
  return run(done, () => api<Order>('POST', `/api/orders/${current.id}/${action}`, body))
}

function allocate() {
  return run('가용 재고만큼 할당했어요.', () => api<Order>('POST', `/api/orders/${props.id}/allocate`))
}

function ship() {
  const lines = Object.entries(shipQty)
    .filter(([, quantity]) => quantity > 0)
    .map(([lineId, quantity]) => ({ lineId, quantity }))
  keys.ship ??= crypto.randomUUID()
  return run('출고했어요.', async () => {
    await api<Shipment>('POST', `/api/orders/${props.id}/shipments`, { lines }, { 'Idempotency-Key': keys.ship! })
    delete keys.ship
  })
}

function invoice() {
  keys.invoice ??= crypto.randomUUID()
  return run('출고됐지만 아직 청구하지 않은 수량을 청구했어요.', async () => {
    try {
      await api<Invoice>('POST', `/api/orders/${props.id}/invoices`, undefined, { 'Idempotency-Key': keys.invoice! })
    } catch (e) {
      // A refusal is a clear answer too: the next press is a new request.
      if (e instanceof ApiError) {
        delete keys.invoice
      }
      throw e
    }
    delete keys.invoice
  })
}

function giveBack(shipment: Shipment) {
  const lines = shipment.lines
    .filter((line) => (returnQty[line.id] ?? 0) > 0)
    .map((line) => ({ lineId: line.id, quantity: returnQty[line.id] }))
  keys[shipment.id] ??= crypto.randomUUID()
  return run('반품을 받았어요.', async () => {
    await api('POST', `/api/shipments/${shipment.id}/returns`, { reason: returnReason.value, lines }, {
      'Idempotency-Key': keys[shipment.id]!,
    })
    delete keys[shipment.id]
    returnReason.value = ''
  })
}

/** A different quantity is a different request, so it must not reuse the key of the last attempt. */
function forget(key: string) {
  delete keys[key]
}

onMounted(async () => {
  try {
    await load()
  } catch (e) {
    error.value = message(e)
  }
})
</script>

<template>
  <p><RouterLink to="/orders">수주 목록</RouterLink></p>
  <p v-if="error" class="error">{{ error }}</p>
  <p v-if="notice">{{ notice }}</p>

  <template v-if="order">
    <section>
      <h2>{{ order.orderNo }} · {{ ORDER_STATUS_LABELS[order.status] }}</h2>
      <p>
        거래처 {{ order.customerCode }} {{ order.customerName }} · 창고 {{ order.warehouseCode }}
        <span v-if="order.note"> · 메모 {{ order.note }}</span>
      </p>
      <p v-if="order.status === 'PENDING_APPROVAL'">
        승인이 필요한 이유:
        <span v-for="why in order.approvalReasons" :key="why">{{ APPROVAL_REASON_LABELS[why] ?? why }}. </span>
      </p>
      <p v-if="order.status === 'DRAFT' && order.rejectionReason">반려 사유: {{ order.rejectionReason }}</p>
      <p v-if="order.closeReason">{{ order.status === 'CANCELLED' ? '취소' : '마감' }} 사유: {{ order.closeReason }}</p>
      <table>
        <thead>
          <tr>
            <th>품목</th><th>단가</th><th>수량</th><th>금액</th><th>할당</th><th>출고</th><th>미할당</th><th>반품</th>
            <th v-if="canShip && open">이번 출고</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="line in order.lines" :key="line.id">
            <td>{{ line.sku }} {{ line.itemName }}</td>
            <td>{{ line.unitPrice.toLocaleString() }}</td>
            <td>{{ line.quantity.toLocaleString() }} {{ line.unit }}</td>
            <td>{{ line.lineTotal.toLocaleString() }}</td>
            <td>{{ line.reservedQty.toLocaleString() }}</td>
            <td>{{ line.shippedQty.toLocaleString() }}</td>
            <td>{{ line.backorderedQty.toLocaleString() }}</td>
            <td>{{ line.returnedQty.toLocaleString() }}</td>
            <td v-if="canShip && open">
              <input
                v-model.number="shipQty[line.id]"
                type="number"
                min="0"
                :max="line.reservedQty"
                :aria-label="`${line.sku} 출고 수량`"
                @input="forget('ship')"
              />
            </td>
          </tr>
          <tr><td colspan="3">공급가액</td><td colspan="5">{{ order.subtotal.toLocaleString() }}</td></tr>
          <tr><td colspan="3">세액 ({{ order.taxRateBps / 100 }}%)</td><td colspan="5">{{ order.tax.toLocaleString() }}</td></tr>
          <tr><td colspan="3">합계</td><td colspan="5">{{ order.total.toLocaleString() }} {{ order.currency }}</td></tr>
        </tbody>
      </table>
    </section>

    <section>
      <h2>할 수 있는 일</h2>
      <p v-if="canOrder && order.status === 'DRAFT'">
        <RouterLink :to="`/orders/${order.id}/edit`">수정</RouterLink>
        <button type="button" :disabled="busy" @click="act('submit', '제출했어요.')">제출</button>
      </p>
      <template v-if="canApprove && order.status === 'PENDING_APPROVAL'">
        <p v-if="isOwn">본인이 작성하거나 제출한 수주는 승인하거나 반려할 수 없어요. 다른 사람이 해야 해요.</p>
        <p v-else>
          <button type="button" :disabled="busy" @click="act('approve', '승인했어요.')">승인</button>
          <input v-model="reason" type="text" maxlength="200" placeholder="반려 사유" aria-label="반려 사유" />
          <button type="button" :disabled="busy || !reason.trim()" @click="act('reject', '반려했어요.', true)">반려</button>
        </p>
      </template>
      <p v-if="(canOrder || canShip) && open && hasBackorder">
        <button type="button" :disabled="busy" @click="allocate">미할당 수량 다시 할당</button>
      </p>
      <p v-if="canShip && open">
        <button type="button" :disabled="busy || !hasReserved" @click="ship">위 수량으로 출고</button>
        <span v-if="!hasReserved"> 할당된 재고가 없어요.</span>
      </p>
      <p v-if="canInvoice">
        <button type="button" :disabled="busy" @click="invoice">청구 생성</button>
        출고됐지만 아직 청구하지 않은 수량 전부를 청구 한 건으로 만들어요.
      </p>
      <p v-if="canCancel || canClose">
        <input v-model="reason" type="text" maxlength="200" placeholder="사유" aria-label="취소 또는 마감 사유" />
        <button v-if="canCancel" type="button" :disabled="busy || !reason.trim()" @click="act('cancel', '취소했어요.', true)">
          수주 취소
        </button>
        <button v-if="canClose" type="button" :disabled="busy || !reason.trim()" @click="act('close', '마감했어요.', true)">
          남은 수량 포기하고 마감
        </button>
      </p>
    </section>

    <section v-if="shipments.length">
      <h2>출고</h2>
      <div v-for="shipment in shipments" :key="shipment.id">
        <h3>{{ shipment.shipmentNo }} · {{ new Date(shipment.createdAt).toLocaleString('ko-KR') }}</h3>
        <table>
          <thead>
            <tr><th>품목</th><th>출고</th><th>반품됨</th><th v-if="canShip">이번 반품</th></tr>
          </thead>
          <tbody>
            <tr v-for="line in shipment.lines" :key="line.id">
              <td>{{ line.sku }} {{ line.itemName }}</td>
              <td>{{ line.quantity.toLocaleString() }} {{ line.unit }}</td>
              <td>{{ line.returnedQty.toLocaleString() }}</td>
              <td v-if="canShip">
                <input
                  v-model.number="returnQty[line.id]"
                  type="number"
                  min="0"
                  :max="line.quantity - line.returnedQty"
                  :aria-label="`${shipment.shipmentNo} ${line.sku} 반품 수량`"
                  @input="forget(shipment.id)"
                />
              </td>
            </tr>
          </tbody>
        </table>
        <p v-if="canShip">
          <input
            v-model="returnReason"
            type="text"
            maxlength="200"
            placeholder="반품 사유"
            :aria-label="`${shipment.shipmentNo} 반품 사유`"
            @input="forget(shipment.id)"
          />
          <button
            type="button"
            :disabled="busy || !returnReason.trim() || !shipment.lines.some((line) => (returnQty[line.id] ?? 0) > 0)"
            @click="giveBack(shipment)"
          >
            반품 받기
          </button>
        </p>
      </div>
    </section>

    <section v-if="invoices.length">
      <h2>청구</h2>
      <table>
        <thead>
          <tr><th>청구번호</th><th>청구일</th><th>상태</th><th>합계</th><th>수금</th><th>감액</th><th>잔액</th></tr>
        </thead>
        <tbody>
          <tr v-for="row in invoices" :key="row.id">
            <td><RouterLink :to="`/invoices/${row.id}`">{{ row.invoiceNo }}</RouterLink></td>
            <td>{{ row.invoiceDate }}</td>
            <td>{{ INVOICE_STATUS_LABELS[row.status] }}</td>
            <td>{{ row.total.toLocaleString() }}</td>
            <td>{{ row.paidAmount.toLocaleString() }}</td>
            <td>{{ row.creditedAmount.toLocaleString() }}</td>
            <td>{{ row.openAmount.toLocaleString() }}</td>
          </tr>
        </tbody>
      </table>
    </section>

    <section>
      <h2>이력</h2>
      <table>
        <thead>
          <tr><th>시각</th><th>한 일</th><th>누가</th><th>상태 변화</th><th>사유 / 문서</th><th>요청 ID</th></tr>
        </thead>
        <tbody>
          <tr v-for="(entry, index) in timeline" :key="index">
            <td>{{ new Date(entry.at).toLocaleString('ko-KR') }}</td>
            <td>{{ ACTION_LABELS[entry.action] ?? entry.action }}</td>
            <td>{{ entry.actorName }}</td>
            <td>
              <span v-if="entry.toStatus">
                {{ entry.fromStatus ? ORDER_STATUS_LABELS[entry.fromStatus] + ' → ' : '' }}{{ ORDER_STATUS_LABELS[entry.toStatus] }}
              </span>
            </td>
            <td>
              {{ entry.reason }}
              <span v-if="entry.document">
                {{ entry.document.number }}:
                <span v-for="line in entry.document.lines" :key="line.sku"> {{ line.sku }} × {{ line.quantity.toLocaleString() }}</span>
              </span>
            </td>
            <td>{{ entry.requestId?.slice(0, 8) }}</td>
          </tr>
        </tbody>
      </table>
    </section>
  </template>
</template>
