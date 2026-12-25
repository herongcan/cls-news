import {
  basicHeader,
  clearTokens,
  isTokens,
  readTokens,
  writeTokens,
  type Tokens
} from './credentials'

const BASE = ''

export class ApiError extends Error {
  status: number

  code: string

  constructor(message: string, status = 0, code = '') {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
  }
}

type Query = Record<string, string | number | boolean | undefined>

export type AuthMode = 'auto' | 'none' | { basic: { u: string; p: string } }

function qs(query?: Query): string {
  if (!query) return ''
  const parts: string[] = []
  for (const k of Object.keys(query)) {
    const v = query[k]
    if (v === undefined || v === '') continue
    parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(String(v)))
  }
  return parts.length ? '?' + parts.join('&') : ''
}

// Spring 的默认错误体里 error 是 "SERVICE_UNAVAILABLE" 这类状态码字面量，
// 真正的原因是 message。只认 error 会把它显示成「503 SERVICE_UNAVAILABLE」。
function isStatusToken(v: string): boolean {
  if (/^[A-Z0-9_ ]{6,}$/.test(v)) return true
  return /^(bad request|unauthorized|forbidden|not found|conflict|too many requests|internal server error|service unavailable)$/i.test(
    v,
  )
}

function pickMessage(data: unknown, status: number): string {
  if (typeof data === 'string' && data.trim()) return data.trim()
  if (data && typeof data === 'object') {
    const body = data as Record<string, unknown>
    for (const key of ['message', 'msg', 'error']) {
      const v = body[key]
      if (typeof v === 'string' && v.trim() && !isStatusToken(v.trim())) return v.trim()
    }
  }
  if (status === 401) return '登录已过期，请重新登录'
  if (status === 403) return '当前账号没有这个权限'
  if (status === 404) return '接口不存在'
  if (status === 429) return '登录尝试过于频繁，请稍后再试'
  return '请求失败（HTTP ' + status + '）'
}

function pickCode(data: unknown): string {
  if (data && typeof data === 'object') {
    const v = (data as Record<string, unknown>).code
    if (typeof v === 'string' && v.trim()) return v.trim()
  }
  return ''
}

interface RequestInit {
  method?: 'GET' | 'POST'
  query?: Query
  body?: Record<string, unknown>
  timeout?: number
  auth?: AuthMode
  waitLogin?: boolean
}

function authHeader(mode: AuthMode = 'auto'): string | null {
  if (mode === 'none') return null
  if (typeof mode === 'object') return basicHeader(mode.basic.u, mode.basic.p)
  const t = readTokens()
  return t ? 'Bearer ' + t.accessToken : null
}

function send<T>(path: string, init: RequestInit): Promise<T> {
  const header: Record<string, string> = { 'Content-Type': 'application/json' }
  const auth = authHeader(init.auth)
  if (auth) header.Authorization = auth

  return new Promise<T>((resolve, reject) => {
    uni.request({
      url: BASE + path + qs(init.query),
      method: init.method ?? 'GET',
      header,
      ...(init.body === undefined ? {} : { data: init.body }),
      timeout: init.timeout ?? 15000,
      success: (res) => {
        const status = res.statusCode ?? 0
        if (status >= 200 && status < 300) {
          resolve(res.data as T)
        } else {
          reject(new ApiError(pickMessage(res.data, status), status, pickCode(res.data)))
        }
      },
      fail: (err) => {
        reject(new ApiError(err.errMsg || '连不上服务器', 0))
      }
    })
  })
}

let refreshing: Promise<RefreshResult> | null = null

type RefreshResult = 'ok' | 'dead' | 'transient'

function tryRefresh(): Promise<RefreshResult> {
  if (refreshing) return refreshing
  const t = readTokens()
  if (!t) return Promise.resolve('dead')

  const p = send<Tokens>('/api/auth/refresh', {
    method: 'POST',
    body: { refreshToken: t.refreshToken },
    auth: 'none',
    timeout: 8000
  })
    .then((next) => {
      // 形状不对就不写，见 isTokens 上的说明：写坏比不写更糟
      if (!isTokens(next)) return 'transient' as const
      writeTokens(next)
      return 'ok' as const
    })
    .catch((e) => {
      // 只有 401 才算「会话真的没了」。其余（0=网络层、5xx、超时）都当临时故障
      return e instanceof ApiError && e.status === 401 ? ('dead' as const) : ('transient' as const)
    })
    .finally(() => {
      refreshing = null
    })

  refreshing = p
  return p
}

// 流式请求绕过 request() 的自动续期：开流前先补一次，避免拿着将要过期的令牌被 401 挡在门外
export async function ensureAccessFresh(): Promise<void> {
  const t = readTokens()
  if (t && t.accessExpiresAt - Date.now() < 30_000) {
    await tryRefresh()
  }
}

const LOGIN_WAIT_MS = 120_000

type SessionLostHandler = () => void

let sessionLostHandler: SessionLostHandler | null = null
let lostNotified = false

interface Waiter {
  resolve: () => void
  reject: (e: unknown) => void
}

let waiter: Waiter | null = null
let waiting: Promise<void> | null = null

export function setSessionLostHandler(fn: SessionLostHandler | null): void {
  sessionLostHandler = fn
}

export function resumeAfterLogin(): void {
  lostNotified = false
  const w = waiter
  waiter = null
  waiting = null
  w?.resolve()
}

export function abortWaitingLogin(): void {
  lostNotified = false
  const w = waiter
  waiter = null
  waiting = null
  w?.reject(new ApiError('登录已过期，请重新登录', 401))
}

function notifySessionLost(): void {
  if (lostNotified) return
  lostNotified = true
  try {
    sessionLostHandler?.()
  } catch (e) {
    // 界面回调出错不能反过来把请求链带崩
  }
}

function waitForLogin(): Promise<void> {
  if (waiting) return waiting
  waiting = new Promise<void>((resolve, reject) => {
    const timer = setTimeout(() => {
      waiter = null
      waiting = null
      reject(new ApiError('登录已过期，请重新登录', 401))
    }, LOGIN_WAIT_MS)
    waiter = {
      resolve: () => {
        clearTimeout(timer)
        resolve()
      },
      reject: (e) => {
        clearTimeout(timer)
        reject(e)
      }
    }
  })
  return waiting
}

export function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  return requestInner<T>(path, init, false)
}

async function requestInner<T>(path: string, init: RequestInit, retried: boolean): Promise<T> {
  const mode = init.auth ?? 'auto'

  // 距过期不到 30 秒就先续一次：省掉「必然 401 → 刷新 → 重放」这个来回。
  // 用 30 秒而不是 0，是因为按 0 判断时请求在路上就已经过期了，白跑一趟。
  if (mode === 'auto' && !retried) {
    const t = readTokens()
    if (t && t.accessExpiresAt - Date.now() < 30_000) {
      await tryRefresh()
    }
  }

  // 记下这次真正带出去的凭证。401 之后如果它变了，说明另一个标签已经刷新成功并写入，
  // 那这次 401 只是「我来晚了」，不该把自己连带登出。
  const sent = mode === 'auto' ? authHeader('auto') : null

  try {
    return await send<T>(path, init)
  } catch (e) {
    const expired = e instanceof ApiError && e.status === 401
    if (!expired || retried || mode !== 'auto') throw e

    // 这次带出去的压根不是令牌（本地那份被另一个标签/浏览器清理删掉过）。
    // 现在手里有就说明只是「发得太早」，直接重放，别当成会话失效。
    if (!sent && readTokens()) return requestInner<T>(path, init, true)

    const r = await tryRefresh()
    if (r === 'ok') return requestInner<T>(path, init, true)

    // 超时/断网/5xx：凭证还是好的，这次按失败返回就行。
    // 清掉本地凭证是最糟的处理 —— 用户只是网差了一秒，回来却要重输密码。
    if (r === 'transient') throw e

    const fresh = authHeader('auto')
    if (fresh && fresh !== sent) {
      return requestInner<T>(path, init, true)
    }

    // refresh 也被服务端明确拒了：7 天到期、被登出，或者服务端换了数据库。
    // 清掉本地凭证，让界面弹出重登浮层；请求先挂住，登录成功后原地重放 ——
    // 这样列表、滚动位置都还在，用户不用重新找刚才看到哪一条。
    clearTokens()
    if (init.waitLogin === false) throw e
    notifySessionLost()
    try {
      await waitForLogin()
    } catch {
      throw e
    }
    return requestInner<T>(path, init, true)
  }
}

export function requestToken(user: string, pass: string): Promise<Tokens> {
  return request<Tokens>('/api/auth/token', {
    method: 'POST',
    auth: { basic: { u: user, p: pass } },
    timeout: 12000
  })
}

export function revokeSession(refreshToken: string): Promise<unknown> {
  return request('/api/auth/logout', {
    method: 'POST',
    body: { refreshToken },
    auth: 'none',
    timeout: 8000
  })
}
