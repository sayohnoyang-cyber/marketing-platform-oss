import { createRouter, createWebHistory } from 'vue-router'
import store from '@/store'

const router = createRouter({
  history: createWebHistory(),
  linkActiveClass: 'active',
  linkExactActiveClass: 'exact',
  routes: [
    { path: '/login', name: 'login', component: () => import('@/views/login/LoginView.vue'), meta: { public: true, title: '登录' } },
    { path: '/my-coupons', name: 'my-coupons', meta: { title: '我的券' }, component: () => import('@/views/coupon/MyCouponView.vue') },
    { path: '/a/:id', name: 'activity-landing', component: () => import('@/views/activity/ActivityLanding.vue'), meta: { public: true, title: '活动入口' } },
    {
      path: '/',
      meta: { requiresMerchant: true },
      component: () => import('@/views/layout/WorkspaceLayout.vue'),
      children: [
        { path: '', redirect: '/overview' },
        { path: 'overview', name: 'overview', meta: { title: '营销总览' }, component: () => import('@/views/activity/OverviewView.vue') },
        {
          path: 'activities',
          component: () => import('@/views/activity/ActivitySection.vue'),
          children: [
            { path: '', name: 'activities', meta: { title: '活动管理' }, component: () => import('@/views/activity/ActivityList.vue') },
            { path: 'new', name: 'activity-new', meta: { title: '创建活动' }, component: () => import('@/views/activity/ActivityCreate.vue') },
            {
              path: ':activityId',
              component: () => import('@/views/activity/ActivityWorkspace.vue'),
              children: [
                { path: '', redirect: to => `/activities/${to.params.activityId}/info` },
                { path: 'info', name: 'activity-info', meta: { title: '基本信息' }, component: () => import('@/views/activity/steps/InfoStep.vue') },
                { path: 'pick', name: 'activity-pick', meta: { title: '选券' }, component: () => import('@/views/activity/steps/PickStep.vue') },
                { path: 'link', name: 'activity-link', meta: { title: '配渠道' }, component: () => import('@/views/activity/steps/LinkStep.vue') },
                { path: 'forecast', name: 'activity-forecast', meta: { title: '看预测' }, component: () => import('@/views/activity/steps/ForecastStep.vue') },
                { path: 'prepare', name: 'activity-prepare', meta: { title: '预热' }, component: () => import('@/views/activity/steps/PrepareStep.vue') },
                { path: 'live', name: 'activity-live', meta: { title: '开场' }, component: () => import('@/views/activity/steps/LiveStep.vue') },
                { path: 'review', name: 'activity-review', meta: { title: '复盘' }, component: () => import('@/views/activity/steps/ReviewStep.vue') }
              ]
            }
          ]
        },
        { path: 'preview', name: 'preview', meta: { title: '领券页预览' }, component: () => import('@/views/activity/PreviewView.vue') },
        { path: 'coupons', name: 'coupons', meta: { title: '券库' }, component: () => import('@/views/coupon/CouponView.vue') },
        { path: 'coupon-management', name: 'coupon-management', meta: { title: '优惠券核销' }, component: () => import('@/views/coupon/CouponManagementView.vue') },
        { path: 'links', name: 'links', meta: { title: '短链管理' }, component: () => import('@/views/link/LinkView.vue') },
        { path: 'account', name: 'account', meta: { title: '账号' }, component: () => import('@/views/account/AccountView.vue') }
      ]
    },
    // 404 兜底路由，防止访问未知路径出现白屏
    { path: '/:pathMatch(.*)*', name: 'not-found', component: () => import('@/views/error/NotFoundView.vue'), meta: { public: true, title: '页面未找到' } }
  ]
})

router.beforeEach(async (to) => {
  // 有 Token 且本次会话尚未校验过服务端身份时，先拉取 /identity/me 刷新角色与商家归属
  if (store.state.token && !store.state.profileSynced && to.path !== '/login') {
    await store.dispatch('syncProfile')
  }
  if (to.meta.public) {
    return true
  }
  if (!store.state.token) {
    return { path: '/login', query: { return: to.fullPath } }
  }
  // 商家管理端路由守卫：非商家账号（无 merchantId）自动重定向至 C 端我的券包
  if (to.matched.some(record => record.meta?.requiresMerchant) && !store.state.profile?.merchantId) {
    return { path: '/my-coupons' }
  }
  return true
})

router.afterEach((to) => {
  // 同步当前路由标题到浏览器标签页，提升多标签页运营辨识度
  const pageTitle = to.meta?.title
  document.title = pageTitle ? `${pageTitle} · 序 · 营销工作台` : '序 · 营销工作台'
})

export default router
