import http from './http'

export async function listAllTemplates() {
  const records = []
  for (let page = 1; ; page++) {
    const response = await http.get('/merchant/offer-plans', { params: { page, size: 100 } })
    const batch = response.data?.records || []
    records.push(...batch)
    if (!batch.length || (response.data?.total != null && records.length >= Number(response.data.total)) || batch.length < 100) break
  }
  return { data: { records } }
}

export function createTemplate(payload) {
  return http.post('/merchant/offer-plans', payload)
}

export function terminateTemplate(id) {
  return http.post(`/merchant/offer-plans/${id}/terminate`)
}

export function increaseStock(id, count) {
  return http.post(`/merchant/offer-plans/${id}/stock`, { count })
}

export function reviseTemplate(id, payload) {
  return http.put(`/merchant/offer-plans/${id}`, payload)
}

export function listMyCoupons(page = 1) {
  return http.get('/user/vouchers', { params: { page, size: 20 } })
}

export function couponSettlements(id) {
  return http.get(`/user/vouchers/${id}/redemptions`)
}

export function cancelCoupon(id, orderNo) {
  return http.post(`/user/vouchers/${id}/void`, { orderNo })
}

export function getMerchantVoucher(code) {
  return http.get(`/merchant/vouchers/${encodeURIComponent(code)}`)
}

export function quoteMerchantVoucher(id, payload) {
  return http.post(`/merchant/vouchers/${id}/quote`, payload)
}

export function redeemMerchantVoucher(id, payload) {
  return http.post(`/merchant/vouchers/${id}/redeem`, payload)
}

export function completeMerchantVoucher(id, payload) {
  return http.post(`/merchant/vouchers/${id}/complete`, payload)
}

export function refundMerchantVoucher(id, payload) {
  return http.post(`/merchant/vouchers/${id}/refund`, payload)
}

export function listMerchantRedemptions(params) {
  return http.get('/merchant/vouchers/redemptions', { params })
}

export function claimActivityCouponAsync(activityId, planId, requestId, credential) {
  return http.post(`/user/activities/${activityId}/claims/async`, { planId, requestId, credential })
}

export function getActivityClaimStatus(activityId, requestId, planId) {
  return http.get(`/user/activities/${activityId}/claims/${encodeURIComponent(requestId)}`, { params: { planId } })
}
