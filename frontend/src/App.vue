<script setup lang="ts">
import { RouterLink, RouterView } from 'vue-router'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
</script>

<template>
  <main>
    <nav v-if="session.me">
      <RouterLink to="/">홈</RouterLink>
      <RouterLink to="/customers">거래처</RouterLink>
      <RouterLink to="/items">품목</RouterLink>
      <RouterLink to="/warehouses">창고</RouterLink>
      <RouterLink to="/stock">재고</RouterLink>
      <RouterLink to="/orders">수주</RouterLink>
      <RouterLink to="/invoices">청구</RouterLink>
      <RouterLink to="/receipts">입금</RouterLink>
      <RouterLink v-if="session.can('ledger:read')" to="/ledger">원장</RouterLink>
      <RouterLink to="/reports">보고서</RouterLink>
      <RouterLink v-if="session.can('tenant:manage')" to="/demo">데모</RouterLink>
    </nav>
    <!-- Keyed by path so screens that share a component (the three catalogs, new and edit order) do not share its state. -->
    <RouterView :key="$route.path" />
  </main>
</template>
