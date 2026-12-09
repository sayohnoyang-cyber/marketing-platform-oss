<template>
  <section class="not-found-page">
    <div class="card not-found-card">
      <p class="eyebrow">404</p>
      <h1>页面不存在或已迁移</h1>
      <p class="muted">请检查访问路径是否正确，或返回工作台继续操作。</p>
      <div class="actions">
        <router-link class="btn primary" :to="homeTarget">{{ homeLabel }}</router-link>
        <button class="btn" type="button" @click="$router.back()">返回上一页</button>
      </div>
    </div>
  </section>
</template>

<script>
export default {
  computed: {
    isMerchant() {
      return Boolean(this.$store.state.profile?.merchantId)
    },
    homeTarget() {
      if (!this.$store.state.token) return '/login'
      return this.isMerchant ? '/overview' : '/my-coupons'
    },
    homeLabel() {
      if (!this.$store.state.token) return '前往登录'
      return this.isMerchant ? '返回营销总览' : '返回我的券'
    }
  }
}
</script>

<style scoped>
.not-found-page { min-height: 70vh; display: grid; place-items: center; padding: 32px 16px; }
.not-found-card { max-width: 460px; width: 100%; padding: 36px 32px; text-align: center; }
.not-found-card .eyebrow { margin: 0 0 8px; font-size: 13px; letter-spacing: 0.16em; color: var(--clay); font-weight: 600; }
.not-found-card h1 { font-size: 24px; margin: 0 0 10px; }
.not-found-card .actions { justify-content: center; margin-top: 22px; }
</style>
