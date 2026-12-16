<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { api, ApiError, type Page } from '@/api/client'
import { useSessionStore } from '@/stores/session'

type Kind = 'customers' | 'items' | 'warehouses'
type Row = Record<string, string | number> & { id: string; version: number }

interface Field {
  key: string
  label: string
  input: 'text' | 'number' | 'status'
  /** Codes and SKUs are fixed once created; the server does not accept changes to them. */
  createOnly?: boolean
}

const definitions: Record<Kind, { title: string; fields: Field[] }> = {
  customers: {
    title: '거래처',
    fields: [
      { key: 'code', label: '코드', input: 'text', createOnly: true },
      { key: 'name', label: '이름', input: 'text' },
      { key: 'creditLimit', label: '여신 한도', input: 'number' },
      { key: 'status', label: '상태', input: 'status' },
    ],
  },
  items: {
    title: '품목',
    fields: [
      { key: 'sku', label: 'SKU', input: 'text', createOnly: true },
      { key: 'name', label: '이름', input: 'text' },
      { key: 'unit', label: '단위', input: 'text' },
      { key: 'unitPrice', label: '단가', input: 'number' },
      { key: 'status', label: '상태', input: 'status' },
    ],
  },
  warehouses: {
    title: '창고',
    fields: [
      { key: 'code', label: '코드', input: 'text', createOnly: true },
      { key: 'name', label: '이름', input: 'text' },
    ],
  },
}

const props = defineProps<{ kind: Kind }>()
const session = useSessionStore()
const definition = computed(() => definitions[props.kind])
const canManage = computed(() => session.can('catalog:manage'))

const rows = ref<Row[]>([])
const nextCursor = ref<string | null>(null)
const search = ref('')
const editing = ref<Row | null>(null)
const form = reactive<Record<string, string | number>>({})
const error = ref('')
const busy = ref(false)

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

function resetForm(row: Row | null) {
  editing.value = row
  for (const field of definition.value.fields) {
    const fallback = field.input === 'number' ? 0 : field.input === 'status' ? 'ACTIVE' : ''
    form[field.key] = row ? (row[field.key] ?? fallback) : fallback
  }
}

async function load(more: boolean) {
  error.value = ''
  const query = new URLSearchParams({ limit: '50' })
  if (search.value.trim()) {
    query.set('q', search.value.trim())
  }
  if (more && nextCursor.value) {
    query.set('after', nextCursor.value)
  }
  try {
    const page = await api<Page<Row>>('GET', `/api/${props.kind}?${query}`)
    rows.value = more ? [...rows.value, ...page.items] : page.items
    nextCursor.value = page.nextCursor
  } catch (e) {
    error.value = message(e)
  }
}

async function showCurrent(id: string) {
  try {
    const fresh = await api<Row>('GET', `/api/${props.kind}/${id}`)
    await load(false)
    resetForm(fresh)
  } catch (e) {
    error.value = message(e)
  }
}

async function save() {
  busy.value = true
  error.value = ''
  try {
    const current = editing.value
    const body: Record<string, string | number> = {}
    for (const field of definition.value.fields) {
      // A new record always starts ACTIVE; an existing one keeps its code.
      const skipped = current ? field.createOnly : field.input === 'status'
      if (!skipped) {
        body[field.key] = form[field.key] ?? ''
      }
    }
    if (current) {
      // The version read with the row goes back with the change; a stale one is refused (409).
      await api<Row>('PUT', `/api/${props.kind}/${current.id}`, { ...body, version: current.version })
    } else {
      await api<Row>('POST', `/api/${props.kind}`, body)
    }
    resetForm(null)
    await load(false)
  } catch (e) {
    const stale = e instanceof ApiError && e.code === 'STALE_VERSION' ? editing.value : null
    if (stale) {
      // Someone else saved first. Show their values in the form and the list, so that the next
      // save is a decision made on current data rather than a blind overwrite or an endless 409.
      await showCurrent(stale.id)
      error.value = '다른 사용자가 먼저 저장했습니다. 최신 값을 불러왔으니 확인한 뒤 다시 저장하세요.'
    } else {
      error.value = message(e)
    }
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  resetForm(null)
  return load(false)
})
</script>

<template>
  <section>
    <h2>{{ definition.title }}</h2>
    <form @submit.prevent="load(false)">
      <input v-model="search" type="search" placeholder="코드 또는 이름" />
      <button type="submit">검색</button>
    </form>
    <p v-if="error" class="error">{{ error }}</p>
    <table>
      <thead>
        <tr>
          <th v-for="field in definition.fields" :key="field.key">{{ field.label }}</th>
          <th v-if="canManage"></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="row.id">
          <td v-for="field in definition.fields" :key="field.key">
            {{ field.input === 'number' ? Number(row[field.key]).toLocaleString() : row[field.key] }}
          </td>
          <td v-if="canManage"><button type="button" @click="resetForm(row)">수정</button></td>
        </tr>
      </tbody>
    </table>
    <button v-if="nextCursor" type="button" @click="load(true)">더 보기</button>
  </section>

  <section v-if="canManage">
    <h2>{{ editing ? '수정' : '새로 등록' }}</h2>
    <form @submit.prevent="save">
      <label v-for="field in definition.fields" :key="field.key">
        {{ field.label }}
        <select v-if="field.input === 'status'" v-model="form[field.key]" :disabled="!editing">
          <option value="ACTIVE">ACTIVE</option>
          <option value="INACTIVE">INACTIVE</option>
        </select>
        <input
          v-else-if="field.input === 'number'"
          v-model.number="form[field.key]"
          type="number"
          min="0"
          required
        />
        <input v-else v-model="form[field.key]" type="text" :disabled="!!editing && field.createOnly" required />
      </label>
      <button type="submit" :disabled="busy">저장</button>
      <button v-if="editing" type="button" @click="resetForm(null)">취소</button>
    </form>
  </section>
</template>
