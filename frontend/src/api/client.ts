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
export async function api<T>(method: string, path: string, body?: unknown): Promise<T> {
  const response = await fetch(path, {
    method,
    credentials: 'same-origin',
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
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
