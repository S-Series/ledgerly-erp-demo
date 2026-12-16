<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  APPLICATION_REASON_LABELS,
  RECEIPT_STATUS_LABELS,
  type BankEvent,
  type InvoiceSummary,
  type MockBankMode,
  type MockBankSent,
  type MockBankStatus,
  type Page,
  type Receipt,
} from '@/api/client'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const canMatch = computed(() => session.can('payments:match'))
const canSeeEvents = computed(() => session.can('ledger:read'))

const onlyUnapplied = ref(true)
const receipts = ref<Receipt[]>([])
const next = ref<string | null>(null)
const openInvoices = ref<InvoiceSummary[]>([])
const events = ref<BankEvent[]>([])
const error = ref('')
const notice = ref('')
const busy = ref(false)

/** Per receipt id: the invoice chosen, the amount, and the reason for a reversal. */
const target = reactive<Record<string, string>>({})
const amount = reactive<Record<string, number>>({})
const reversal = reactive<Record<string, string>>({})
/** One key per attempt at applying a receipt, kept until the server gives a clear answer. */
const keys: Record<string, string> = {}

const mock = ref<MockBankStatus>({ enabled: false, accounts: [] })
const deposit = reactive({ accountNo: '', amount: 0, memo: '', payerName: '', mode: 'NORMAL' as MockBankMode, delaySeconds: 5 })
const sent = ref<MockBankSent | null>(null)
const MODE_LABELS: Record<MockBankMode, string> = {
  NORMAL: '정상 (1번)',
  DUPLICATE: '중복 (같은 통지 2번)',
  DELAYED: '지연 (몇 초 뒤 도착)',
  WRONG_AMOUNT: '금액 변조 (같은 번호, 다른 금액)',
}

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

/** Invoices this receipt may pay: open ones, of its customer once it has one. */
function candidates(receipt: Receipt): InvoiceSummary[] {
  return openInvoices.value.filter((invoice) => !receipt.customerId || invoice.customerId === receipt.customerId)
}

function suggest(receipt: Receipt) {
  const invoice = openInvoices.value.find((candidate) => candidate.id === target[receipt.id])
  amount[receipt.id] = invoice ? Math.min(receipt.unappliedAmount, invoice.openAmount) : 0
  delete keys[receipt.id]
}

async function load(more: boolean) {
  const query = new URLSearchParams({ limit: '50' })
  if (onlyUnapplied.value) {
    query.set('unapplied', 'true')
  }
  if (more && next.value) {
    query.set('after', next.value)
  }
  const [page, invoices, eventPage, mockStatus] = await Promise.all([
    api<Page<Receipt>>('GET', `/api/receipts?${query}`),
    api<Page<InvoiceSummary>>('GET', '/api/invoices?open=true&limit=200'),
    canSeeEvents.value ? api<Page<BankEvent>>('GET', '/api/bank/events?limit=20') : Promise.resolve({ items: [], nextCursor: null }),
    api<MockBankStatus>('GET', '/api/mock-bank'),
  ])
  receipts.value = more ? [...receipts.value, ...page.items] : page.items
  next.value = page.nextCursor
  openInvoices.value = invoices.items
  events.value = eventPage.items
  mock.value = mockStatus
  if (!deposit.accountNo && mockStatus.accounts.length) {
    deposit.accountNo = mockStatus.accounts[0]!.accountNo
  }
}

/** Runs one action, then shows the lists as they are now, whether the action worked or not. */
async function run(done: string, action: () => Promise<unknown>) {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await action()
    notice.value = done
  } catch (e) {
    error.value = message(e)
  }
  try {
    await load(false)
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

function apply(receipt: Receipt) {
  keys[receipt.id] ??= crypto.randomUUID()
  return run('입금을 청구에 적용했어요.', async () => {
    await api<Receipt>(
      'POST',
      `/api/receipts/${receipt.id}/applications`,
      { invoiceId: target[receipt.id], amount: amount[receipt.id] },
      { 'Idempotency-Key': keys[receipt.id]! },
    )
    delete keys[receipt.id]
    delete target[receipt.id]
  })
}

function reverse(receipt: Receipt) {
  return run('입금을 취소했어요. 반대 전표가 생기고 청구는 다시 미수가 돼요.', async () => {
    await api<Receipt>('POST', `/api/receipts/${receipt.id}/reverse`, { reason: reversal[receipt.id] })
    delete reversal[receipt.id]
  })
}

function send() {
  sent.value = null
  return run('모의 은행이 입금 통지를 보냈어요. 처리 결과는 몇 초 안에 아래 목록에 나타나요.', async () => {
    sent.value = await api<MockBankSent>('POST', '/api/mock-bank/deposits', {
      accountNo: deposit.accountNo,
      amount: deposit.amount,
      memo: deposit.memo,
      payerName: deposit.payerName,
      mode: deposit.mode,
      delaySeconds: deposit.delaySeconds,
    })
  })
}

function refresh() {
  return run('', () => Promise.resolve())
}

async function more() {
  try {
    await load(true)
  } catch (e) {
    error.value = message(e)
  }
}

watch(onlyUnapplied, refresh)
onMounted(refresh)
</script>

<template>
  <p v-if="error" class="error">{{ error }}</p>
  <p v-if="notice">{{ notice }}</p>

  <section v-if="mock.enabled && canMatch">
    <h2>모의 은행</h2>
    <p>
      실제 은행 대신 입금 통지를 보내는 개발용 장치예요. 서명한 통지를 웹훅으로 보내고, 일부러 두 번 보내거나 늦게 보내거나 금액을
      바꿔 보낼 수 있어요. 적요에 청구번호를 적으면 자동으로 매칭돼요.
    </p>
    <label>
      입금 계좌
      <select v-model="deposit.accountNo">
        <option v-for="account in mock.accounts" :key="account.accountNo" :value="account.accountNo">
          {{ account.bankName }} {{ account.accountNo }}
        </option>
        <option value="000-000-000000">000-000-000000 (주인 없는 계좌)</option>
      </select>
    </label>
    <label>금액 <input v-model.number="deposit.amount" type="number" min="1" /></label>
    <label>적요 <input v-model="deposit.memo" type="text" maxlength="200" placeholder="예: NURI-IV-2026-000001" /></label>
    <label>입금자 <input v-model="deposit.payerName" type="text" maxlength="100" /></label>
    <label>
      보내는 방식
      <select v-model="deposit.mode">
        <option v-for="(label, mode) in MODE_LABELS" :key="mode" :value="mode">{{ label }}</option>
      </select>
    </label>
    <label v-if="deposit.mode === 'DELAYED'">
      지연(초) <input v-model.number="deposit.delaySeconds" type="number" min="1" max="120" />
    </label>
    <button type="button" :disabled="busy || !deposit.accountNo || deposit.amount < 1" @click="send">입금 통지 보내기</button>
    <p v-if="sent">
      통지 번호 {{ sent.eventId }}
      <span v-if="sent.scheduledInSeconds"> · {{ sent.scheduledInSeconds }}초 뒤에 보내요.</span>
      <span v-for="(delivery, index) in sent.deliveries" :key="index">
        · {{ index + 1 }}번째 응답 {{ delivery.httpStatus }} {{ delivery.body }}
      </span>
    </p>
  </section>

  <section>
    <h2>입금</h2>
    <label><input v-model="onlyUnapplied" type="checkbox" /> 적용할 돈이 남은 입금만 보기 (미매칭 대기열)</label>
    <button type="button" :disabled="busy" @click="refresh">새로 고침</button>
    <table>
      <thead>
        <tr>
          <th>입금번호</th><th>입금일</th><th>상태</th><th>거래처</th><th>입금자 / 적요</th><th>금액</th><th>적용</th><th>미적용</th>
        </tr>
      </thead>
      <tbody>
        <template v-for="receipt in receipts" :key="receipt.id">
          <tr>
            <td>{{ receipt.receiptNo }}</td>
            <td>{{ receipt.receiptDate }}</td>
            <td>{{ RECEIPT_STATUS_LABELS[receipt.status] }}</td>
            <td>{{ receipt.customerCode }} {{ receipt.customerName }}</td>
            <td>{{ receipt.source === 'BANK' ? receipt.payerName : `[${receipt.source}]` }} {{ receipt.memo }}</td>
            <td>{{ receipt.amount.toLocaleString() }}</td>
            <td>{{ receipt.appliedAmount.toLocaleString() }}</td>
            <td>{{ receipt.unappliedAmount.toLocaleString() }}</td>
          </tr>
          <tr v-if="receipt.applications.length">
            <td colspan="8">
              <span v-for="application in receipt.applications" :key="application.id">
                <RouterLink :to="`/invoices/${application.invoiceId}`">{{ application.invoiceNo }}</RouterLink>
                {{ application.amount.toLocaleString() }} ({{ APPLICATION_REASON_LABELS[application.reason] }})
              </span>
            </td>
          </tr>
          <tr v-if="canMatch && receipt.status !== 'REVERSED'">
            <td colspan="8">
              <template v-if="receipt.unappliedAmount > 0">
                <select v-model="target[receipt.id]" :aria-label="`${receipt.receiptNo} 적용할 청구`" @change="suggest(receipt)">
                  <option :value="undefined" disabled>적용할 청구 선택</option>
                  <option v-for="invoice in candidates(receipt)" :key="invoice.id" :value="invoice.id">
                    {{ invoice.invoiceNo }} · {{ invoice.customerName }} · 잔액 {{ invoice.openAmount.toLocaleString() }}
                  </option>
                </select>
                <input
                  v-model.number="amount[receipt.id]"
                  type="number"
                  min="1"
                  :max="receipt.unappliedAmount"
                  :aria-label="`${receipt.receiptNo} 적용 금액`"
                  @input="delete keys[receipt.id]"
                />
                <button type="button" :disabled="busy || !target[receipt.id] || !((amount[receipt.id] ?? 0) > 0)" @click="apply(receipt)">
                  청구에 적용
                </button>
              </template>
              <template v-if="receipt.source === 'BANK'">
                <input
                  v-model="reversal[receipt.id]"
                  type="text"
                  maxlength="200"
                  placeholder="입금 취소 사유 (예: 부도)"
                  :aria-label="`${receipt.receiptNo} 입금 취소 사유`"
                />
                <button type="button" :disabled="busy || !(reversal[receipt.id] ?? '').trim()" @click="reverse(receipt)">입금 취소</button>
              </template>
              <template v-else>PG 결제로 들어온 입금은 청구 화면의 결제 취소로만 되돌려요.</template>
            </td>
          </tr>
          <tr v-if="receipt.status === 'REVERSED'">
            <td colspan="8">취소 사유: {{ receipt.reversalReason }}</td>
          </tr>
        </template>
        <tr v-if="receipts.length === 0"><td colspan="8">입금이 없어요.</td></tr>
      </tbody>
    </table>
    <button v-if="next" type="button" :disabled="busy" @click="more">더 보기</button>
  </section>

  <section v-if="canSeeEvents">
    <h2>은행 통지 수신함 (최근 20건)</h2>
    <table>
      <thead>
        <tr><th>받은 시각</th><th>통지 번호</th><th>상태</th><th>시도</th><th>입금번호</th><th>비고</th></tr>
      </thead>
      <tbody>
        <tr v-for="event in events" :key="event.id">
          <td>{{ new Date(event.receivedAt).toLocaleString('ko-KR') }}</td>
          <td>{{ event.eventId }}</td>
          <td>{{ event.status }}</td>
          <td>{{ event.attempts }}</td>
          <td>{{ event.receiptNo }}</td>
          <td>{{ event.conflicting ? '같은 번호로 다른 내용이 왔어요. ' : '' }}{{ event.lastError }}</td>
        </tr>
        <tr v-if="events.length === 0"><td colspan="6">받은 통지가 없어요.</td></tr>
      </tbody>
    </table>
  </section>
</template>
