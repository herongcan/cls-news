import { ApiError, request } from './http'
import { streamPost } from './sse'
import type {
  AnalyzeResponse,
  NewsItem,
  NewsPage,
  PageCursor,
  SemanticPage,
  StatusBody
} from './types'

export function fetchStatus(waitLogin = true): Promise<StatusBody> {
  return request<StatusBody>('/api/status', { waitLogin })
}

export function fetchLatest(limit = 10): Promise<NewsPage> {
  return request<NewsPage>('/api/news', { query: { limit } })
}

export function fetchBefore(c: PageCursor, limit = 10): Promise<NewsPage> {
  return request<NewsPage>('/api/news', { query: { limit, before: c.id, beforeTime: c.t } })
}

export function fetchNewer(since: number, limit = 50): Promise<NewsPage> {
  return request<NewsPage>('/api/news', { query: { limit, since } })
}

export function searchNews(q: string, c: PageCursor, limit = 10): Promise<NewsPage> {
  return request<NewsPage>('/api/news/search', {
    query: { q, limit, before: c.id, beforeTime: c.t }
  })
}

// 语义检索只返回一次性 top-k，没有游标可分页。20 秒超时是给 embedding 往返留的余量
export function semanticSearch(q: string, limit = 20): Promise<SemanticPage> {
  return request<SemanticPage>('/api/rag/search', {
    query: { q, mode: 'hybrid', limit },
    timeout: 20000
  })
}

export function fetchOne(id: number): Promise<NewsItem> {
  return request<NewsItem>('/api/news/' + id)
}

export function analyzeNews(id: number): Promise<AnalyzeResponse> {
  return request<AnalyzeResponse>('/api/news/' + id + '/analyze', {
    method: 'POST',
    timeout: 120000
  })
}

export interface AnalyzeStreamHooks {
  onDelta?: (chunk: string) => void
  onDone?: (res: AnalyzeResponse) => void
  onError?: (e: ApiError) => void
  onClose?: () => void
}

// 与 analyzeNews 同语义，多一路模型增量：onDelta 边生成边回调，onDone 给完整条目
export function analyzeNewsStream(id: number, hooks: AnalyzeStreamHooks): () => void {
  return streamPost(
    '/api/news/' + id + '/analyze/stream',
    {},
    {
      onDelta: hooks.onDelta,
      onDone: (d) => hooks.onDone?.(d as AnalyzeResponse),
      onError: hooks.onError,
      onClose: hooks.onClose
    }
  )
}
