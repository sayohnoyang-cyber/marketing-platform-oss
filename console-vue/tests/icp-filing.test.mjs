import test from 'node:test'
import assert from 'node:assert/strict'
import { ICP_FILING_NUMBER, ICP_FILING_URL, PUBLIC_SECURITY_FILING_NUMBER } from '../src/config/icp.mjs'
import { filingLinks } from '../src/lib/icpFiling.mjs'

test('ICP filing defaults to empty and hides footer links when unconfigured', () => {
  assert.equal(ICP_FILING_NUMBER, '')
  assert.equal(ICP_FILING_URL, 'https://beian.miit.gov.cn/')
  assert.equal(PUBLIC_SECURITY_FILING_NUMBER, '')
  assert.deepEqual(filingLinks({
    icpNumber: ICP_FILING_NUMBER,
    icpUrl: ICP_FILING_URL,
    publicSecurityNumber: PUBLIC_SECURITY_FILING_NUMBER
  }), [])
})

test('ICP config reads filing number from VITE_ICP_FILING environment variable', async () => {
  const prevIcp = process.env.VITE_ICP_FILING
  const prevSecurity = process.env.VITE_PUBLIC_SECURITY_FILING
  process.env.VITE_ICP_FILING = '京ICP备2026000001号-1'
  process.env.VITE_PUBLIC_SECURITY_FILING = '京公网安备11010502000001号'
  try {
    const mod = await import(`../src/config/icp.mjs?env-check=${Date.now()}`)
    assert.equal(mod.ICP_FILING_NUMBER, '京ICP备2026000001号-1')
    assert.equal(mod.PUBLIC_SECURITY_FILING_NUMBER, '京公网安备11010502000001号')
  } finally {
    if (prevIcp === undefined) delete process.env.VITE_ICP_FILING
    else process.env.VITE_ICP_FILING = prevIcp
    if (prevSecurity === undefined) delete process.env.VITE_PUBLIC_SECURITY_FILING
    else process.env.VITE_PUBLIC_SECURITY_FILING = prevSecurity
  }
})

test('configured ICP and public security filings render expected portal links', () => {
  assert.deepEqual(filingLinks({ icpNumber: '', publicSecurityNumber: '  ' }), [])
  assert.deepEqual(filingLinks({
    icpNumber: '京ICP备2026000001号-1',
    icpUrl: 'https://beian.miit.gov.cn/',
    publicSecurityNumber: '京公网安备11010502000001号'
  }), [
    { text: '京ICP备2026000001号-1', href: 'https://beian.miit.gov.cn/' },
    { text: '京公网安备11010502000001号', href: 'https://beian.mps.gov.cn/#/query/webSearch?code=11010502000001' }
  ])
})
