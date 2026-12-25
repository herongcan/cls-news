import { computed, ref } from 'vue'
import { ApiError, ensureAccessFresh } from '@/api/http'
import {
  analyzeNewsStream,
  fetchBefore,
  fetchLatest,
  fetchNewer,
  fetchOne,
  searchNews,
  semanticSearch
} from '@/api/news'
import type { AnalyzeResponse, NewsItem, PageCursor, SemanticHit, Stats } from '@/api/types'
import { useAuth } from '@/stores/auth'

const PAGE = 10
// 语义结果是一次性快照，没有游标可分页；20 条之后相似度排序已经没参考价值
const SEMANTIC_LIMIT = 20
// 余弦分界：达到它直接展开，低于它折叠。这是展示分档，不是过滤阈值——
// 后面那道 min-score=0.45 才是噪声底，被挡掉的条目再也拿不回来
const SEMANTIC_STRONG = 0.62
const POLL_INTERVAL = 3000
const POLL_MAX = 20
const REFRESH_MS = 30000
const REFRESH_LIMIT = 50
const REFRESH_ROUNDS = 5

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms))

export type FeedState = 'loading' | 'idle' | 'more' | 'end' | 'err' | 'empty'
export type SearchMode = 'keyword' | 'semantic'

function toNewsItem(h: SemanticHit): NewsItem {
  const sec = Math.floor(Date.parse(h.publishTime) / 1000)
  return {
    id: h.id,
    time: Number.isFinite(sec) ? sec : 0,
    title: h.title,
    text: h.snippet
  }
}

export function useNewsFeed() {
  const items = ref<NewsItem[]>([])
  // 语义模式下相关度偏低的那些：和 items 分开存，模板才能把两档分别渲染
  const weakItems = ref<NewsItem[]>([])
  const weakOpen = ref(false)
  const stats = ref<Stats | null>(null)
  const keyword = ref('')
  // 默认语义：整句提问比关键词好用得多。mode 只管「有搜索词时走哪条检索」，
  // 搜索框空着时无论 mode 是什么都走信息流——否则一进首页就被清空成「请输入问题」
  const mode = ref<SearchMode>('semantic')
  const loading = ref(false)
  const loadingMore = ref(false)
  const hasMore = ref(true)
  const error = ref('')
  const notice = ref('')
  const analyzing = ref<number[]>([])
  // 流式生成中的原始文本（按新闻 id）：页面从里面抠出 summary 边生成边显示
  const drafts = ref<Record<number, string>>({})
  const nextSince = ref(0)
  const matched = ref(0)
  let requestSeq = 0
  let timer: ReturnType<typeof setInterval> | null = null
  let visible = true
  let pulling = false

  // 游标是 (发布时间, id) 一对，和列表的排序键一致；只存 id 会跳过补采条目
  const cursor = ref<PageCursor>({ t: 0, id: 0 })

  const total = computed(() => items.value.length + weakItems.value.length)

  const state = computed<FeedState>(() => {
    if (loading.value) return 'loading'
    if (error.value) return 'err'
    if (loadingMore.value) return 'more'
    if (!total.value) return keyword.value ? 'empty' : hasMore.value ? 'loading' : 'empty'
    return hasMore.value ? 'idle' : 'end'
  })

  function isAnalyzing(id: number): boolean {
    return analyzing.value.indexOf(id) >= 0
  }

  function appendDraft(id: number, chunk: string): void {
    drafts.value = { ...drafts.value, [id]: (drafts.value[id] || '') + chunk }
  }

  function clearDraft(id: number): void {
    if (!(id in drafts.value)) return
    const next = { ...drafts.value }
    delete next[id]
    drafts.value = next
  }

  function patch(id: number, next: Partial<NewsItem>): void {
    // 折叠区里的条目也可能被点分析，两个列表都要找，否则按钮永远停在「分析中」
    for (const list of [items, weakItems]) {
      const i = list.value.findIndex((x) => x.id === id)
      if (i >= 0) list.value[i] = { ...list.value[i], ...next }
    }
  }

  function replace(item: NewsItem): void {
    for (const list of [items, weakItems]) {
      const i = list.value.findIndex((x) => x.id === item.id)
      if (i >= 0) list.value[i] = item
    }
  }

  async function reload(): Promise<void> {
    const my = ++requestSeq
    // 整页替换开始了，上一页的翻页结果已经作废：锁必须跟着放开。
    // 否则「翻页请求在路上时又搜了一次」会把 loadingMore 永久钉在 true，
    // 底部一直停在「加载更早的记录…」，连重新搜索都救不回来
    loadingMore.value = false
    loading.value = true
    error.value = ''
    try {
      if (mode.value === 'semantic' && keyword.value) {
        const res = await semanticSearch(keyword.value, SEMANTIC_LIMIT)
        if (my !== requestSeq) return
        // 分数得跟着条目一起带走：分成两档后还要在各档内部重排，只留 NewsItem 就排不了
        type Scored = { item: NewsItem; cos: number | null }
        const strong: Scored[] = []
        const weak: Scored[] = []
        for (const h of res.items) {
          // 只被关键词命中的条目没有余弦分，那是字面精确匹配，一律算高相关
          const cos = h.vectorScore ?? null
          const hit = cos == null || cos >= SEMANTIC_STRONG
          ;(hit ? strong : weak).push({ item: toNewsItem(h), cos })
        }
        // 档内按余弦降序：RRF 分数把两路名次揉在一起，纯关键词命中的精确匹配会被顶到
        // 语义更强的条目后面。没有余弦分的（字面命中）排最前——字面比「语义相近」更硬
        const rank = (s: Scored) => (s.cos == null ? 2 : s.cos)
        strong.sort((a, b) => rank(b) - rank(a))
        weak.sort((a, b) => rank(b) - rank(a))
        items.value = strong.map((s) => s.item)
        weakItems.value = weak.map((s) => s.item)
        weakOpen.value = false
        hasMore.value = false
        matched.value = strong.length + weak.length
        // 语义结果是另一条时间线，绝不能拿它推进 nextSince，否则信息流会以为这段已经看过
        notice.value = res.degraded ? res.note || '语义检索暂不可用，已退回关键词' : ''
        return
      }
      weakItems.value = []
      weakOpen.value = false
      const page = keyword.value
        ? await searchNews(keyword.value, { t: 0, id: 0 }, PAGE)
        : await fetchLatest(PAGE)
      if (my !== requestSeq) return
      items.value = page.items
      hasMore.value = page.hasMore
      // 换了一整页，游标跟着换：这里允许回退，因为列表已经被整体替换
      const tail = page.items[page.items.length - 1]
      cursor.value = tail ? { t: tail.time, id: tail.id } : { t: 0, id: 0 }
      // 只有信息流才推进增量游标。搜索结果是另一条时间线，拿它推进会让
      // 「搜索期间到达的新条目」在退出搜索后被当成已看过 —— 那正是另一条丢条路径。
      if (!keyword.value) {
        nextSince.value = page.nextSince ?? 0
      }
      matched.value = keyword.value ? page.total ?? page.items.length : 0
      // 搜索结果不带 stats：这时不能把顶栏清成 0，否则「已收录 0 条」会一直挂着
      if (page.stats) {
        stats.value = page.stats
        const auth = useAuth()
        if (auth.logged) auth.stats = page.stats
      }
    } catch (e) {
      if (my !== requestSeq) return
      error.value = e instanceof ApiError ? e.message : '加载失败'
    } finally {
      if (my === requestSeq) loading.value = false
    }
  }

  async function loadMore(): Promise<void> {
    // 语义结果没有下一页：翻到第 20 条之后相似度排序已经不可解释。
    // 只在真有搜索词时才算语义结果——空搜索框下是信息流，照样要能往下翻
    if (mode.value === 'semantic' && keyword.value) return
    if (loading.value || loadingMore.value || !hasMore.value) return
    const my = requestSeq
    loadingMore.value = true
    error.value = ''
    try {
      const page = keyword.value
        ? await searchNews(keyword.value, cursor.value, PAGE)
        : await fetchBefore(cursor.value, PAGE)
      if (my !== requestSeq) return
      const seen = new Set(items.value.map((x) => x.id))
      const fresh = page.items.filter((x) => !seen.has(x.id))
      items.value = items.value.concat(fresh)
      hasMore.value = page.hasMore
      // 整页都是已见过的：游标推进不到新位置，再翻还是这一页 —— 直接判定到底，
      // 否则用户会一直滚、一直请求同一批，看起来就是「加载不完」
      if (!fresh.length && page.items.length) hasMore.value = false
      // 只前进：插进来的条目（reveal）不进这个数，游标只认连续交付到哪
      const tail = page.items[page.items.length - 1]
      if (tail) cursor.value = { t: tail.time, id: tail.id }
    } catch (e) {
      if (my !== requestSeq) return
      error.value = e instanceof ApiError ? e.message : '加载失败'
    } finally {
      // 无条件收紧：requestSeq 变了说明这次结果已被丢弃（不能写进列表），
      // 但锁是本地状态，用 my === requestSeq 守着就会永久停在「加载更早」
      loadingMore.value = false
    }
  }

  async function search(kw: string, next: SearchMode = mode.value): Promise<void> {
    mode.value = next
    keyword.value = kw.trim()
    await reload()
  }

  async function reveal(id: number): Promise<'here' | 'added' | 'missing'> {
    // 搜索状态下列表只剩命中项。引用的语义是「这条在信息流里的位置」，
    // 所以先退出搜索再定位；留在搜索里补一条不匹配关键词的条目，看起来像搜错了。
    // 只清搜索词、不动 mode：默认是语义，把 tab 掰回关键词会让人以为点错了
    if (keyword.value) {
      keyword.value = ''
      await reload()
    }
    if (items.value.some((x) => x.id === id)) return 'here'
    try {
      const item = await fetchOne(id)
      // 按 id 降序插到正确位置。直接 push 会让它排到最旧那条之后，
      // 上下文全错 —— 用户会以为「这条是刚发的」。
      const at = items.value.findIndex((x) => x.id < item.id)
      if (at < 0) items.value = items.value.concat(item)
      else items.value = [...items.value.slice(0, at), item, ...items.value.slice(at)]
      return 'added'
    } catch {
      return 'missing'
    }
  }

  async function pullNewer(silent = true): Promise<void> {
    // 搜索模式下不插队：插进来的新条目不属于这次搜索，会让人以为关键词匹配错了
    // 语义结果同理：快照被实时流冲掉，用户看到的排序就和刚才的问题无关了。
    // 判据只认 keyword：默认语义下 mode 长期是 semantic，拿它当开关会让信息流永远不刷新
    if (keyword.value || loading.value || loadingMore.value) return
    if (!nextSince.value) return
    const my = requestSeq
    const seen = new Set(items.value.map((x) => x.id))
    // 跨轮收集，最后一次性反转：分轮反转会把轮次顺序也翻掉
    const fresh: NewsItem[] = []
    // 游标先记在局部变量里，等条目真的并进列表了再提交。
    // 边追边提交会留下一个更隐蔽的丢条口子：第三轮网络断了，
    // 游标已经推进到第二轮的末尾，而那一批还在 fresh 里没进列表 ——
    // 下次轮询从新游标开始，第二轮那批永远不会回来。
  let cursor = nextSince.value
  // 上一轮还在飞就跳过这一轮（网络慢、会话失效后在等重登时都会出现）。
  // 没有这个锁的话，定时器每 30 秒再叠一个上去，登录成功后一起唤醒，
  // 同一段数据会被并发拉好几遍。
  if (pulling) return
  pulling = true
  try {
    for (let round = 0; round < REFRESH_ROUNDS; round++) {
      const page = await fetchNewer(cursor, REFRESH_LIMIT)
      if (my !== requestSeq) return

        if (page.stats) {
          stats.value = page.stats
          const auth = useAuth()
          if (auth.logged) auth.stats = page.stats
        }

        // 后端没给 nextSince（老版本）时退回到本页最大 id：至少不比「全局 maxId」更差
        const last = page.nextSince ?? page.items.reduce((m, x) => Math.max(m, x.id), cursor)
        // 游标没有前进就停：要么真没新条目，要么后端没按契约回，继续追只是空转
        if (last <= cursor) break
        cursor = last

        for (const it of page.items) {
          if (seen.has(it.id)) continue
          seen.add(it.id)
          fresh.push(it)
        }
        if (!page.hasMore) break
      }
      if (cursor === nextSince.value) return
      nextSince.value = cursor
      if (!fresh.length) return
      // id 升序 → 反转成新的在上
      items.value = fresh.reverse().concat(items.value)
    } catch (e) {
      // 静默轮询失败不弹提示：网络抖一下就红字，比不刷新更烦人
      if (!silent) notice.value = e instanceof ApiError ? e.message : '刷新失败'
    } finally {
      pulling = false
    }
  }

  function start(): void {
    stop()
    timer = setInterval(() => {
      if (visible) void pullNewer()
    }, REFRESH_MS)
  }

  function stop(): void {
    if (timer) {
      clearInterval(timer)
      timer = null
    }
  }

  function setVisible(next: boolean): void {
    visible = next
    if (next) void pullNewer()
  }

  async function analyze(id: number): Promise<void> {
    if (isAnalyzing(id)) return
    notice.value = ''

    // 栏目导流（标题以【开头）正文是荐股话术，判它必然得出「利好某某板块」，纯属白花钱。
    // 这里先判一次是为了**不发这个请求**：省一次往返，也不会让按钮闪一下「分析中」。
    // 判据与后端 NewsClass.isPromo 是同一套，改一处必须同步另一处。
    // 后端那道拦截不能省 —— 它才是真正挡住钱的，这里只是体验优化。
    const known =
      items.value.find((x) => x.id === id) ?? weakItems.value.find((x) => x.id === id)
    const lead = known?.title || known?.text || ''
    if (lead.startsWith('【')) {
      notice.value = '该条是栏目导流（【…】开头），没有可分析的信息，建议直接看原文'
      return
    }

    analyzing.value = [...analyzing.value, id]
    // 乐观置为 analyzing：按钮立刻变「分析中」，否则点了没反应人会怀疑没点上
    patch(id, { analysisStatus: 'analyzing' })
    clearDraft(id)
    try {
      // 流式请求不经过 request() 的续期与重登流程，开流前自己把令牌补新
      await ensureAccessFresh()
      const res = await new Promise<AnalyzeResponse>((resolve, reject) => {
        analyzeNewsStream(id, {
          onDelta: (chunk) => appendDraft(id, chunk),
          onDone: (r) => resolve(r),
          onError: (e) => reject(e)
        })
      })
      replace(res.item)
      if (res.item.analysisStatus === 'analyzing') await poll(id)
      // 顺手刷一次顶栏的「今日调用」：等 30 秒的静默增量再更新，看起来像这次没记账
      const auth = useAuth()
      if (auth.logged) void auth.sync().catch(() => undefined)
    } catch (e) {
      // 400 是「这个请求本来就不该发」，不是失败：按钮要回到「分析」而不是变成「重试分析」，
      // 后者会让用户以为再点一次就能成，于是反复点、反复被拒。
      const rejected = e instanceof ApiError && e.status === 400
      patch(id, { analysisStatus: rejected ? 'pending' : 'failed' })
      notice.value = e instanceof ApiError ? e.message : '分析失败'
    } finally {
      clearDraft(id)
      analyzing.value = analyzing.value.filter((x) => x !== id)
    }
  }

  async function poll(id: number): Promise<void> {
    for (let i = 0; i < POLL_MAX; i++) {
      await sleep(POLL_INTERVAL)
      try {
        const item = await fetchOne(id)
        replace(item)
        if (item.analysisStatus !== 'analyzing') return
      } catch (e) {
        return
      }
    }
    patch(id, { analysisStatus: 'pending' })
    notice.value = '分析超时，稍后再试'
  }

  function toggleWeak(): void {
    weakOpen.value = !weakOpen.value
  }

  return {
    items,
    weakItems,
    weakOpen,
    toggleWeak,
    total,
    stats,
    keyword,
    mode,
    loading,
    loadingMore,
    hasMore,
    error,
    notice,
    analyzing,
    drafts,
    matched,
    nextSince,
    state,
    cursor,
    reload,
    loadMore,
    search,
    reveal,
    analyze,
    isAnalyzing,
    pullNewer,
    start,
    stop,
    setVisible
  }
}
