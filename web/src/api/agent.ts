import { request, ApiError } from './http'
import { streamPost } from './sse'

export interface AgentStep {
  k: string
  label: string
  value: string
  hint?: string | null
}

export interface ResearchResult {
  runId: string
  threadId?: string
  status: string
  text: string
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
  onStep?: (s: AgentStep) => void
  onDelta?: (chunk: string) => void
  onDone?: (r: ResearchResult) => void
  onError?: (e: ApiError) => void
  onClose?: () => void
}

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

export interface ThreadSummary {
  threadId: string
  first: string
  turns: number
  startedAt: number
  lastAt: number
}

export interface ThreadMessage {
  role: 'user' | 'ai'
  text: string
  refs?: number[]
  at: number
}

export function agentThreads(limit = 20): Promise<{ items: ThreadSummary[] }> {
  return request<{ items: ThreadSummary[] }>('/api/agent/threads', { query: { limit } })
}

export function agentThreadMessages(
  threadId: string
): Promise<{ threadId: string; messages: ThreadMessage[] }> {
  return request<{ threadId: string; messages: ThreadMessage[] }>(
    '/api/agent/threads/' + encodeURIComponent(threadId)
  )
}
