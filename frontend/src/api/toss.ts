/**
 * The Toss Payments browser SDK (v2), loaded from Toss when a payment is started and not before.
 * Only what this app calls is typed here; see https://docs.tosspayments.com/sdk/v2/js.
 */
const SDK_URL = 'https://js.tosspayments.com/v2/standard'

interface TossPaymentRequest {
  method: 'CARD'
  amount: { currency: string; value: number }
  orderId: string
  orderName: string
  successUrl: string
  failUrl: string
}

interface TossPaymentsInstance {
  payment(options: { customerKey: string }): { requestPayment(request: TossPaymentRequest): Promise<void> }
}

declare global {
  interface Window {
    TossPayments?: (clientKey: string) => TossPaymentsInstance
  }
}

let loading: Promise<void> | null = null

function loadSdk(): Promise<void> {
  if (window.TossPayments) {
    return Promise.resolve()
  }
  loading ??= new Promise<void>((resolve, reject) => {
    const script = document.createElement('script')
    script.src = SDK_URL
    script.onload = () => resolve()
    script.onerror = () => {
      loading = null
      script.remove()
      reject(new Error('토스페이먼츠 SDK를 불러오지 못했어요.'))
    }
    document.head.appendChild(script)
  })
  return loading
}

/**
 * Opens the Toss payment window for a card payment. On success Toss sends the browser to
 * `successUrl` with paymentKey, orderId and amount; on failure to `failUrl` with code and message.
 * The promise rejects if the window is closed or the request is refused before a redirect.
 */
export async function requestCardPayment(options: {
  clientKey: string
  customerKey: string
  orderId: string
  orderName: string
  amount: number
  currency: string
}): Promise<void> {
  await loadSdk()
  const payment = window.TossPayments!(options.clientKey).payment({ customerKey: options.customerKey })
  await payment.requestPayment({
    method: 'CARD',
    amount: { currency: options.currency, value: options.amount },
    orderId: options.orderId,
    orderName: options.orderName,
    successUrl: `${window.location.origin}/payments/toss/success`,
    failUrl: `${window.location.origin}/payments/toss/fail`,
  })
}