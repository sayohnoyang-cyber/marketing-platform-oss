<template>
  <main class="not-found-page">
    <div class="card not-found-card">
      <span class="pill">404</span>
      <h1>页面不存在或已迁移</h1>
      <p class="note">请检查访问地址是否正确，或返回营销工作台继续操作。</p>
      <div class="actions">
        <router-link class="btn primary" :to="homeTarget">{{ homeLabel }}</router-link>
        <button class="btn" type="button" @click="$router.back()">返回上一页</button>
      </div>
    </div>
  </main>
</template>

<script>
export default {
  computed: {
    hasMerchant() {
      return Boolean(this.$store.state.profile?.merchantId)
    },
    homeTarget() {
      if (!this.$store.state.token) return '/login'
      return this.hasMerchant ? '/overview' : '/my-coupons'
    },
    homeLabel() {
      if (!this.$store.state.token) return '前往登录'
      return this.hasMerchant ? '返回营销总览' : '返回我的券'
    }
  }
}
</script>

<style scoped>
.not-found-page {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 24px;
  background: var(--bg);
}
.not-found-card {
  width: min(460px, 100%);
  padding: 32px 28px;
  display: grid;
  gap: 14px;
  justify-items: start;
}
.not-found-card h1 {
  margin: 0;
  font-size: 24px;
}
</style>
