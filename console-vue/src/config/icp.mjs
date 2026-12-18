// 站点页脚备案配置：从构建或运行环境变量读取，默认留空（无备案号时页脚自动隐藏）。
const nodeEnv = typeof process !== 'undefined' && process.env ? process.env : {}

const rawIcp = import.meta.env?.VITE_ICP_FILING ?? nodeEnv.VITE_ICP_FILING ?? ''
const rawIcpUrl = import.meta.env?.VITE_ICP_FILING_URL ?? nodeEnv.VITE_ICP_FILING_URL ?? ''
const rawSecurity = import.meta.env?.VITE_PUBLIC_SECURITY_FILING ?? nodeEnv.VITE_PUBLIC_SECURITY_FILING ?? ''

export const ICP_FILING_NUMBER = String(rawIcp).trim()
export const ICP_FILING_URL = String(rawIcpUrl).trim() || 'https://beian.miit.gov.cn/'
export const PUBLIC_SECURITY_FILING_NUMBER = String(rawSecurity).trim()
