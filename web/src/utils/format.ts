import type { Sentiment } from '@/api/types'

const pad = (n: number) => (n < 10 ? '0' + n : String(n))

export interface Stamp {
  hm: string
  day: string
  today: boolean
}

export function stamp(sec: number): Stamp {
  const d = new Date(sec * 1000)
  const now = new Date()
  const today =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate()
  return {
    hm: pad(d.getHours()) + ':' + pad(d.getMinutes()),
    day: pad(d.getMonth() + 1) + '-' + pad(d.getDate()),
    today
  }
}

export function stampShort(sec: number): string {
  const s = stamp(sec)
  return s.today ? s.hm : s.day + ' ' + s.hm
}

export interface Segment {
  t: string
  hit: boolean
}

export function splitByKeyword(text: string, keyword: string): Segment[] {
  const kw = (keyword || '').trim()
  if (!kw) return [{ t: text, hit: false }]

  const lowerText = text.toLowerCase()
  const lowerKw = kw.toLowerCase()
  const out: Segment[] = []
  let from = 0

  for (;;) {
    const at = lowerText.indexOf(lowerKw, from)
    if (at < 0) break
    if (at > from) out.push({ t: text.slice(from, at), hit: false })
    out.push({ t: text.slice(at, at + kw.length), hit: true })
    from = at + kw.length
    if (from >= text.length) break
  }
  if (from < text.length) out.push({ t: text.slice(from), hit: false })
  return out.length ? out : [{ t: text, hit: false }]
}

export function sentimentLabel(s?: Sentiment): string {
  if (s === 'bullish') return '利好'
  if (s === 'bearish') return '利空'
  return '中性'
}

export function sentimentClass(s?: Sentiment): string {
  if (s === 'bullish') return 'up'
  if (s === 'bearish') return 'down'
  return 'flat'
}

export function percent(v?: number): string {
  return typeof v === 'number' ? ' ' + Math.round(v * 100) + '%' : ''
}

export function quoteUrl(code?: string): string {
  return code && /^(sh|sz|bj)\d{6}$/.test(code)
    ? 'https://quote.eastmoney.com/' + code + '.html'
    : ''
}
