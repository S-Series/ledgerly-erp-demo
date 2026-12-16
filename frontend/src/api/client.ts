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