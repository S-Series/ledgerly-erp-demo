<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, type DemoOutcome, type DemoStatus } from '@/api/client'

const scenarios = [
  {
    id: 'bank-deposit',
    title: '모의 은행 입금',
    text: '만기가 가장 이른 미수 청구의 잔액만큼 모의 은행이 입금을 통지해요. 웹훅이 저장하고 워커가 입금으로 올려 청구에 적용해요.',
    needsBank: true,
  },
  {
    id: 'duplicate-webhook',
    title: '같은 통지 두 번',
    text: '같은 입금 통지를 바이트까지 똑같이 두 번 보내요. 통지는 한 번만 저장되고 입금도 한 건만 생겨요.',
    needsBank: true,
  },
  {
    id: 'concurrent-approval',
    title: '동시 승인 5건',
    text: '승인 한도를 넘는 수주를 영업 담당자 이름으로 만들고, 같은 순간에 승인 요청 5건을 보내요. 한 건만 승인되고 재고 예약도 한 번만 일어나요.',
    needsBank: false,
  },
]

const status = ref<DemoStatus | null>(null)
const outcome = ref<DemoOutcome | null>(null)
const running = ref('')
const error = ref('')

async function run(id: string) {
  error.value = ''
  outcome.value = null
  running.value = id
  try {
    outcome.value = await api<DemoOutcome>('POST', `/api/demo/scenarios/${id}`)
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    running.value = ''
  }
}

onMounted(async () => {
  try {
    status.value = await api<DemoStatus>('GET', '/api/demo')
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
})
</script>

<template>
  <section>
    <h2>데모 시나리오</h2>
    <p v-if="error" class="error">{{ error }}</p>
    <p v-if="status && !status.enabled">이 서버에서는 데모 시나리오가 꺼져 있어요.</p>
    <p v-else-if="status && !status.demoTenant">이 회사는 데모 테넌트가 아니라서 시나리오를 실행할 수 없어요.</p>
    <template v-if="status && status.enabled && status.demoTenant">
      <p>실제 서비스, 웹훅, 워커를 그대로 거쳐요. 실행하면 이 회사의 문서와 전표가 실제로 생겨요.</p>
      <p v-if="!status.mockBank">서버에서 모의 은행이 꺼져 있어서 입금 시나리오는 실행할 수 없어요.</p>
      <table>
        <tbody>
          <tr v-for="s in scenarios" :key="s.id">
            <th>{{ s.title }}</th>
            <td>{{ s.text }}</td>
            <td>
              <button type="button" :disabled="running !== '' || (s.needsBank && !status.mockBank)" @click="run(s.id)">
                {{ running === s.id ? '실행 중' : '실행' }}
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </template>
  </section>

  <section v-if="outcome">
    <h2>결과: {{ outcome.scenario }}</h2>
    <ol>
      <li v-for="(line, index) in outcome.log" :key="index">{{ line }}</li>
    </ol>
    <p>
      <RouterLink v-if="outcome.facts.invoiceId" :to="`/invoices/${outcome.facts.invoiceId}`">
        청구 {{ outcome.facts.invoiceNo }} 보기
      </RouterLink>
      <RouterLink v-if="outcome.facts.orderId" :to="`/orders/${outcome.facts.orderId}`">
        수주 {{ outcome.facts.orderNo }} 보기
      </RouterLink>
    </p>
  </section>
</template>