
import { request } from '@/api/http'

const KEY = 'cls.vid'

let reported = false

function newId(): string {
  const c = typeof globalThis === 'undefined' ? undefined : (globalThis as { crypto?: Crypto }).crypto
  if (c && typeof c.getRandomValues === 'function') {
    const buf = new Uint8Array(16)
    c.getRandomValues(buf)
    return Array.from(buf, (b) => b.toString(16).padStart(2, '0')).join('')
  }
  let s = ''
  for (let i = 0; i < 32; i++) s += Math.floor(Math.random() * 16).toString(16)
  return s
}

function visitId(): string {
  try {
    const cached = uni.getStorageSync(KEY)
    if (typeof cached === 'string' && /^[0-9a-f]{8,64}$/.test(cached)) return cached
    const id = newId()
    uni.setStorageSync(KEY, id)
    return id
  } catch (e) {
    // 无痕模式 / 存储被禁用：不报错，服务端会按 IP 兜底去重
    return ''
  }
}

export function pingVisit(): void {
  if (reported) return
  reported = true
  const vid = visitId()
  if (!vid) return
  request<unknown>('/api/visit/ping', { method: 'POST', body: { vid } }).catch(() => undefined)
}
