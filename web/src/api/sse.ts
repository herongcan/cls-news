import { ApiError } from './http'
import { readTokens } from './credentials'

export type SseEvent = 'open' | 'step' | 'reasoning' | 'delta' | 'done' | 'error'

export interface StreamHandlers {
  onOpen?: () => void
  onStep?: (data: unknown) => void
  onReasoning?: (chunk: string) => void
  onDelta?: (chunk: string) => void
  onDone?: (data: unknown) => void
  onError?: (e: ApiError) => void
  onClose?: () => void
}

interface Frame {
  event: string
  data: string
}

export function utf8Stream(): (bytes: Uint8Array) => string {
  let pending: number[] = []

  return function decode(bytes: Uint8Array): string {
    const all = pending.length ? pending.concat(Array.from(bytes)) : Array.from(bytes)
    pending = []

    let out = ''
    let i = 0
    while (i < all.length) {
      const b = all[i]
      let need = 0
      let cp = 0

      if (b < 0x80) {
        out += String.fromCharCode(b)
        i += 1
        continue
      } else if ((b & 0xe0) === 0xc0) {
        need = 2
        cp = b & 0x1f
      } else if ((b & 0xf0) === 0xe0) {
        need = 3
        cp = b & 0x0f
      } else if ((b & 0xf8) === 0xf0) {
        need = 4
        cp = b & 0x07
      } else {
        // 0x80~0xbf 是续字节却出现在这里，或者 0xf8+ 是非法首字节：跳过，别把整条流带崩
        i += 1
        continue
      }

      if (i + need > all.length) {
        // 不完整的尾巴：留到下一批。留着而不是丢弃，否则这个字永远缺一块
        pending = all.slice(i)
        break
      }
      for (let k = 1; k < need; k += 1) {
        cp = (cp << 6) | (all[i + k] & 0x3f)
      }
      out += String.fromCodePoint(cp)
      i += need
    }
    return out
  }
}

export function splitFrames(buf: string): { frames: Frame[]; rest: string } {
  // 规范允许 CRLF。统一成 LF 再切，否则 "data: x\r\n\r\n" 里找不到 "\n\n"
  let text = buf.replace(/\r\n/g, '\n')
  const frames: Frame[] = []

  let at = text.indexOf('\n\n')
  while (at >= 0) {
    const raw = text.slice(0, at)
    text = text.slice(at + 2)
    const f = parseFrame(raw)
    if (f) frames.push(f)
    at = text.indexOf('\n\n')
  }
  return { frames, rest: text }
}

function parseFrame(raw: string): Frame | null {
  let event = 'message'
  const data: string[] = []

  for (const line of raw.split('\n')) {
    if (!line || line.startsWith(':')) continue
    const colon = line.indexOf(':')
    const field = colon < 0 ? line : line.slice(0, colon)
    let value = colon < 0 ? '' : line.slice(colon + 1)
    if (value.startsWith(' ')) value = value.slice(1)
    if (field === 'event') event = value
    else if (field === 'data') data.push(value)
  }

  // 只有注释的块（心跳）在这里被丢掉
  if (!data.length) return null
  return { event, data: data.join('\n') }
}

function authHeaders(): Record<string, string> {
  const header: Record<string, string> = { 'Content-Type': 'application/json' }
  const t = readTokens()
  if (t) header.Authorization = 'Bearer ' + t.accessToken
  return header
}

function dispatch(f: Frame, h: StreamHandlers): void {
  // delta / reasoning 的载荷是「一段文本」，历史上出现过两种形态，两种都得认：
  //   1) 服务端把 String 直接写进 data → 这里是<b>裸文本</b>，JSON.parse 会抛；
  //   2) 包成 {"t": "..."} → 正常 JSON。
  // 只在第 2 种形态下工作过的代码，会把所有中文帧当坏帧丢掉，而 JSON.parse("127")
  // 恰好合法 → 只剩纯数字帧能活下来，界面就变成「先冒一串数字」。
  if (f.event === 'delta' || f.event === 'reasoning') {
    const text = chunkOf(f.data)
    if (f.event === 'delta') h.onDelta?.(text)
    else h.onReasoning?.(text)
    return
  }

  let body: unknown = null
  try {
    body = JSON.parse(f.data)
  } catch {
    return
  }
  if (f.event === 'open') h.onOpen?.()
  else if (f.event === 'step') h.onStep?.(body)
  else if (f.event === 'done') h.onDone?.(body)
  else if (f.event === 'error') {
    const e = body as { code?: string; error?: string }
    h.onError?.(new ApiError(e.error || '生成失败', 502, e.code || ''))
  }
}

function chunkOf(raw: string): string {
  const s = raw.trim()
  // 裸文本通常不以 { 或 " 开头，先走快路径，省掉几百次 JSON.parse
  if (!s.startsWith('{') && !s.startsWith('"')) return raw
  try {
    const v: unknown = JSON.parse(s)
    if (typeof v === 'string') return v
    if (v && typeof v === 'object' && typeof (v as { t?: unknown }).t === 'string') {
      return (v as { t: string }).t
    }
  } catch {
  }
  return raw
}

function errorFromBody(status: number, text: string): ApiError {
  try {
    const j = JSON.parse(text) as { error?: string; message?: string; code?: string }
    return new ApiError(j.error || j.message || '请求失败（HTTP ' + status + '）', status, j.code || '')
  } catch {
    return new ApiError(text?.trim() || '请求失败（HTTP ' + status + '）', status)
  }
}

export function streamPost(
  path: string,
  body: Record<string, unknown>,
  handlers: StreamHandlers
): () => void {
  const header = authHeaders()
  let aborted = false
  let settled = false

  const finish = (): void => {
    if (settled) return
    settled = true
    handlers.onClose?.()
  }

  const fail = (e: ApiError): void => {
    if (settled || aborted) return
    settled = true
    handlers.onError?.(e)
    handlers.onClose?.()
  }

  const consume = (text: string, rest: { value: string }): void => {
    const r = splitFrames(rest.value + text)
    rest.value = r.rest
    for (const f of r.frames) {
      if (settled) return
      dispatch(f, handlers)
      if (f.event === 'done' || f.event === 'error') {
        // 服务端在 done 之后还会 complete，前端不必等 EOF：先收尾，剩下的字节没有意义。
        // 必须在这里直接走 finish()，而不是只把 settled 置 true 等外层再收 ——
        // finish() 的第一行就是 if(settled) return，晚一步它就会把 onClose 吞掉，
        // 结果 busy 永远停在「生成中」（2026-11-28 真机卡死就是这条）
        finish()
      }
    }
  }

  // #ifdef H5
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), 180_000)

  fetch(path, {
    method: 'POST',
    headers: header,
    body: JSON.stringify(body),
    signal: ctrl.signal
  })
    .then((res) => {
      if (!res.ok) {
        return res.text().then((t) => {
          clearTimeout(timer)
          fail(errorFromBody(res.status, t))
        })
      }
      const reader = res.body?.getReader()
      if (!reader) {
        clearTimeout(timer)
        fail(new ApiError('这个浏览器不支持流式读取', 0))
        return undefined
      }
      const decode = utf8Stream()
      const rest = { value: '' }

      const pump = (): Promise<void> => reader.read().then(({ done, value }) => {
        if (aborted) return
        if (done) {
          if (!settled) fail(new ApiError('连接中断，没等到结果', 0))
          else finish()
          return
        }
        consume(decode(value), rest)
        if (settled) {
          // 收到 done 就主动收线：不读的话这个 reader 会一直挂着
          reader.cancel().catch(() => undefined)
          finish()
          return
        }
        return pump()
      })

      return pump()
    })
    .catch((e) => {
      if (aborted) return
      fail(e?.name === 'AbortError' ? new ApiError('等了太久，已中断', 0) : new ApiError('连不上服务器', 0))
    })
    .finally(() => clearTimeout(timer))

  return () => {
    aborted = true
    clearTimeout(timer)
    ctrl.abort()
    finish()
  }
  // #endif

  // #ifdef MP-WEIXIN
  const decode = utf8Stream()
  const rest = { value: '' }

  // enableChunked 与 onChunkReceived 是微信独有的能力，uni.request 没有等价物，
  // 所以这里必须直接拿 wx。@dcloudio/types 不给它类型（那是 uni 的命名空间），
  // 于是显式写一份最小接口 —— 比 any 好在"用错的字段会当场报错"，而不是运行时才发现
  const wxApi = (globalThis as unknown as { wx?: MpWx }).wx as MpWx | undefined
  if (!wxApi) {
    fail(new ApiError('当前环境不支持流式请求', 0))
    return () => undefined
  }
  // 判空之后再断一次。看着多余，但 H5 与小程序两段代码在 type-check 时是共存的
  // （条件编译只在构建期剥离），这边不收窄的话 tsc 会在下一行报 "possibly undefined"
  const mp = wxApi as MpWx

  const task = mp.request({
    url: path,
    method: 'POST',
    header,
    data: body,
    // 不开 chunked 的话 onChunkReceived 永远不触发，拿到的是"整个响应"，
    // 等于退回同步请求 —— 而且是静默退回，看不出来
    enableChunked: true,
    responseType: 'arraybuffer',
    success: (res) => {
      const status = res.statusCode || 0
      if (status >= 400) {
        fail(errorFromBody(status, textOf(res.data)))
        return
      }
      // 正常路径的收尾放在 done 事件里；这里兜住"流结束了但没收到 done"
      if (!settled) {
        fail(new ApiError('连接中断，没等到结果', 0))
      }
    },
    fail: (e) => {
      if (aborted) return
      fail(new ApiError(e.errMsg || '连不上服务器', 0))
    }
  })

  task.onChunkReceived((chunk) => {
    if (settled || aborted) return
    consume(decode(new Uint8Array(chunk.data)), rest)
    if (settled) {
      // 已经拿到结论，主动断开：不 abort 的话这条连接会挂到服务端超时
      task.abort()
      finish()
    }
  })

  return () => {
    aborted = true
    try {
      task.abort()
    } catch {
    }
    finish()
  }
  // #endif
}

function textOf(raw: unknown): string {
  if (typeof raw === 'string') return raw
  if (raw instanceof ArrayBuffer) return utf8Stream()(new Uint8Array(raw))
  return ''
}

interface MpRequestTask {
  onChunkReceived: (cb: (chunk: { data: ArrayBuffer }) => void) => void
  abort: () => void
}

interface MpWx {
  request: (opts: {
    url: string
    method: string
    header: Record<string, string>
    data: Record<string, unknown>
    enableChunked: boolean
    responseType: 'arraybuffer'
    success: (res: { statusCode?: number; data?: unknown }) => void
    fail: (e: { errMsg?: string }) => void
  }) => MpRequestTask
}
