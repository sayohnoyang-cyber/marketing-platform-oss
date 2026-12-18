import http from './http'

export function createLink(payload) {
  return http.post('/merchant/links', payload)
}

export function updateLink(id, payload) {
  return http.put(`/merchant/links/${id}`, payload)
}

export function listLinkDirectory(params) {
  return http.get('/merchant/link-directory', { params })
}

export function activityOptions(params) {
  return http.get('/merchant/link-directory/activities', { params })
}

export function activitySpotlight() {
  return http.get('/merchant/link-directory/spotlight')
}
