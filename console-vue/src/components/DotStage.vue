<template>
  <div ref="host" class="dot-stage" @pointermove="onLocalMove" @pointerleave="onLocalLeave">
    <canvas ref="canvas" class="dot-stage-canvas" aria-hidden="true"></canvas>
    <slot />
  </div>
</template>

<script>
const BURST_SPEED = 260
const DEFAULT_PALETTE = [[198, 97, 63], [198, 97, 63]]
const DEFAULT_BASE_COLOR = [200, 196, 184]
const MODULE_EPOCH = typeof performance !== 'undefined' ? performance.now() : 0

/**
 * 复用点阵波纹舞台：支持局部/视口坐标空间、多环交织扩散、鼠标跟随点亮与外部脉冲触发。
 */
export default {
  name: 'DotStage',
  emits: ['resize'],
  props: {
    centerX: { type: Number, default: 0.5 },
    centerY: { type: Number, default: 0.52 },
    offsetLeft: { type: Number, default: 0 },
    offsetRight: { type: Number, default: 0 },
    offsetTop: { type: Number, default: 0 },
    // 显式指定波纹原点（local 模式下为容器局部坐标，viewport 模式下为视口坐标）
    origin: { type: Object, default: null },
    coordSpace: { type: String, default: 'local' },
    gap: { type: Number, default: 20 },
    period: { type: Number, default: 3.8 },
    rings: { type: Number, default: 2 },
    waveWidth: { type: Number, default: 24 },
    reachScale: { type: Number, default: 0.72 },
    pointerRadius: { type: Number, default: 72 },
    pointerStrength: { type: Number, default: 0.85 },
    dotScale: { type: Number, default: 1.6 },
    baseColor: { type: Array, default: () => DEFAULT_BASE_COLOR },
    baseAlpha: { type: Number, default: 0.42 },
    maxAlpha: { type: Number, default: 0.96 },
    // 双色交织调色板：[[r1, g1, b1], [r2, g2, b2]]
    palette: { type: Array, default: () => DEFAULT_PALETTE }
  },
  mounted() {
    this.reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    this.pointer = { x: -9999, y: -9999 }
    this.bursts = []
    this.box = { left: 0, top: 0, w: 0, h: 0 }
    if (this.coordSpace === 'viewport') {
      this.onGlobalMove = event => { this.pointer = { x: event.clientX, y: event.clientY } }
      this.onGlobalLeave = () => { this.pointer = { x: -9999, y: -9999 } }
      window.addEventListener('pointermove', this.onGlobalMove)
      document.addEventListener('pointerleave', this.onGlobalLeave)
    }
    this.observer = new ResizeObserver(() => this.resize())
    this.observer.observe(this.$refs.host)
    if (this.coordSpace === 'viewport') {
      this.observer.observe(document.body)
    }
    this.resize()
    const loop = now => {
      if (!this.reduced && !document.hidden) this.draw((now - MODULE_EPOCH) / 1000)
      this.frame = requestAnimationFrame(loop)
    }
    this.frame = requestAnimationFrame(loop)
  },
  beforeUnmount() {
    cancelAnimationFrame(this.frame)
    if (this.observer) this.observer.disconnect()
    if (this.onGlobalMove) {
      window.removeEventListener('pointermove', this.onGlobalMove)
      document.removeEventListener('pointerleave', this.onGlobalLeave)
    }
  },
  methods: {
    onLocalMove(event) {
      if (this.coordSpace === 'viewport') return
      const box = this.$refs.host?.getBoundingClientRect()
      if (!box) return
      this.pointer = { x: event.clientX - box.left, y: event.clientY - box.top }
    },
    onLocalLeave() {
      if (this.coordSpace === 'viewport') return
      this.pointer = { x: -9999, y: -9999 }
    },
    resolveCenter() {
      if (this.origin && Number.isFinite(this.origin.x) && Number.isFinite(this.origin.y)) {
        return { cx: this.origin.x, cy: this.origin.y }
      }
      const { w, h, left, top } = this.box
      const localX = this.offsetLeft > 0 ? this.offsetLeft : this.offsetRight > 0 ? Math.max(0, w - this.offsetRight) : w * this.centerX
      const localY = this.offsetTop > 0 ? this.offsetTop : h * this.centerY
      return this.coordSpace === 'viewport'
        ? { cx: left + localX, cy: top + localY }
        : { cx: localX, cy: localY }
    },
    burst(xOrOptions, y, power = 1, size = 620) {
      if (this.reduced) return
      const now = (performance.now() - MODULE_EPOCH) / 1000
      if (xOrOptions && typeof xOrOptions === 'object') {
        const { x: ox, y: oy, power: op = 1, size: os = 620 } = xOrOptions
        this.bursts.push({ x: ox, y: oy, t: now, power: op, size: os })
        return
      }
      this.bursts.push({
        x: typeof xOrOptions === 'number' ? xOrOptions : null,
        y: typeof y === 'number' ? y : null,
        t: now,
        power,
        size
      })
    },
    resize() {
      const host = this.$refs.host
      const canvas = this.$refs.canvas
      if (!host || !canvas) return
      const rect = host.getBoundingClientRect()
      if (!rect.width || !rect.height) return
      const ratio = Math.min(window.devicePixelRatio || 1, 2)
      this.box = { left: rect.left, top: rect.top, w: rect.width, h: rect.height }
      canvas.width = Math.round(rect.width * ratio)
      canvas.height = Math.round(rect.height * ratio)
      canvas.getContext('2d').setTransform(ratio, 0, 0, ratio, 0, 0)
      this.$emit('resize', { ...this.box })
      this.draw(this.reduced ? 1.1 : (performance.now() - MODULE_EPOCH) / 1000)
    },
    draw(time) {
      const canvas = this.$refs.canvas
      const { w, h, left, top } = this.box
      if (!canvas || !w || !h) return
      const ctx = canvas.getContext('2d')
      this.bursts = this.bursts.filter(b => (time - b.t) * BURST_SPEED <= b.size)
      const { cx, cy } = this.resolveCenter()
      const viewportMode = this.coordSpace === 'viewport'
      const maxR = (viewportMode ? Math.hypot(window.innerWidth, window.innerHeight) : Math.hypot(w, h)) * this.reachScale
      const palA = this.palette?.[0] || DEFAULT_PALETTE[0]
      const palB = this.palette?.[1] || palA
      const base = this.baseColor?.length >= 3 ? this.baseColor : DEFAULT_BASE_COLOR
      const alphaSpan = Math.max(0, this.maxAlpha - this.baseAlpha)
      const gap = this.gap
      const startX = viewportMode ? (((gap / 2 - left) % gap) + gap) % gap : gap / 2
      const startY = viewportMode ? (((gap / 2 - top) % gap) + gap) % gap : gap / 2
      const ringCount = Math.max(1, this.rings)

      ctx.clearRect(0, 0, w, h)
      for (let y = startY; y < h; y += gap) {
        for (let x = startX; x < w; x += gap) {
          const gx = viewportMode ? x + left : x
          const gy = viewportMode ? y + top : y
          const d = Math.hypot(gx - cx, gy - cy)
          let i1 = 0
          let i2 = 0
          for (let k = 0; k < ringCount; k += 1) {
            const r = ((time / this.period + k / ringCount) % 1) * maxR
            const wave = Math.exp(-(((d - r) / this.waveWidth) ** 2)) * (1 - r / maxR)
            if (k % 2 === 0) i1 += wave
            else i2 += wave
          }
          for (const b of this.bursts) {
            const r = (time - b.t) * BURST_SPEED
            if (r < 0) continue
            const bx = b.x == null ? cx : b.x
            const by = b.y == null ? cy : b.y
            i1 += Math.exp(-(((Math.hypot(gx - bx, gy - by) - r) / 22) ** 2)) * Math.max(0, 1 - r / b.size) * b.power
          }
          const mouse = Math.exp(-((Math.hypot(gx - this.pointer.x, gy - this.pointer.y) / this.pointerRadius) ** 2)) * this.pointerStrength
          i1 = Math.min(1, i1 + mouse * 0.6)
          i2 = Math.min(1, i2 + mouse * 0.4)
          const intensity = Math.min(1, i1 + i2)
          const w1 = intensity > 0 ? i1 / (i1 + i2) : 0.5
          const tr = palA[0] * w1 + palB[0] * (1 - w1)
          const tg = palA[1] * w1 + palB[1] * (1 - w1)
          const tb = palA[2] * w1 + palB[2] * (1 - w1)
          const r = base[0] + (tr - base[0]) * intensity
          const g = base[1] + (tg - base[1]) * intensity
          const b = base[2] + (tb - base[2]) * intensity
          ctx.fillStyle = `rgba(${r | 0},${g | 0},${b | 0},${this.baseAlpha + intensity * alphaSpan})`
          ctx.beginPath()
          ctx.arc(x, y, 1 + intensity * this.dotScale, 0, Math.PI * 2)
          ctx.fill()
        }
      }
    }
  }
}
</script>

<style scoped>
.dot-stage {
  position: relative;
  overflow: hidden;
  isolation: isolate;
}
.dot-stage-canvas {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  z-index: var(--dot-stage-z, -2);
  pointer-events: none;
}
</style>
