import { createStore } from 'vuex'

const TOKEN_KEY = 'marketing.token'
const PROFILE_KEY = 'marketing.profile'

function readJson(key) {
  try {
    return JSON.parse(localStorage.getItem(key) || 'null')
  } catch {
    return null
  }
}

// 记录单飞中的身份同步请求，避免路由并发触发重复拉取 /identity/me
let syncProfilePromise = null

const store = createStore({
  state() {
    return {
      token: localStorage.getItem(TOKEN_KEY) || '',
      profile: readJson(PROFILE_KEY),
      profileSynced: false,
      workspaceTitle: ''
    }
  },
  mutations: {
    setSession(state, payload) {
      state.token = payload.token
      state.profile = payload.profile
      state.profileSynced = true
      localStorage.setItem(TOKEN_KEY, payload.token)
      localStorage.setItem(PROFILE_KEY, JSON.stringify(payload.profile))
    },
    updateProfile(state, profile) {
      state.profile = profile ? { ...(state.profile || {}), ...profile } : null
      state.profileSynced = true
      if (state.profile) {
        localStorage.setItem(PROFILE_KEY, JSON.stringify(state.profile))
      } else {
        localStorage.removeItem(PROFILE_KEY)
      }
    },
    setWorkspaceTitle(state, title) {
      state.workspaceTitle = title || ''
    },
    clearSession(state) {
      state.token = ''
      state.profile = null
      state.profileSynced = false
      syncProfilePromise = null
      localStorage.removeItem(TOKEN_KEY)
      localStorage.removeItem(PROFILE_KEY)
    }
  },
  actions: {
    // 应用初始化或路由鉴权时同步一次服务端最新身份与商家状态，避免长期信任本地旧缓存
    async syncProfile({ state, commit }) {
      if (!state.token) return null
      if (state.profileSynced) return state.profile
      if (!syncProfilePromise) {
        syncProfilePromise = import('@/api/identity')
          .then(({ me }) => me())
          .then((response) => {
            if (state.token && response?.data) {
              commit('updateProfile', response.data)
            }
            return state.profile
          })
          .catch(() => state.profile)
          .finally(() => {
            syncProfilePromise = null
          })
      }
      return syncProfilePromise
    }
  }
})

export default store
