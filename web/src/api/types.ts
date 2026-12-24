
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

// 服务端的读模型是 read/NewsView.java，这里只是它在前端的镜像：
// 字段名、顺序、可空性都必须对得上。改一边不跟另一边，
// NewsViewContractTest 会直接红（它会读这个文件的源码比对字段）。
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
  // 游客 AI 总开关：false 时游客的分析与自由问答入口都要藏掉
  guestAiEnabled?: boolean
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

// 翻历史/翻搜索结果的游标是 (发布时间, id) 一对。只传 id 时，补采条目
// （id 大、发布时间早）会落在游标后面被整段跳过 —— 列表看着「到底了」其实还有
export interface PageCursor {
  t: number
  id: number
}

export type Role = 'rw' | 'ro' | 'guest'

export interface StatusBody extends Stats {
  role: Role
}

export interface AnalyzeResponse {
  item: NewsItem
  cached: boolean
}

export interface SemanticHit {
  id: number
  title: string
  publishTime: string
  snippet: string
  score: number
  // 原始余弦，只有向量路召回的条目才有；hybrid 的 score 是 RRF 融合分，判相关度不能用它
  vectorScore?: number | null
  keywordRank?: number | null
  vectorRank?: number | null
}

export interface SemanticPage {
  items: SemanticHit[]
  degraded?: boolean
  note?: string
}
