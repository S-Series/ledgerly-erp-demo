<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { api, PAYMENT_ATTEMPT_STATUS_LABELS, type PaymentAttempt } from '@/api/client'

/** Where Toss sends the browser back: `success` carries paymentKey, orderId and amount; `fail` carries code and message. */
const props = defineProps<{ outcome: 'success' | 'fail' }>()
const route = useRoute()

const attempt = ref<PaymentAttempt | null>(null)
const error = ref('')
const working = ref(false)

function param(name: string): string {
  const value = route.query[name]
  return typeof value === 'string' ? value : ''
}

/**
 * Asks our server to confirm the payment. The amount in the URL is only passed along: the server
 * compares it with the amount it stored for this order and refuses if they differ. Sending this
 * again (a reload, a second click) is safe; the payment is confirmed and booked once.
 */
async function confirm() {
  working.value = true
  error.value = ''
  try {
    attempt.value = await api<PaymentAttempt>('POST', '/api/payments/confirm', {
      paymentKey: param('paymentKey'),
      orderId: param('orderId'),
      amount: Number(param('amount')),
    })
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    working.value = false
  }
}

onMounted(() => {
  if (props.outcome === 'success') {
    void confirm()
  }
})
</script>

<template>
  <section v-if="outcome === 'success'">
    <h2>토스 결제 승인</h2>
    <p v-if="working">결제를 승인하고 있어요.</p>
    <template v-if="attempt">
      <p>
        {{ PAYMENT_ATTEMPT_STATUS_LABELS[attempt.status] }} · {{ attempt.amount.toLocaleString() }} {{ attempt.currency }} ·
        입금 {{ attempt.receiptNo }}
      </p>
      <p><RouterLink :to="`/invoices/${attempt.invoiceId}`">청구 {{ attempt.invoiceNo }}(으)로 돌아가기</RouterLink></p>
    </template>
    <template v-if="error">
      <p class="error">{{ error }}</p>
      <p>토스에서 결제가 끝났다면 다시 확인해도 한 번만 처리돼요.</p>
      <button type="button" :disabled="working" @click="confirm">다시 확인</button>
      <p><RouterLink to="/invoices">청구 목록</RouterLink></p>
    </template>
  </section>
  <section v-else>
    <h2>토스 결제 실패</h2>
    <p class="error">{{ param('message') || '결제가 완료되지 않았어요.' }}</p>
    <p>코드 {{ param('code') }} · 주문번호 {{ param('orderId') }}</p>
    <p>승인된 금액은 없어요. 청구 화면에서 다시 시도할 수 있어요.</p>
    <p><RouterLink to="/invoices">청구 목록</RouterLink></p>
  </section>
</template>