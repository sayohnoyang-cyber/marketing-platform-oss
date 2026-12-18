import { createStore } from 'vuex'

const TOKEN_KEY = 'marketing.token'
const PROFILE_KEY = 'marketing.profile'

function sanitizeProfile(profile) {
  if (!profile || typeof profile !== 'object') return null
  const { token: _ignored, ...rest } = profile
  return rest
}

function readProfile() {
  try {
    const parsed = JSON.parse(localStorage.getItem(PROFILE_KEY) || 'null')
    if (!parsed || typeof parsed !== 'object') return null
    const clean = sanitizeProfile(parsed)
    // 清理历史版本遗留在 profile 中的明文 token，确保仅 marketing.token 保存一份
    if (Object.prototype.hasOwnProperty.call(parsed, 'token')) {
      localStorage.setItem(PROFILE_KEY, JSON.stringify(clean))
    }
    return clean
  } catch {
    return null
  }
}

const store = createStore({
  state() {
    return {
      token: localStorage.getItem(TOKEN_KEY) || '',
      profile: readProfile(),
      profileSynced: false,
      workspaceTitle: ''
    }
  },
  mutations: {
    setSession(state, payload) {
      const cleanProfile = sanitizeProfile(payload.profile)
      state.token = payload.token
      state.profile = cleanProfile
      state.profileSynced = true
      localStorage.setItem(TOKEN_KEY, payload.token)
      if (cleanProfile) {
        localStorage.setItem(PROFILE_KEY, JSON.stringify(cleanProfile))
      } else {
        localStorage.removeItem(PROFILE_KEY)
      }
    },
    setProfile(state, profile) {
      const cleanProfile = sanitizeProfile(profile)
      state.profile = cleanProfile
      state.profileSynced = true
      if (cleanProfile) {
        localStorage.setItem(PROFILE_KEY, JSON.stringify(cleanProfile))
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
      localStorage.removeItem(TOKEN_KEY)
      localStorage.removeItem(PROFILE_KEY)
    }
  }
})

export default store
