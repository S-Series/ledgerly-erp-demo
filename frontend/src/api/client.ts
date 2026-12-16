export interface ApiErrorBody {
  code: string
  message: string
  requestId?: string
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly requestId?: string,
  ) {
    super(message)
  }
}

/** All calls go to the same origin; the session cookie is HttpOnly and never read here. */
export async function api<T>(
  method: string,
  path: string,
  body?: unknown,
  headers: Record<string, string> = {},
): Promise<T> {
  const response = await fetch(path, {
    method,
    credentials: 'same-origin',
    headers: body === undefined ? headers : { 'Content-Type': 'application/json', ...headers },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (response.status === 204) {
    return undefined as T
  }
  const payload: unknown = await response.json().catch(() => null)
  if (!response.ok) {
    const error = payload as ApiErrorBody | null
    throw new ApiError(
      response.status,
      error?.code ?? 'UNKNOWN',
      error?.message ?? `Request failed (${response.status})`,
      error?.requestId,
    )
  }
  return payload as T
}

export type Role = 'ADMIN' | 'SALES' | 'WAREHOUSE' | 'ACCOUNTING'

export interface Me {
  userId: string
  tenantId: string
  email: string
  displayName: string
  role: Role
  permissions: string[]
}

export interface Tenant {
  id: string
  slug: string
  name: string
  plan: string
  currency: string
  taxRateBps: number
  orderApprovalLimit: number
  documentPrefix: string
  version: number
}

export interface Member {
  userId: string
  email: string
  displayName: string
  role: Role
}

export interface AuditEntry {
  id: number
  actorUserId: string
  action: string
  targetType: string
  targetId: string
  beforeState: string | null
  afterState: string | null
  requestId: string | null
  createdAt: string
}

/** One page of a keyset-paginated list; `nextCursor` is null on the last page. */
export interface Page<T> {
  items: T[]
  nextCursor: string | null
}

export type Status = 'ACTIVE' | 'INACTIVE'

export interface Customer {
  id: string
  code: string
  name: string
  creditLimit: number
  status: Status
  version: number
}

export interface Item {
  id: string
  sku: string
  name: string
  unit: string
  unitPrice: number
  status: Status
  version: number
}

export interface Warehouse {
  id: string
  code: string
  name: string
  version: number
}

export interface Balance {
  itemId: string
  sku: string
  itemName: string
  unit: string
  warehouseId: string
  warehouseCode: string
  onHand: number
  reserved: number
  available: number
  updatedAt: string
}

export interface Movement {
  id: number
  itemId: string
  sku: string
  warehouseId: string
  warehouseCode: string
  type: 'RECEIPT' | 'ADJUSTMENT' | 'RESERVE' | 'RELEASE' | 'SHIPMENT' | 'RETURN'
  quantity: number
  onHandAfter: number
  reservedAfter: number
  reason: string | null
  createdAt: string
}

export type OrderStatus =
  | 'DRAFT'
  | 'PENDING_APPROVAL'
  | 'CONFIRMED'
  | 'PARTIALLY_SHIPPED'
  | 'SHIPPED'
  | 'CLOSED'
  | 'CANCELLED'

export const ORDER_STATUS_LABELS: Record<OrderStatus, string> = {
  DRAFT: '작성 중',
  PENDING_APPROVAL: '승인 대기',
  CONFIRMED: '확정',
  PARTIALLY_SHIPPED: '부분 출고',
  SHIPPED: '출고 완료',
  CLOSED: '마감',
  CANCELLED: '취소',
}

export interface OrderSummary {
  id: string
  orderNo: string
  status: OrderStatus
  customerCode: string
  customerName: string
  warehouseCode: string
  total: number
  currency: string
  createdAt: string
}

export interface OrderLine {
  id: string
  lineNo: number
  itemId: string
  sku: string
  itemName: string
  unit: string
  unitPrice: number
  quantity: number
  lineTotal: number
  reservedQty: number
  shippedQty: number
  returnedQty: number
  backorderedQty: number
}

/** Amounts are in minor currency units and are always the server's figures. */
export interface Order {
  id: string
  orderNo: string
  status: OrderStatus
  customerId: string
  customerCode: string
  customerName: string
  warehouseId: string
  warehouseCode: string
  currency: string
  taxRateBps: number
  subtotal: number
  tax: number
  total: number
  note: string | null
  approvalReasons: string[]
  createdBy: string
  submittedBy: string | null
  approvedBy: string | null
  rejectionReason: string | null
  closeReason: string | null
  version: number
  lines: OrderLine[]
}

export interface ShipmentLine {
  id: string
  orderLineId: string
  sku: string
  itemName: string
  unit: string
  quantity: number
  returnedQty: number
}

export interface Shipment {
  id: string
  shipmentNo: string
  createdAt: string
  lines: ShipmentLine[]
}

export interface TimelineEntry {
  at: string
  action: string
  actorName: string | null
  fromStatus: OrderStatus | null
  toStatus: OrderStatus | null
  reason: string | null
  requestId: string | null
  detail: string | null
  document: { type: 'SHIPMENT' | 'RETURN'; number: string; lines: { sku: string; itemName: string; quantity: number }[] } | null
}
export type InvoiceStatus = 'OPEN' | 'PARTIALLY_PAID' | 'PAID' | 'VOID'

export const INVOICE_STATUS_LABELS: Record<InvoiceStatus, string> = {
  OPEN: '미수',
  PARTIALLY_PAID: '부분 수금',
  PAID: '수금 완료',
  VOID: '취소(전액 대변)',
}

export interface InvoiceSummary {
  id: string
  invoiceNo: string
  orderId: string
  orderNo: string
  customerId: string
  customerCode: string
  customerName: string
  invoiceDate: string
  currency: string
  total: number
  paidAmount: number
  creditedAmount: number
  openAmount: number
  status: InvoiceStatus
  createdAt: string
}

/** One movement of money between a receipt and an invoice; a negative amount takes an earlier one back. */
export interface Application {
  id: string
  receiptId: string
  receiptNo: string
  invoiceId: string
  invoiceNo: string
  amount: number
  reason: 'AUTO_MATCH' | 'MANUAL' | 'INVOICE_CREDITED' | 'RECEIPT_REVERSED'
  createdAt: string
}

export const APPLICATION_REASON_LABELS: Record<Application['reason'], string> = {
  AUTO_MATCH: '자동 매칭',
  MANUAL: '수동 매칭',
  INVOICE_CREDITED: '청구 감액으로 되돌림',
  RECEIPT_REVERSED: '입금 취소로 되돌림',
}

export interface CreditNote {
  id: string
  creditNo: string
  kind: 'RETURN' | 'VOID'
  reason: string
  creditDate: string
  subtotal: number
  tax: number
  total: number
  returnNo: string | null
}

export interface Invoice extends InvoiceSummary {
  subtotal: number
  tax: number
  lines: {
    id: string
    sku: string
    itemName: string
    unit: string
    quantity: number
    unitPrice: number
    lineTotal: number
    creditedQty: number
  }[]
  creditNotes: CreditNote[]
  applications: Application[]
}

export type ReceiptStatus = 'UNMATCHED' | 'PARTIALLY_APPLIED' | 'APPLIED' | 'REVERSED'

export const RECEIPT_STATUS_LABELS: Record<ReceiptStatus, string> = {
  UNMATCHED: '미매칭',
  PARTIALLY_APPLIED: '일부 적용',
  APPLIED: '적용 완료',
  REVERSED: '입금 취소',
}

export interface Receipt {
  id: string
  receiptNo: string
  customerId: string | null
  customerCode: string | null
  customerName: string | null
  receiptDate: string
  valueDate: string
  amount: number
  appliedAmount: number
  unappliedAmount: number
  status: ReceiptStatus
  payerName: string | null
  memo: string | null
  /** BANK for a deposit, or the name of the payment gateway (TOSS). */
  source: string
  bankAccountNo: string | null
  paymentAttemptId: string | null
  reversalReason: string | null
  applications: Application[]
}

export type PaymentAttemptStatus =
  | 'READY'
  | 'CONFIRMING'
  | 'DONE'
  | 'PARTIAL_CANCELED'
  | 'CANCELED'
  | 'FAILED'
  | 'EXPIRED'
  | 'REVIEW'

export const PAYMENT_ATTEMPT_STATUS_LABELS: Record<PaymentAttemptStatus, string> = {
  READY: '결제 대기',
  CONFIRMING: '승인 확인 중',
  DONE: '결제 완료',
  PARTIAL_CANCELED: '부분 취소',
  CANCELED: '전액 취소',
  FAILED: '실패',
  EXPIRED: '만료',
  REVIEW: '확인 필요',
}

export interface PaymentAttempt {
  id: string
  gateway: string
  invoiceId: string
  invoiceNo: string
  customerId: string
  orderId: string
  orderName: string
  amount: number
  currency: string
  status: PaymentAttemptStatus
  canceledAmount: number
  approvedAt: string | null
  failureCode: string | null
  failureMessage: string | null
  receiptId: string | null
  receiptNo: string | null
  createdAt: string
}

export interface PaymentConfig {
  gateway: string
  enabled: boolean
  clientKey: string | null
}

export interface PaymentStart {
  attempt: PaymentAttempt
  clientKey: string
  customerKey: string
}

export interface JournalEntry {
  id: number
  entryDate: string
  description: string
  sourceType: 'INVOICE' | 'CREDIT_NOTE' | 'RECEIPT'
  sourceId: string
  reversesEntryId: number | null
  reversedByEntryId: number | null
  createdByName: string | null
  createdAt: string
  lines: { lineNo: number; accountCode: string; accountName: string; debit: number; credit: number }[]
}

export interface TrialBalance {
  year: number | null
  month: number | null
  closed: boolean
  accounts: {
    code: string
    name: string
    opening: number
    periodDebit: number
    periodCredit: number
    closing: number
  }[]
  periodDebit: number
  periodCredit: number
  closingDebit: number
  closingCredit: number
  balanced: boolean
}

export interface Period {
  year: number
  month: number
  status: 'OPEN' | 'CLOSED'
  closedByName: string | null
  closedAt: string | null
  reason: string | null
}

export interface Reconciliation {
  checks: { name: string; account: string; ledger: number; documents: number; difference: number }[]
  balanced: boolean
  bankEvents: { id: number; eventId: string; status: string; attempts: number; lastError: string | null; conflicting: boolean }[]
}

export interface BankEvent {
  id: number
  eventId: string
  status: 'RECEIVED' | 'PROCESSING' | 'PROCESSED' | 'FAILED' | 'QUARANTINED'
  attempts: number
  lastError: string | null
  conflicting: boolean
  accountNo: string | null
  payload: string
  receivedAt: string
  receiptNo: string | null
}

export interface MockBankStatus {
  enabled: boolean
  accounts: { accountNo: string; bankName: string }[]
}

export type MockBankMode = 'NORMAL' | 'DUPLICATE' | 'DELAYED' | 'WRONG_AMOUNT'

export interface MockBankSent {
  eventId: string
  mode: MockBankMode
  deliveries: { httpStatus: number; body: string }[]
  scheduledInSeconds: number | null
}

export interface AgingRow {
  customerId: string
  customerCode: string
  customerName: string
  invoices: number
  oldestDueDate: string
  current: number
  days1to30: number
  days31to60: number
  days61to90: number
  over90: number
  total: number
}

export interface AgingReport {
  asOf: string
  customers: AgingRow[]
  current: number
  days1to30: number
  days31to60: number
  days61to90: number
  over90: number
  total: number
  ledgerBalance: number
  difference: number
}

export interface StockReport {
  warehouseId: string | null
  method: string
  items: {
    itemId: string
    sku: string
    name: string
    unit: string
    onHand: number
    reserved: number
    available: number
    standardCost: number
    unitPrice: number
    costValue: number
    saleValue: number
  }[]
  onHand: number
  reserved: number
  costValue: number
  saleValue: number
  itemsWithoutCost: number
}

export interface MonthlySalesReport {
  from: string
  to: string
  months: {
    month: string
    orders: number
    ordered: number
    shippedQuantity: number
    shipped: number
    returned: number
    invoices: number
    invoiced: number
    credited: number
    collected: number
    collectionsReversed: number
  }[]
}

export interface DemoStatus {
  enabled: boolean
  demoTenant: boolean
  mockBank: boolean
}

export interface DemoOutcome {
  scenario: string
  log: string[]
  facts: Record<string, string | number | null>
}
