<template>
  <section>
    <div class="pagehead">
      <div>
        <h1>券库</h1>
      </div>
      <button class="btn primary" type="button" @click="openCreate">＋ 创建券模板</button>
    </div>
    <p v-if="notice" class="flow-message" role="status">{{ notice }}</p>
    <p v-if="error" class="error">{{ error }} <button class="btn" type="button" @click="load">重试</button></p>
    <p v-if="loading" class="loading">正在读取券库…</p>
    <template v-else-if="!error">

      <div class="split">
        <div>
          <div class="coupon-toolbar">
            <div class="seg">
              <button type="button" :class="{ active: view === 'cards' }" @click="view = 'cards'">券面</button>
              <button type="button" :class="{ active: view === 'table' }" @click="view = 'table'">表格</button>
            </div>
            <div class="coupon-filters">
              <input v-model.trim="keyword" placeholder="搜索券模板名称…" aria-label="搜索券模板名称" />
              <select v-model="statusFilter" aria-label="按券状态筛选">
                <option value="ALL">全部状态</option>
                <option value="OPEN">可选用</option>
                <option value="CLOSED">已停用/已结束</option>
              </select>
            </div>
          </div>
          <div v-if="!filteredRecords.length" class="card section-gap">
            <EmptyState :title="hasFilters ? '没有匹配的优惠券' : '暂无优惠券'">
              <button v-if="hasFilters" class="btn" type="button" @click="keyword = ''; statusFilter = 'ALL'">清除筛选</button>
              <button v-else class="btn primary" type="button" @click="openCreate">创建优惠券</button>
            </EmptyState>
          </div>
          <div v-else-if="view === 'cards'" class="tkgrid">
            <article v-for="(item, index) in filteredRecords" :key="item.id" class="tk" :style="{ '--tone': tones[index % tones.length] }">
              <div class="tk-stub"><b :class="{ compact: couponFace(item.benefitPolicy).replace(/[¥￥折\s]/g, '').length > 4 }"><CouponFace :value="couponFace(item.benefitPolicy)" /></b><span>{{ ruleText(item) }}</span></div>
              <div class="tk-body">
                <div class="tk-top"><strong :title="item.title">{{ item.title }}</strong><small>{{ typeLabels[item.benefitKind] || '优惠券' }} · {{ item.status === 'open' ? '可选用' : '已停用/结束' }}</small></div>
                <div class="tk-meta"><span>有效期 {{ clockLabel(item.usableFrom) }} — {{ clockLabel(item.usableUntil) }}</span><span>发行 {{ formatNumber(item.issuedTotal) }} 张 · 剩余 {{ formatNumber(item.inventoryQty) }} 张</span></div>
                <div class="tk-bar"><i :style="{ width: barWidth(item) }"></i></div>
                <div class="tk-foot">
                  <span>已投放 {{ formatNumber(putOf(item)) }} / {{ formatNumber(item.issuedTotal) }}</span>
                  <span>
                    <router-link v-for="activity in usersOf(item)" :key="activity.id" class="linkbtn" :title="activity.name" :to="`/activities/${activity.id}/pick`">{{ activity.name }}</router-link>
                    <template v-if="!usersOf(item).length">未用于活动</template>
                  </span>
                </div>
                <div v-if="item.status === 'open'" class="tk-actions">
                  <button class="linkbtn" type="button" @click="openStock(item)">追加发行量</button>
                  <button class="linkbtn link-danger" type="button" @click="openTerminate(item)">停用模板</button>
                </div>
              </div>
            </article>
          </div>
          <div v-else class="card">
            <div class="tableoverflow">
              <table>
                <thead><tr><th>券模板</th><th>规则</th><th>状态</th><th>有效期</th><th>发行总量</th><th>已投放</th><th>可投放剩余</th><th>用于活动</th><th>操作</th></tr></thead>
                <tbody>
                  <tr v-for="item in filteredRecords" :key="item.id">
                    <td><strong>{{ item.title }}</strong></td>
                    <td>{{ ruleText(item) }}</td>
                    <td><span class="pill" :class="item.status === 'open' ? 'pill-live' : 'pill-ended'">{{ item.status === 'open' ? '可选用' : '已停用/结束' }}</span></td>
                    <td>{{ clockLabel(item.usableUntil) }}</td>
                    <td>{{ formatNumber(item.issuedTotal) }}</td>
                    <td>{{ formatNumber(putOf(item)) }}</td>
                    <td>{{ formatNumber(item.inventoryQty) }}</td>
                    <td>{{ usersOf(item).map((activity) => activity.name).join('、') || '未用于活动' }}</td>
                    <td>
                      <div v-if="item.status === 'open'" class="row-actions">
                        <button class="linkbtn" type="button" @click="openStock(item)">追加发行量</button>
                        <button class="linkbtn link-danger" type="button" @click="openTerminate(item)">停用模板</button>
                      </div>
                      <span v-else class="muted">—</span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>
        <aside class="rail">
          <DotStage class="card rc donut-stage" :center-y="0.42" :palette="[[125, 111, 160], [198, 97, 63]]">
            <h3>投放概况</h3>
            <div class="donutwrap">
              <svg class="donut-orbit" viewBox="0 0 182 182" fill="none" aria-hidden="true">
                <circle cx="91" cy="91" r="84" stroke="#c5bfd1" stroke-dasharray="2 5" />
                <circle cx="91" cy="7" r="3.2" fill="#7d6fa0" />
                <circle cx="175" cy="91" r="2.8" fill="#c6613f" />
                <circle cx="7" cy="91" r="2.8" fill="#5b7040" />
              </svg>
              <svg class="donut" viewBox="0 0 42 42">
                <defs>
                  <linearGradient id="coupon-donut-grad" x1="0" y1="0" x2="1" y2="1">
                    <stop offset="0%" stop-color="#c6613f" />
                    <stop offset="100%" stop-color="#7d6fa0" />
                  </linearGradient>
                </defs>
                <circle r="15.9" cx="21" cy="21" fill="none" stroke="#ffffffcc" stroke-width="5" />
                <circle class="donut-progress" r="15.9" cx="21" cy="21" fill="none" stroke="url(#coupon-donut-grad)" stroke-width="5" stroke-linecap="round" :stroke-dasharray="`${percent} ${100 - percent}`" stroke-dashoffset="25" />
              </svg>
              <div class="dnum"><b>{{ percent }}%</b><span>已投放</span></div>
            </div>
            <div class="checkrow"><span>发行总量</span><b>{{ formatNumber(totalIssue) }} 张</b></div>
            <div class="checkrow"><span>已投放</span><b>{{ formatNumber(totalPut) }} 张</b></div>
            <div class="checkrow"><span>可投放剩余</span><b>{{ formatNumber(totalLeft) }} 张</b></div>
          </DotStage>
          <div class="card rc">
            <h3>即将到期</h3>
            <p v-if="!soon.length" class="muted">还没有券模板。</p>
            <div v-for="item in soon" :key="item.id" class="checkrow"><span>{{ item.title }}</span><b class="expire-date">{{ shortEnd(item) }} 到期</b></div>
          </div>

        </aside>
      </div>
    </template>
    <StudioModal v-if="show" title="创建券模板" :busy="saving" @close="show = false">
      <form class="config-form-grid" @submit.prevent="create">
        <label class="field">名称<input v-model.trim="form.name" required maxlength="256" placeholder="例如：冬日满 199 减 30 券" /></label>
        <label class="field">发行总量<input v-model.number="form.stock" type="number" min="1" step="1" required /></label>
        <label class="field">每人限领<input v-model.number="form.limit" type="number" min="1" step="1" required /></label>
        <label class="field">券类型<select v-model="form.type"><option value="amount_off">立减券</option><option value="amount_off_over">满减券</option><option value="percent_off">折扣券</option></select></label>
        <label v-if="form.type === 'percent_off'" class="field">折扣（例如 8.5 折）<input v-model.number="form.discount" type="number" min="0.1" max="9.9" step="0.1" required /></label>
        <label v-if="form.type !== 'amount_off'" class="field">使用门槛（元）<input v-model.trim="form.terms" type="number" min="0.01" step="0.01" required /></label>
        <label class="field">{{ form.type === 'amount_off' ? '立减金额（元）' : '单张最高优惠（元）' }}<input v-model.trim="form.amount" type="number" min="0.01" step="0.01" required /></label>
        <label class="field">领券后有效时长（小时）<input v-model.number="form.validityPeriodHours" type="number" min="1" max="8760" step="1" required /></label>
        <label class="field">生效开始时间<input v-model="form.validStart" type="datetime-local" required /></label>
        <label class="field">使用截止时间<input v-model="form.validEnd" type="datetime-local" required /></label>
        <div class="actions modal-actions">
          <button class="btn primary" :disabled="saving">{{ saving ? '保存中…' : '保存' }}</button>
          <button class="btn" type="button" :disabled="saving" @click="show = false">取消</button>
        </div>
        <p v-if="formError" class="error">{{ formError }}</p>
      </form>
    </StudioModal>
    <StudioModal v-if="stockTarget" title="追加发行量" :busy="acting" @close="stockTarget = null">
      <form @submit.prevent="submitStock">
        <div class="checkrow"><span>券模板</span><b>{{ stockTarget.title }}</b></div>
        <div class="checkrow"><span>当前发行总量 / 可投放剩余</span><b>{{ formatNumber(stockTarget.issuedTotal) }} / {{ formatNumber(stockTarget.inventoryQty) }} 张</b></div>
        <label class="field">本次追加数量（张）<input v-model.number="stockDelta" type="number" min="1" step="1" required /></label>
        <p v-if="actionError" class="form-alert" role="alert">{{ actionError }}</p>
        <div class="actions modal-actions">
          <button class="btn" type="button" :disabled="acting" @click="stockTarget = null">取消</button>
          <button class="btn primary" type="submit" :disabled="acting">{{ acting ? '提交中…' : '确认追加' }}</button>
        </div>
      </form>
    </StudioModal>
    <StudioModal v-if="terminateTarget" title="确认停用券模板？" :busy="acting" danger @close="terminateTarget = null">
      <div class="danger-box">
        <strong>停用提示：</strong>停用「{{ terminateTarget.title }}」后，该券模板将无法再被新活动选用或继续追加库存；已发放给消费者的优惠券仍按原规则生效。
      </div>
      <p v-if="actionError" class="form-alert" role="alert">{{ actionError }}</p>
      <div class="actions modal-actions">
        <button class="btn" type="button" :disabled="acting" @click="terminateTarget = null">取消</button>
        <button class="btn danger" type="button" :disabled="acting" @click="confirmTerminate">{{ acting ? '处理中…' : '确认停用' }}</button>
      </div>
    </StudioModal>
  </section>
</template>

<script>
import EmptyState from '@/components/EmptyState.vue'
import CouponFace from '@/components/CouponFace.vue'
import StudioModal from '@/components/StudioModal.vue'
import DotStage from '@/components/DotStage.vue'
import { listActivities } from '@/api/campaign'
import { createTemplate, increaseStock, listAllTemplates, terminateTemplate } from '@/api/coupon'
import { clockLabel, formatNumber, fromLocalInput, couponRuleText, couponFace } from '@/views/activity/format'

export default {
  components: { EmptyState, StudioModal, CouponFace, DotStage },
  data() {
    return {
      records: [], activities: [], loading: false, saving: false, acting: false, error: '', notice: '', formError: '', actionError: '', show: false, view: 'cards',
      keyword: '', statusFilter: 'ALL', stockTarget: null, stockDelta: 100, terminateTarget: null,
      tones: ['#c6613f', '#788c5d', '#6a9bcc', '#c8a26b', '#8a7fb0'],
      typeLabels: { amount_off: '立减券', amount_off_over: '满减券', percent_off: '折扣券' },
      form: this.defaultForm()
    }
  },
  computed: {
    hasFilters() { return Boolean(this.keyword || this.statusFilter !== 'ALL') },
    filteredRecords() {
      const word = this.keyword.toLowerCase()
      return this.records.filter((item) => {
        if (word && !String(item.title || '').toLowerCase().includes(word)) return false
        if (this.statusFilter === 'OPEN') return item.status === 'open'
        if (this.statusFilter === 'CLOSED') return item.status !== 'open'
        return true
      })
    },
    totalIssue() { return this.sum('issuedTotal') },
    totalLeft() { return this.sum('inventoryQty') },
    totalPut() {
      if (this.totalIssue == null || this.totalLeft == null) return null
      return Math.max(0, this.totalIssue - this.totalLeft)
    },
    percent() {
      if (!this.totalIssue) return 0
      return Math.round((this.totalPut / this.totalIssue) * 100)
    },
    soon() {
      return [...this.records].sort((a, b) => String(a.usableUntil).localeCompare(String(b.usableUntil))).slice(0, 3)
    }
  },
  created() {
    this.load()
  },
  methods: {
    clockLabel, formatNumber, couponFace,
    sum(field) {
      if (!this.records.length) return 0
      if (this.records.some((item) => item[field] == null)) return null
      return this.records.reduce((total, item) => total + Number(item[field]), 0)
    },
    putOf(item) {
      if (item.issuedTotal == null || item.inventoryQty == null) return null
      return Math.max(0, Number(item.issuedTotal) - Number(item.inventoryQty))
    },
    barWidth(item) {
      const put = this.putOf(item)
      if (put == null || !item.issuedTotal) return '0%'
      return `${Math.min(100, Math.round((put / Number(item.issuedTotal)) * 100))}%`
    },
    ruleText(item) { return couponRuleText(item.benefitPolicy) },
    usersOf(item) {
      return this.activities.filter((activity) => String(activity.planId) === String(item.id))
    },
    shortEnd(item) {
      if (!item.usableUntil) return '—'
      const date = new Date(String(item.usableUntil).replace(' ', 'T'))
      if (Number.isNaN(date.getTime())) return '—'
      return `${date.getMonth() + 1}.${date.getDate()}`
    },
    async load() {
      this.loading = true
      this.error = ''
      try {
        const [templates, activities] = await Promise.all([listAllTemplates(), listActivities()])
        this.records = templates.data?.records || []
        this.activities = activities.data || []
      } catch (error) {
        this.records = []
        this.error = error?.message || '模板读取失败'
      } finally {
        this.loading = false
      }
    },
    defaultForm() {
      const now = new Date()
      const end = new Date(Date.now() + 30 * 86400000)
      const pad = (value) => String(value).padStart(2, '0')
      return {
        type: 'amount_off_over',
        discount: 8.5,
        name: '',
        stock: 100,
        limit: 1,
        terms: '199',
        amount: '30',
        validityPeriodHours: 72,
        validStart: `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}T${pad(now.getHours())}:${pad(now.getMinutes())}`,
        validEnd: `${end.getFullYear()}-${pad(end.getMonth() + 1)}-${pad(end.getDate())}T23:59`
      }
    },
    openCreate() {
      this.form = this.defaultForm()
      this.formError = ''
      this.show = true
    },
    openStock(item) {
      this.stockTarget = item
      this.stockDelta = 100
      this.actionError = ''
    },
    openTerminate(item) {
      this.terminateTarget = item
      this.actionError = ''
    },
    async submitStock() {
      if (!this.stockTarget || this.acting) return
      const count = Number(this.stockDelta)
      if (!Number.isInteger(count) || count < 1) {
        this.actionError = '追加数量须为大于 0 的整数'
        return
      }
      this.acting = true
      this.actionError = ''
      try {
        await increaseStock(this.stockTarget.id, count)
        const title = this.stockTarget.title
        this.stockTarget = null
        this.notice = `已为「${title}」追加 ${count} 张发行量`
        await this.load()
      } catch (error) {
        this.actionError = error?.message || '追加发行量失败'
      } finally {
        this.acting = false
      }
    },
    async confirmTerminate() {
      if (!this.terminateTarget || this.acting) return
      this.acting = true
      this.actionError = ''
      try {
        await terminateTemplate(this.terminateTarget.id)
        const title = this.terminateTarget.title
        this.terminateTarget = null
        this.notice = `券模板「${title}」已停用`
        await this.load()
      } catch (error) {
        this.actionError = error?.message || '停用模板失败'
      } finally {
        this.acting = false
      }
    },
    localNow() {
      const now = new Date()
      const pad = (value) => String(value).padStart(2, '0')
      // 秒数归零，确保与 datetime-local 分钟精度对齐，避免同分钟内建券后立即建活动校验失败
      return `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}T${pad(now.getHours())}:${pad(now.getMinutes())}:00`
    },
    async create() {
      this.formError = ''
      const usableFrom = this.form.validStart ? fromLocalInput(this.form.validStart) : this.localNow()
      const usableUntil = fromLocalInput(this.form.validEnd)
      if (!usableUntil || usableUntil <= usableFrom) {
        this.formError = '使用截止时间须晚于生效开始时间'
        return
      }
      if (this.form.type === 'amount_off_over' && Number(this.form.terms) <= Number(this.form.amount)) {
        this.formError = '满减券的使用门槛须大于单张最高优惠金额'
        return
      }
      const hours = Number(this.form.validityPeriodHours)
      if (!Number.isInteger(hours) || hours < 1) {
        this.formError = '领券后有效时长须为正整数（小时）'
        return
      }
      this.saving = true
      try {
        await createTemplate({
          title: this.form.name,
          issuerScope: 'merchant',
          applyScope: 'storewide',
          benefitKind: this.form.type,
          inventoryQty: this.form.stock,
          usableFrom,
          usableUntil,
          claimPolicy: JSON.stringify({ maxClaimsPerUser: this.form.limit }),
          benefitPolicy: JSON.stringify({
            minSpend: this.form.type === 'amount_off' ? '0' : String(this.form.terms),
            capAmount: String(this.form.amount),
            ...(this.form.type === 'percent_off' ? { percentOff: (1 - this.form.discount / 10).toFixed(4) } : {}),
            validityPeriodHours: hours
          })
        })
        this.show = false
        this.form = this.defaultForm()
        this.notice = '券模板已创建'
        await this.load()
      } catch (error) {
        this.formError = error?.message || '模板保存失败'
      } finally {
        this.saving = false
      }
    }
  }
}
</script>

<style scoped>
.tk-actions {
  display: flex;
  gap: 16px;
  padding-top: 8px;
  border-top: 1px solid var(--line);
}
.coupon-toolbar {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  margin-bottom: 16px;
}
.coupon-filters {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.coupon-filters input,
.coupon-filters select {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 8px 12px;
  background: #fff;
  color: var(--ink);
}
.tk {
  transition: transform .22s, box-shadow .22s, border-color .22s;
}
.tk:hover {
  transform: translateY(-2px);
  border-color: #d6cfc0;
  box-shadow: 0 16px 32px -24px #5a432b55;
}
.donut-stage {
  background: linear-gradient(155deg, #f3eff5 0%, #f0eee6 58%, #f5eee8 100%);
}
.donut-stage::after {
  content: '';
  position: absolute;
  inset: 0;
  z-index: -1;
  pointer-events: none;
  background: radial-gradient(circle at 50% 42%, transparent 0%, #f0eee6b0 75%);
}
.expire-date {
  color: #b87e18;
}
.donutwrap {
  position: relative;
}
.donut-orbit {
  position: absolute;
  left: 50%;
  top: 50%;
  width: 176px;
  height: 176px;
  margin: -88px 0 0 -88px;
  pointer-events: none;
  animation: coupon-orbit-turn 45s linear infinite;
}
.donut-progress {
  transition: stroke-dasharray .8s cubic-bezier(.2, .7, .2, 1);
}
@keyframes coupon-orbit-turn {
  to { transform: rotate(360deg); }
}
@media (prefers-reduced-motion: reduce) {
  .donut-orbit { animation: none; }
  .tk, .donut-progress { transition: none; }
}
</style>
