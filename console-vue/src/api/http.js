import axios from 'axios'
import store from '@/store'
import router from '@/router'
import { safeReturn } from '@/views/login/returnTo'
import { normalizePublicLinks } from '@/lib/publicLink.mjs'

const http = axios.create({
  baseURL: '/api',
  timeout: 15000
})

// 并发 401 单飞锁：多个接口同时失效时仅触发一次清理与跳登录，避免路由竞争抖动
let isRedirecting401 = false

function isBinaryPayload(body) {
  return (typeof Blob !== 'undefined' && body instanceof Blob)
    || body instanceof ArrayBuffer
    || ArrayBuffer.isView(body)
}

http.interceptors.request.use((config) => {
  const token = store.state.token
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

http.interceptors.response.use(
  (response) => {
    const body = response.data
    // 二进制下载或流式响应原样返回，不做业务码校验和链接改写
    if (isBinaryPayload(body)) {
      return body
    }
    if (body && body.code && body.code !== '0') {
      return Promise.reject(body)
    }
    return normalizePublicLinks(body, import.meta.env.VITE_PUBLIC_SHORTLINK_ORIGIN || '')
  },
  (error) => {
    const status = error?.response?.status
    const body = error?.response?.data
    if (status === 401) {
      store.commit('clearSession')
      if (!isRedirecting401 && router.currentRoute.value.path !== '/login') {
        isRedirecting401 = true
        const back = safeReturn(router.currentRoute.value.fullPath)
        Promise.resolve(
          router.push({ path: '/login', query: back ? { expired: '1', return: back } : { expired: '1' } })
        ).finally(() => {
          isRedirecting401 = false
        })
      }
    }
    if (status === 403) {
      return Promise.reject({
        ...(body && typeof body === 'object' ? body : {}),
        status: 403,
        message: body?.message || '当前账号暂无权限访问该功能，请确认所属工作空间或角色权限'
      })
    }
    return Promise.reject(body || { message: '网络异常，请稍后重试' })
  }
)

export default http
