import http from './http'

export function register(payload) {
  return http.post('/identity/register', payload)
}

export function login(payload) {
  return http.post('/identity/login', payload)
}

export function logout() {
  return http.post('/identity/logout')
}

export function me() {
  return http.get('/identity/me')
}

export function changePassword(payload) {
  return http.post('/identity/password', payload)
}
