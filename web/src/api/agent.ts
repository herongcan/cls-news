import { request, ApiError } from './http'
import { streamPost } from './sse'

/**
 * 自由问答（/api/agent/*）的接口契约。
 *
 * <p>类型不放 {@code api/types.ts}：那个文件的抬头就写明"字段与 NewsView 一一对应"，
 * 而问答是另一套契约（正文 / 引用 / 多轮过程）。混在一起之后，改动时很难判断
 * "这个字段到底哪边在用"。
 */

/**
 * 「过程」里的一步：确定性数字，不是模型的思考。
 *
 * <p>{@code label} 与 {@code value} 都被后端压得很短（6 / 10 字），
 * 前端不截断 —— 截出来的半句比折行更难看。{@code hint} 另起一行小字。
 */
export interface AgentStep {
  /** think / tool / cite */
  k: string
  label: string
  value: string
  hint?: string | null
}

/** 自由提问的结果。自然语言 text + 引用 refs。 */
export interface ResearchResult {
  runId: string
  /**
   * 会话 id。第一次提问后端签发，之后每次追问都要带回去 —— 不带就是新会话，
   * 「那第二条呢」会失去指代对象。前端只管原样存、原样回传，不要自己造。
   */
  threadId?: string
  status: string
  /** 最终回答的正文，含 [[id]] 引用标记 */
  text: string
  /** 校验通过的新闻 id，前端据此把 [[id]] 做成可点 */
  refs: number[]
  steps?: AgentStep[]
  meta: {
    rounds?: number
    tokensIn?: number
    tokensOut?: number
    generatedAt?: number
    model?: string
  }
}

export interface ResearchStreamHooks {
  onOpen?: () => void
  /** 走完一步（含「检索 search_news」这类工具步骤） */
  onStep?: (s: AgentStep) => void
  /**
   * 正文增量（几个字）。逐段追加就是「逐字浮现」。
   *
   * <p><b>不要每来一段就写进响应式</b>：一次回答几百段，每段触发一次重渲染，
   * 小程序端 setData 会被打满。攒 30–50ms 再刷一次（见 AgentChat 的 flush）。
   */
  onDelta?: (chunk: string) => void
  onDone?: (r: ResearchResult) => void
  onError?: (e: ApiError) => void
  onClose?: () => void
}

/**
 * 自由提问：流式，过程（每一轮工具调用）一行行推回来。
 *
 * @param threadId 会话 id。首问传空串，之后传 {@link ResearchResult.threadId}。
 *                 后端拿它去捞这个会话的历史问答，拼进 system —— 这是「那第二条呢」
 *                 唯一能指代的依据
 */
export function agentResearchStream(
  question: string,
  threadId: string,
  hooks: ResearchStreamHooks
): () => void {
  return streamPost(
    '/api/agent/research/stream',
    { question, threadId: threadId || undefined },
    {
      onOpen: hooks.onOpen,
      onStep: (d) => hooks.onStep?.(d as AgentStep),
      onDelta: hooks.onDelta,
      onDone: (d) => hooks.onDone?.(d as ResearchResult),
      onError: hooks.onError,
      onClose: hooks.onClose
    }
  )
}

// ---------------------------------------------------------------- 历史会话

/**
 * 历史会话列表的一行。
 *
 * <p>标题用的是 <b>首问</b> 而不是最近一问：列表按「最近聊过」排序，但标注要回答
 * 「这个会话在聊什么」—— 拿最近一问当标题，一片「那第二条呢」谁也认不出是哪段对话。
 */
export interface ThreadSummary {
  threadId: string
  /** 首问原文；后端保证不是 null，取不到时是空串 */
  first: string
  /** 成功答出来的轮数（失败的轮不进历史） */
  turns: number
  /** 第一次提问的时间，epoch 秒 */
  startedAt: number
  /** 最近一次提问的时间，排序依据 */
  lastAt: number
}

/** 历史会话里的一条消息。 */
export interface ThreadMessage {
  role: 'user' | 'ai'
  /** ai 的正文含 [[id]] 标记，渲染时走和实时回答同一套 segs() */
  text: string
  /** 仅 ai 消息有：当时校验通过的引用 id */
  refs?: number[]
  at: number
}

/**
 * 历史会话列表。<b>纯读、0 token</b>，可以反复刷。
 *
 * @param limit 取最近多少条，后端会夹到 1–50
 */
export function agentThreads(limit = 20): Promise<{ items: ThreadSummary[] }> {
  return request<{ items: ThreadSummary[] }>('/api/agent/threads', { query: { limit } })
}

/**
 * 读回一个会话的全部轮次，按时间正序。
 *
 * <p>返回的是扁平消息（user / ai 交替），不含工具调用过程 —— 过程对「重读结论」
 * 没有价值，而它的体积是正文的好几倍。
 */
export function agentThreadMessages(
  threadId: string
): Promise<{ threadId: string; messages: ThreadMessage[] }> {
  return request<{ threadId: string; messages: ThreadMessage[] }>(
    '/api/agent/threads/' + encodeURIComponent(threadId)
  )
}
