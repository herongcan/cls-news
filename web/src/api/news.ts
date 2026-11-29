import { request } from './http'
import type { AnalyzeResponse, NewsItem, NewsPage, StatusBody } from './types'

export function fetchStatus(waitLogin = true): Promise<StatusBody> {
  return request<StatusBody>('/api/status', { waitLogin })
}

export function fetchLatest(limit = 10): Promise<NewsPage> {
  return request<NewsPage>('/api/news', { query: { limit } })
}

export function fetchBefore(before: number, limit = 10): Promise<NewsPage> {
  return request<NewsPage>('/api/news', { query: { limit, before } })
}

export function fetchNewer(since: number, limit = 50): Promise<NewsPage> {
  return request<NewsPage>('/api/news', { query: { limit, since } })
}

export function searchNews(q: string, before = 0, limit = 10): Promise<NewsPage> {
  return request<NewsPage>('/api/news/search', { query: { q, limit, before } })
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
