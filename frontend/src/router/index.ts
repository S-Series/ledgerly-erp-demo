import { createRouter, createWebHistory } from 'vue-router'
import { useSessionStore } from '@/stores/session'
import CatalogView from '@/views/CatalogView.vue'
import DemoView from '@/views/DemoView.vue'
import HomeView from '@/views/HomeView.vue'
import InvoiceDetailView from '@/views/InvoiceDetailView.vue'
import InvoicesView from '@/views/InvoicesView.vue'
import LedgerView from '@/views/LedgerView.vue'
import LoginView from '@/views/LoginView.vue'
import OrderDetailView from '@/views/OrderDetailView.vue'
import OrderFormView from '@/views/OrderFormView.vue'
import OrdersView from '@/views/OrdersView.vue'
import ReceiptsView from '@/views/ReceiptsView.vue'
import ReportsView from '@/views/ReportsView.vue'
import StockView from '@/views/StockView.vue'
import TossReturnView from '@/views/TossReturnView.vue'

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: '/', name: 'home', component: HomeView },
    { path: '/customers', name: 'customers', component: CatalogView, props: { kind: 'customers' } },
    { path: '/items', name: 'items', component: CatalogView, props: { kind: 'items' } },
    { path: '/warehouses', name: 'warehouses', component: CatalogView, props: { kind: 'warehouses' } },
    { path: '/stock', name: 'stock', component: StockView },
    { path: '/orders', name: 'orders', component: OrdersView },
    { path: '/orders/new', name: 'order-new', component: OrderFormView },
    { path: '/orders/:id', name: 'order', component: OrderDetailView, props: true },
    { path: '/orders/:id/edit', name: 'order-edit', component: OrderFormView, props: true },
    { path: '/invoices', name: 'invoices', component: InvoicesView },
    { path: '/invoices/:id', name: 'invoice', component: InvoiceDetailView, props: true },
    { path: '/receipts', name: 'receipts', component: ReceiptsView },
    { path: '/ledger', name: 'ledger', component: LedgerView },
    { path: '/reports', name: 'reports', component: ReportsView },
    { path: '/demo', name: 'demo', component: DemoView },
    { path: '/payments/toss/success', name: 'toss-success', component: TossReturnView, props: { outcome: 'success' } },
    { path: '/payments/toss/fail', name: 'toss-fail', component: TossReturnView, props: { outcome: 'fail' } },
    { path: '/login', name: 'login', component: LoginView, meta: { public: true } },
  ],
})

router.beforeEach(async (to) => {
  const session = useSessionStore()
  if (!session.loaded) {
    await session.load()
  }
  if (!to.meta.public && !session.me) {
    return { name: 'login' }
  }
  if (to.name === 'login' && session.me) {
    return { name: 'home' }
  }
  return true
})

export default router
