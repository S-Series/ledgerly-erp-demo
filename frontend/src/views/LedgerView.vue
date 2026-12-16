<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type JournalEntry, type Page, type Period, type Reconciliation, type TrialBalance } from '@/api/client'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const canClose = computed(() => session.can('ledger:close'))

const today = new Date()
const year = ref(today.getFullYear())
const month = ref(today.getMonth() + 1)
const trialBalance = ref<TrialBalance | null>(null)
const periods = ref<Period[]>([])
const reconciliation = ref<Reconciliation | null>(null)
const entries = ref<JournalEntry[]>([])
const next = ref<string | null>(null)
const reason = ref('')
const error = ref('')
const notice = ref('')
const busy = ref(false)

const CHECK_LABELS: Record<string, string> = {
  '1200': '외상매출금 잔액 = 청구 잔액 합계',
  '2200': '선수금 잔액 = 미적용 입금 합계',
  '1100': '보통예금 잔액 = 취소되지 않은 입금 합계',
}
const SOURCE_LABELS: Record<JournalEntry['sourceType'], string> = { INVOICE: '청구', CREDIT_NOTE: '대변전표', RECEIPT: '입금' }

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

async function loadEntries(more: boolean) {
  const query = new URLSearchParams({ limit: '30' })
  if (more && next.value) {
    query.set('after', next.value)
  }
  const page = await api<Page<JournalEntry>>('GET', `/api/ledger/entries?${query}`)
  entries.value = more ? [...entries.value, ...page.items] : page.items
  next.value = page.nextCursor
}

async function load() {
  const [balance, periodList, checks] = await Promise.all([
    api<TrialBalance>('GET', `/api/ledger/trial-balance?year=${year.value}&month=${month.value}`),
    api<Period[]>('GET', '/api/ledger/periods'),
    api<Reconciliation>('GET', '/api/ledger/reconciliation'),
    loadEntries(false),
  ])
  trialBalance.value = balance
  periods.value = periodList
  reconciliation.value = checks
}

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
    await load()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

function show() {
  return run('', () => Promise.resolve())
}

function close() {
  return run(`${year.value}년 ${month.value}월을 마감했어요. 이제 그 달 날짜로는 전표를 올릴 수 없어요.`, async () => {
    await api<Period>('POST', `/api/ledger/periods/${year.value}/${month.value}/close`, { reason: reason.value })
    reason.value = ''
  })
}

async function more() {
  try {
    await loadEntries(true)
  } catch (e) {
    error.value = message(e)
  }
}

onMounted(show)
</script>

<template>
  <p v-if="error" class="error">{{ error }}</p>
  <p v-if="notice">{{ notice }}</p>

  <section>
    <h2>시산표</h2>
    <label>연도 <input v-model.number="year" type="number" min="2000" max="2100" /></label>
    <label>월 <input v-model.number="month" type="number" min="1" max="12" /></label>
    <button type="button" :disabled="busy" @click="show">조회</button>
    <template v-if="trialBalance">
      <p>
        {{ trialBalance.closed ? '마감된 달이에요.' : '열려 있는 달이에요.' }}
        {{ trialBalance.balanced ? '차변과 대변이 맞아요.' : '차변과 대변이 맞지 않아요!' }}
      </p>
      <table>
        <thead>
          <tr><th>계정</th><th>기초 잔액</th><th>당월 차변</th><th>당월 대변</th><th>기말 잔액</th></tr>
        </thead>
        <tbody>
          <tr v-for="account in trialBalance.accounts" :key="account.code">
            <td>{{ account.code }} {{ account.name }}</td>
            <td>{{ account.opening.toLocaleString() }}</td>
            <td>{{ account.periodDebit.toLocaleString() }}</td>
            <td>{{ account.periodCredit.toLocaleString() }}</td>
            <td>{{ account.closing.toLocaleString() }}</td>
          </tr>
          <tr>
            <td>합계</td>
            <td></td>
            <td>{{ trialBalance.periodDebit.toLocaleString() }}</td>
            <td>{{ trialBalance.periodCredit.toLocaleString() }}</td>
            <td>차변 잔액 {{ trialBalance.closingDebit.toLocaleString() }} / 대변 잔액 {{ trialBalance.closingCredit.toLocaleString() }}</td>
          </tr>
        </tbody>
      </table>
      <p>잔액은 차변 − 대변이에요. 부채와 수익 계정은 음수로 보여요.</p>
    </template>
  </section>

  <section>
    <h2>월 마감</h2>
    <p v-if="canClose && trialBalance && !trialBalance.closed">
      <input v-model="reason" type="text" maxlength="200" placeholder="마감 사유" aria-label="마감 사유" />
      <button type="button" :disabled="busy || !reason.trim()" @click="close">{{ year }}년 {{ month }}월 마감</button>
      마감은 되돌릴 수 없어요. 마감한 달의 문서를 고칠 일이 생기면 열려 있는 달 날짜로 정정 전표가 올라가요.
    </p>
    <table>
      <thead>
        <tr><th>기간</th><th>상태</th><th>마감한 사람</th><th>마감 시각</th><th>사유</th></tr>
      </thead>
      <tbody>
        <tr v-for="period in periods" :key="`${period.year}-${period.month}`">
          <td>{{ period.year }}-{{ String(period.month).padStart(2, '0') }}</td>
          <td>{{ period.status === 'CLOSED' ? '마감' : '열림' }}</td>
          <td>{{ period.closedByName }}</td>
          <td>{{ period.closedAt ? new Date(period.closedAt).toLocaleString('ko-KR') : '' }}</td>
          <td>{{ period.reason }}</td>
        </tr>
        <tr v-if="periods.length === 0"><td colspan="5">마감한 달이 없어요. 기록이 없는 달은 열려 있어요.</td></tr>
      </tbody>
    </table>
  </section>

  <section v-if="reconciliation">
    <h2>대사</h2>
    <p>{{ reconciliation.balanced ? '원장과 문서가 모두 일치해요.' : '원장과 문서 사이에 차이가 있어요!' }}</p>
    <table>
      <thead>
        <tr><th>검사</th><th>원장</th><th>문서</th><th>차이</th></tr>
      </thead>
      <tbody>
        <tr v-for="check in reconciliation.checks" :key="check.account">
          <td>{{ CHECK_LABELS[check.account] ?? check.name }}</td>
          <td>{{ check.ledger.toLocaleString() }}</td>
          <td>{{ check.documents.toLocaleString() }}</td>
          <td>{{ check.difference.toLocaleString() }}</td>
        </tr>
      </tbody>
    </table>
    <template v-if="reconciliation.bankEvents.length">
      <h3>사람이 봐야 하는 은행 통지</h3>
      <table>
        <thead>
          <tr><th>통지 번호</th><th>상태</th><th>시도</th><th>비고</th></tr>
        </thead>
        <tbody>
          <tr v-for="event in reconciliation.bankEvents" :key="event.id">
            <td>{{ event.eventId }}</td>
            <td>{{ event.status }}</td>
            <td>{{ event.attempts }}</td>
            <td>{{ event.conflicting ? '같은 번호로 다른 내용이 왔어요. ' : '' }}{{ event.lastError }}</td>
          </tr>
        </tbody>
      </table>
    </template>
  </section>

  <section>
    <h2>전표</h2>
    <table>
      <thead>
        <tr><th>전표</th><th>일자</th><th>근거 문서</th><th>적요</th><th>계정</th><th>차변</th><th>대변</th><th>올린 사람</th></tr>
      </thead>
      <tbody>
        <template v-for="entry in entries" :key="entry.id">
          <tr v-for="line in entry.lines" :key="`${entry.id}-${line.lineNo}`">
            <td>{{ line.lineNo === 1 ? entry.id : '' }}</td>
            <td>{{ line.lineNo === 1 ? entry.entryDate : '' }}</td>
            <td>{{ line.lineNo === 1 ? `${SOURCE_LABELS[entry.sourceType]} ${entry.sourceId}` : '' }}</td>
            <td>
              {{ line.lineNo === 1 ? entry.description : '' }}
              <span v-if="line.lineNo === 1 && entry.reversesEntryId"> (전표 {{ entry.reversesEntryId }}의 반대 전표)</span>
              <span v-if="line.lineNo === 1 && entry.reversedByEntryId"> (전표 {{ entry.reversedByEntryId }}로 취소됨)</span>
            </td>
            <td>{{ line.accountCode }} {{ line.accountName }}</td>
            <td>{{ line.debit ? line.debit.toLocaleString() : '' }}</td>
            <td>{{ line.credit ? line.credit.toLocaleString() : '' }}</td>
            <td>{{ line.lineNo === 1 ? entry.createdByName : '' }}</td>
          </tr>
        </template>
        <tr v-if="entries.length === 0"><td colspan="8">전표가 없어요.</td></tr>
      </tbody>
    </table>
    <button v-if="next" type="button" :disabled="busy" @click="more">더 보기</button>
  </section>
</template>
