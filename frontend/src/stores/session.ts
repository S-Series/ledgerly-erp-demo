import { ref } from 'vue'
import { defineStore } from 'pinia'
import { api, ApiError, type Me } from '@/api/client'

export const useSessionStore = defineStore('session', () => {
  const me = ref<Me | null>(null)
  const loaded = ref(false)

  async function load(): Promise<void> {
    try {
      me.value = await api<Me>('GET', '/api/auth/me')
    } catch (error) {
      if (!(error instanceof ApiError) || error.status !== 401) {
        throw error
      }
      me.value = null
    } finally {
      loaded.value = true
    }
  }

  async function login(email: string, password: string): Promise<void> {
    me.value = await api<Me>('POST', '/api/auth/login', { email, password })
    loaded.value = true
  }

  async function logout(): Promise<void> {
    await api<void>('POST', '/api/auth/logout')
    me.value = null
  }

  /** UI hint only. The server checks every request against the role stored in the database. */
  function can(permission: string): boolean {
    return me.value?.permissions.includes(permission) ?? false
  }

  return { me, loaded, load, login, logout, can }
})
