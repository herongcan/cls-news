
import type { Role } from './types'

const KEY = 'cls.auth'
const LEGACY_KEY = 'cls.cred'
const USER_KEY = 'cls.lastUser'

export interface Tokens {
  user: string
  role: Role
  accessToken: string
  accessExpiresAt: number
  expiresIn: number
  refreshToken: string
  refreshExpiresAt: number
}

export interface LegacyBasic {
  u: string
  p: string
}

const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'

export function base64(input: string): string {
  let out = ''
  let i = 0
  while (i < input.length) {
    const c1 = input.charCodeAt(i++)
    const c2 = i < input.length ? input.charCodeAt(i++) : NaN
    const c3 = i < input.length ? input.charCodeAt(i++) : NaN

    out += B64[c1 >> 2]
    out += B64[((c1 & 3) << 4) | (isNaN(c2) ? 0 : c2 >> 4)]
    out += isNaN(c2) ? '=' : B64[((c2 & 15) << 2) | (isNaN(c3) ? 0 : c3 >> 6)]
    out += isNaN(c3) ? '=' : B64[c3 & 63]
  }
  return out
}

export function basicHeader(user: string, pass: string): string {
  return 'Basic ' + base64(user + ':' + pass)
}

let mem: Tokens | null = null

function readStorage(): Tokens | null {
  try {
    const raw = uni.getStorageSync(KEY)
    if (!raw) return null
    const t = typeof raw === 'string' ? (JSON.parse(raw) as Tokens) : (raw as Tokens)
    return isTokens(t) ? t : null
  } catch (e) {
    return null
  }
}

function writeStorage(t: Tokens): void {
  try {
    uni.setStorageSync(KEY, JSON.stringify(t))
  } catch (e) {
    // 存储满了 / 无痕模式下被禁用：内存那份还能撑完这个页面，不当错误抛
  }
}

export function isTokens(v: unknown): v is Tokens {
  if (!v || typeof v !== 'object') return false
  const t = v as Record<string, unknown>
  return (
    typeof t.accessToken === 'string' &&
    t.accessToken.length > 0 &&
    typeof t.refreshToken === 'string' &&
    t.refreshToken.length > 0 &&
    typeof t.accessExpiresAt === 'number' &&
    t.accessExpiresAt > 0
  )
}

export function readTokens(): Tokens | null {
  if (mem) {
    // 键被别的标签（或浏览器清理）删掉了：补回去。没有这一步，
    // 下一个请求就没有 Authorization，401 之后连 refresh 都没得用。
    if (!readStorage()) writeStorage(mem)
    return mem
  }
  const t = readStorage()
  if (t) mem = t
  return t
}

export function writeTokens(t: Tokens): void {
  mem = t
  writeStorage(t)
}

export function clearTokens(): void {
  mem = null
  try {
    uni.removeStorageSync(KEY)
  } catch (e) {
    // 同上：清不掉也要保证内存里那份没了，否则等于没登出
  }
}

export function rememberUser(user: string): void {
  try {
    uni.setStorageSync(USER_KEY, user)
  } catch (e) {
    // 存储满了/被禁用：不值得为这个打断登录
  }
}

export function readLastUser(): string {
  try {
    const v = uni.getStorageSync(USER_KEY)
    return typeof v === 'string' ? v : ''
  } catch (e) {
    return ''
  }
}

export function readLegacyBasic(): LegacyBasic | null {
  try {
    const raw = uni.getStorageSync(LEGACY_KEY)
    if (!raw) return null
    const c = JSON.parse(raw) as LegacyBasic
    return c && c.u ? c : null
  } catch (e) {
    return null
  }
}

export function clearLegacyBasic(): void {
  uni.removeStorageSync(LEGACY_KEY)
}
