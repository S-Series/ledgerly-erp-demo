<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  APPLICATION_REASON_LABELS,
  INVOICE_STATUS_LABELS,
  PAYMENT_ATTEMPT_STATUS_LABELS,
  type Invoice,
  type JournalEntry,
  type Page,
  type PaymentAttempt,
  type PaymentConfig,
  type PaymentStart,
} from '@/api/client'
import { requestCardPayment } from '@/api/toss'
import { useSessionStore } from '@/stores/session'

const props = defineProps<{ id: string }>()
const session = useSessionStore()

const invoice = ref<Invoice | null>(null)
const entries = ref<JournalEntry[]>([])
const error = ref('')
const notice = ref('')
const busy = ref(false)
const reason = ref('')
const gateway = ref<PaymentConfig | null>(null)
const attempts = ref<PaymentAttempt[]>([])
/** Per attempt id: the reason and amount of a cancel, and the idempotency key of the request being sent. */
const cancelReason = reactive<Record<string, string>>({})
const cancelAmount = reactive<Record<string, number | undefined>>({})
const cancelKeys: Record<string, string> = {}

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

/** The entries of the invoice itself and of every credit note against it, oldest first. */
async function loadEntries(loaded: Invoice) {
  if (!session.can('ledger:read')) {
    entries.value = []
    return
  }
  const sources = [
    ['INVOICE', loaded.invoiceNo],
    ...loaded.creditNotes.map((note) => ['CREDIT_NOTE', note.creditNo]),
  ]
  const pages = await Promise.all(
    sources.map(([type, number]) =>
      api<Page<JournalEntry>>('GET', `/api/ledger/entries?${new URLSearchParams({ sourceType: type!, sourceId: number! })}`),
    ),
  )
  entries.value = pages.flatMap((page) => page.items).sort((a, b) => a.id - b.id)
}

async function load() {
  const loaded = await api<Invoice>('GET', `/api/invoices/${props.id}`)
  invoice.value = loaded
  attempts.value = await api<PaymentAttempt[]>('GET', `/api/invoices/${props.id}/payment-attempts`)
  await loadEntries(loaded)
}

/**
 * Has the server create a payment attempt (it decides the amount and the order id), then opens
 * the Toss payment window. Toss sends the browser on to /payments/toss/success or /fail.
 */
async function payWithToss() {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const started = await api<PaymentStart>('POST', `/api/invoices/${props.id}/payment-attempts`)
    await requestCardPayment({
      clientKey: started.clientKey,
      customerKey: started.customerKey,
      orderId: started.attempt.orderId,
      orderName: started.attempt.orderName,
      amount: started.attempt.amount,
      currency: started.attempt.currency,
    })
  } catch (e) {
    // Closing the payment window ends up here too; the attempt stays unpaid and expires by itself.
    error.value = message(e)
  }
  try {
    await load()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

/** Returns money through Toss: all that is left of the payment, or the amount entered. */
async function cancelPayment(attempt: PaymentAttempt) {
  busy.value = true
  error.value = ''
  notice.value = ''
  cancelKeys[attempt.id] ??= crypto.randomUUID()
  try {
    await api<PaymentAttempt>(
      'POST',
      `/api/payment-attempts/${attempt.id}/cancel`,
      { reason: cancelReason[attempt.id], amount: cancelAmount[attempt.id] || undefined },
      { 'Idempotency-Key': cancelKeys[attempt.id]! },
    )
    delete cancelKeys[attempt.id]
    delete cancelReason[attempt.id]
    delete cancelAmount[attempt.id]
    notice.value = '토스에서 결제를 취소했고, 입금을 역분개했어요.'
  } catch (e) {
    error.value = message(e)
  }
  try {
    await load()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

async function voidInvoice() {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await api<Invoice>('POST', `/api/invoices/${props.id}/void`, { reason: reason.value })
    notice.value = '남은 금액 전부를 대변전표(크레딧 노트)로 감액했어요. 청구 자체는 그대로 남아 있어요.'
    reason.value = ''
  } catch (e) {
    error.value = message(e)
  }
  try {
    await load()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  try {
    gateway.value = await api<PaymentConfig>('GET', '/api/payments/config')
    await load()
  } catch (e) {
    error.value = message(e)
  }
})
</script>

<template>
  <p><RouterLink to="/invoices">청구 목록</RouterLink></p>
  <p v-if="error" class="error">{{ error }}</p>
  <p v-if="notice">{{ notice }}</p>

  <template v-if="invoice">
    <section>
      <h2>{{ invoice.invoiceNo }} · {{ INVOICE_STATUS_LABELS[invoice.status] }}</h2>
      <p>
        거래처 {{ invoice.customerCode }} {{ invoice.customerName }} · 청구일 {{ invoice.invoiceDate }} · 수주
        <RouterLink :to="`/orders/${invoice.orderId}`">{{ invoice.orderNo }}</RouterLink>
      </p>
      <table>
        <thead>
          <tr><th>품목</th><th>단가</th><th>수량</th><th>금액</th><th>감액된 수량</th></tr>
        </thead>
        <tbody>
          <tr v-for="line in invoice.lines" :key="line.id">
            <td>{{ line.sku }} {{ line.itemName }}</td>
            <td>{{ line.unitPrice.toLocaleString() }}</td>
            <td>{{ line.quantity.toLocaleString() }} {{ line.unit }}</td>
            <td>{{ line.lineTotal.toLocaleString() }}</td>
            <td>{{ line.creditedQty.toLocaleString() }}</td>
          </tr>
          <tr><td colspan="3">공급가액</td><td colspan="2">{{ invoice.subtotal.toLocaleString() }}</td></tr>
          <tr><td colspan="3">세액</td><td colspan="2">{{ invoice.tax.toLocaleString() }}</td></tr>
          <tr><td colspan="3">합계</td><td colspan="2">{{ invoice.total.toLocaleString() }} {{ invoice.currency }}</td></tr>
          <tr><td colspan="3">수금</td><td colspan="2">{{ invoice.paidAmount.toLocaleString() }}</td></tr>
          <tr><td colspan="3">감액</td><td colspan="2">{{ invoice.creditedAmount.toLocaleString() }}</td></tr>
          <tr><td colspan="3">잔액</td><td colspan="2">{{ invoice.openAmount.toLocaleString() }}</td></tr>
        </tbody>
      </table>
    </section>

    <section v-if="session.can('billing:invoice') && invoice.status !== 'VOID'">
      <h2>청구 취소</h2>
      <p>청구를 지우거나 고치지 않고, 남은 금액만큼 대변전표를 만들어요. 이미 받은 돈은 거래처의 미적용 입금으로 돌아가요.</p>
      <input v-model="reason" type="text" maxlength="200" placeholder="취소 사유" aria-label="청구 취소 사유" />
      <button type="button" :disabled="busy || !reason.trim()" @click="voidInvoice">청구 취소</button>
    </section>

    <section v-if="gateway?.enabled && (attempts.length || session.can('payments:match'))">
      <h2>토스 결제</h2>
      <p v-if="session.can('payments:match') && invoice.openAmount > 0">
        <button type="button" :disabled="busy" @click="payWithToss">
          토스로 결제 ({{ invoice.openAmount.toLocaleString() }} {{ invoice.currency }})
        </button>
        테스트 키로만 동작하고 실제 결제는 일어나지 않아요.
      </p>
      <table v-if="attempts.length">
        <thead>
          <tr><th>시각</th><th>주문번호</th><th>금액</th><th>취소</th><th>상태</th><th>입금</th></tr>
        </thead>
        <tbody>
          <template v-for="attempt in attempts" :key="attempt.id">
            <tr>
              <td>{{ new Date(attempt.createdAt).toLocaleString('ko-KR') }}</td>
              <td>{{ attempt.orderId }}</td>
              <td>{{ attempt.amount.toLocaleString() }}</td>
              <td>{{ attempt.canceledAmount.toLocaleString() }}</td>
              <td>
                {{ PAYMENT_ATTEMPT_STATUS_LABELS[attempt.status] }}
                <template v-if="attempt.failureCode">({{ attempt.failureCode }})</template>
              </td>
              <td>{{ attempt.receiptNo }}</td>
            </tr>
            <tr v-if="session.can('payments:match') && (attempt.status === 'DONE' || attempt.status === 'PARTIAL_CANCELED')">
              <td colspan="6">
                <input
                  v-model="cancelReason[attempt.id]"
                  type="text"
                  maxlength="200"
                  placeholder="결제 취소 사유"
                  :aria-label="`${attempt.orderId} 결제 취소 사유`"
                />
                <input
                  v-model.number="cancelAmount[attempt.id]"
                  type="number"
                  min="1"
                  :max="attempt.amount - attempt.canceledAmount"
                  placeholder="비우면 전액"
                  :aria-label="`${attempt.orderId} 취소 금액`"
                  @input="delete cancelKeys[attempt.id]"
                />
                <button type="button" :disabled="busy || !(cancelReason[attempt.id] ?? '').trim()" @click="cancelPayment(attempt)">
                  결제 취소
                </button>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </section>

    <section>
      <h2>수금 내역</h2>
      <table>
        <thead>
          <tr><th>시각</th><th>입금</th><th>금액</th><th>구분</th></tr>
        </thead>
        <tbody>
          <tr v-for="application in invoice.applications" :key="application.id">
            <td>{{ new Date(application.createdAt).toLocaleString('ko-KR') }}</td>
            <td>{{ application.receiptNo }}</td>
            <td>{{ application.amount.toLocaleString() }}</td>
            <td>{{ APPLICATION_REASON_LABELS[application.reason] }}</td>
          </tr>
          <tr v-if="invoice.applications.length === 0"><td colspan="4">아직 받은 돈이 없어요.</td></tr>
        </tbody>
      </table>
    </section>

    <section v-if="invoice.creditNotes.length">
      <h2>대변전표</h2>
      <table>
        <thead>
          <tr><th>번호</th><th>일자</th><th>구분</th><th>공급가액</th><th>세액</th><th>합계</th><th>사유</th></tr>
        </thead>
        <tbody>
          <tr v-for="note in invoice.creditNotes" :key="note.id">
            <td>{{ note.creditNo }}</td>
            <td>{{ note.creditDate }}</td>
            <td>{{ note.kind === 'VOID' ? '청구 취소' : '반품' }}</td>
            <td>{{ note.subtotal.toLocaleString() }}</td>
            <td>{{ note.tax.toLocaleString() }}</td>
            <td>{{ note.total.toLocaleString() }}</td>
            <td>{{ note.reason }}</td>
          </tr>
        </tbody>
      </table>
    </section>

    <section v-if="entries.length">
      <h2>전표</h2>
      <table>
        <thead>
          <tr><th>전표</th><th>일자</th><th>적요</th><th>계정</th><th>차변</th><th>대변</th></tr>
        </thead>
        <tbody>
          <template v-for="entry in entries" :key="entry.id">
            <tr v-for="line in entry.lines" :key="`${entry.id}-${line.lineNo}`">
              <td>{{ line.lineNo === 1 ? entry.id : '' }}</td>
              <td>{{ line.lineNo === 1 ? entry.entryDate : '' }}</td>
              <td>{{ line.lineNo === 1 ? entry.description : '' }}</td>
              <td>{{ line.accountCode }} {{ line.accountName }}</td>
              <td>{{ line.debit ? line.debit.toLocaleString() : '' }}</td>
              <td>{{ line.credit ? line.credit.toLocaleString() : '' }}</td>
            </tr>
          </template>
        </tbody>
      </table>
    </section>
  </template>
</template>
