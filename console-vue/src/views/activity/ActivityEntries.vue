<template>
  <div class="tableoverflow">
    <table class="entry-table">
      <thead><tr><th>来源</th><th>入口</th><th>访问 / 预约</th><th>领取</th><th>当前页面</th><th>操作</th></tr></thead>
      <tbody><tr v-for="item in rows" :key="item.key">
        <td><strong>{{ item.name }}</strong></td>
        <td><EntryLink :url="item.url">{{ item.url || '主链未生成' }}</EntryLink></td>
        <td>{{ formatNumber(item.stats.visits) }} / {{ formatNumber(item.stats.reservations) }}</td>
        <td>{{ formatNumber(item.stats.claims) }}</td>
        <td><span class="pill" :class="{ amber: !item.enabled }">{{ page(item) }}</span></td>
        <td><div class="row-actions"><button class="linkbtn" :disabled="!item.url" @click="copy(item.url)">复制链接</button><button class="linkbtn" type="button" :disabled="!item.url" @click="openQr(item)">二维码</button><router-link class="linkbtn" :to="`/preview?activity=${activity.id}&source=${item.source}`">预览此入口</router-link><button v-if="editable" class="linkbtn" :disabled="busy || !item.url" @click="$emit('toggle', item.channel)">{{ item.enabled ? '停用' : '启用' }}</button></div></td>
      </tr></tbody>
    </table>
    <p v-if="notice" :class="failed ? 'error' : 'flow-message'" role="status">{{ notice }}</p>
    <StudioModal v-if="qrItem" :title="`${qrItem.name} · 入口二维码`" @close="qrItem = null; qrDataUrl = ''">
      <img v-if="qrDataUrl" class="qr-large" :src="qrDataUrl" :alt="`${qrItem.name}二维码`" />
      <p class="note entry-url">{{ qrItem.url }}</p>
      <div class="actions modal-actions">
        <button class="btn" type="button" @click="qrItem = null; qrDataUrl = ''">关闭</button>
        <a v-if="qrDataUrl" class="btn primary" :href="qrDataUrl" :download="`${qrItem.name}-二维码.png`">下载二维码</a>
      </div>
    </StudioModal>
  </div>
</template>

<script>
import QRCode from 'qrcode'
import EntryLink from '@/components/EntryLink.vue'
import StudioModal from '@/components/StudioModal.vue'
import { copyText } from '@/lib/clipboard'
import { formatNumber } from './format'
export default {
  components: { EntryLink, StudioModal },
  props: { activity: { type: Object, required: true }, channels: { type: Array, default: () => [] }, main: { type: Object, default: () => ({}) }, reports: { type: Array, default: () => [] }, editable: Boolean, busy: Boolean },
  emits: ['toggle'],
  data() { return { notice: '', failed: false, qrItem: null, qrDataUrl: '' } },
  computed: {
    rows() {
      const direct = { key: 'direct', name: '主链 · 直接访问', source: 'direct', url: this.main.fullShortUrl, enabled: Boolean(this.main.enabled), channel: null, stats: this.reports.find(row => row.kind === 'DIRECT') || {} }
      return [direct, ...this.channels.map(channel => ({ key: channel.id, name: channel.name, source: channel.channelCode, url: this.main.fullShortUrl ? `${this.main.fullShortUrl}?c=${encodeURIComponent(channel.channelCode)}` : '', enabled: channel.status === 1, channel, stats: this.reports.find(row => String(row.channelId) === String(channel.id)) || {} }))]
    }
  },
  methods: {
    formatNumber,
    async openQr(item) {
      if (!item?.url) return
      this.failed = false
      try {
        // 为各渠道独立生成带渠道参数 c 的推广二维码，支持一键下载
        this.qrDataUrl = await QRCode.toDataURL(item.url, { margin: 2, width: 480 })
        this.qrItem = item
      } catch {
        this.failed = true
        this.notice = '二维码生成失败，请重试'
      }
    },
    async copy(url) {
      this.failed = false
      try {
        // 统一使用兼容 HTTP 环境的剪贴板复制工具
        await copyText(url)
        this.notice = '入口链接已复制'
      } catch {
        this.failed = true
        this.notice = '复制失败，请手动复制入口地址'
      }
    },
    page(item) {
      if (!this.main.fullShortUrl) return '主链未生成'
      if (!this.main.enabled) return '主链已停用'
      if (!item.enabled) return '渠道已停用'
      return { RESERVE: '预约页', CLAIMABLE: '领券页', SOLD_OUT: '已领完', ENDED: '已结束', DRAFT: '草稿页', UNAVAILABLE: '暂不可用' }[this.activity.entryState] || '暂不可用'
    }
  }
}
</script>
