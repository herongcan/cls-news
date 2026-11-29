
export type Sentiment = 'bullish' | 'bearish' | 'neutral'

export type AnalysisStatus = 'pending' | 'analyzing' | 'failed' | 'done' | string

export interface StockRef {
  name?: string
  code?: string
}

export interface AnalysisStock extends StockRef {
  market?: string
  impact?: Sentiment
  reason?: string
}

export interface Analysis {
  sentiment?: Sentiment
  confidence?: number
  summary?: string
  sectors?: string[]
  stocks?: AnalysisStock[]
  inference?: string
}

export interface NewsItem {
  id: number
  time: number
  level?: string
  title?: string
  text?: string
  url?: string
  stocks?: StockRef[]
  analysis?: Analysis | null
  analysisStatus?: AnalysisStatus
  board?: string | null
}

export interface Stats {
  total: number
  pending: number
  visitToday?: number
  visitTotal?: number
  analyzedToday?: number
  analysisCap?: number
  analysisCapped?: boolean
  source?: string
  intervalMs?: number
  lastRunAt?: number
  lastFetched?: number
  lastInserted?: number
  lastError?: string
  runs?: number
  fulltext?: boolean
  analysisEnabled?: boolean
  analysisAuto?: boolean
  analysisProvider?: string
  analysisModel?: string
}

export interface NewsPage {
  items: NewsItem[]
  nextSince?: number
  hasMore: boolean
  maxId: number
  serverTime: number
  total?: number
  stats?: Stats
}

export type Role = 'rw' | 'ro' | 'guest'

export interface StatusBody extends Stats {
  role: Role
}

export interface AnalyzeResponse {
  item: NewsItem
  cached: boolean
}
