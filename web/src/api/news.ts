import { request } from './http'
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
