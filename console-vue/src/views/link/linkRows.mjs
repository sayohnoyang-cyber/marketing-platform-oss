export function linkRows(records) {
  return records.map(row => {
    let url = row.fullShortUrl || ''
    if (row.kind === 'CHANNEL' && url) {
      // 防止单条异常格式短链触发 new URL 异常导致整页白屏，异常时安全降级拼接或保留原值
      try {
        const parsed = new URL(url)
        parsed.searchParams.set('c', row.source)
        url = parsed.toString()
      } catch {
        const sep = url.includes('?') ? '&' : '?'
        url = row.source ? `${url}${sep}c=${encodeURIComponent(row.source)}` : url
      }
    }
    return { ...row, key: row.entryKey, url,
      name: row.kind === 'MAIN' ? `${String(row.name || '').split(' · ')[0]} · 主链` : row.name,
      kind: { MAIN: '主链', CHANNEL: '渠道分支', PLAIN: '普通短链' }[row.kind],
      on: row.onFlag === true, effective: row.effectiveFlag === true }
  })
}
