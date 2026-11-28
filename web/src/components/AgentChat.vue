<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { agentResearchStream, agentThreadMessages, agentThreads } from '@/api/agent'
import type { AgentStep, ThreadSummary } from '@/api/agent'
import type { ApiError } from '@/api/http'

/**
 * 自由问答聊天窗口。
 *
 * <p>交互是「输入问题 → 逐轮工具检索 → 一段带引用的回答」，与单条分析那种
 * 「按钮 → 一次结论」不同。流式走 {@code sse.ts}，事件是
 * open / step / delta / done / error。
 */
const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{ close: []; pick: [id: number] }>()

/** 一条消息：用户问题或 AI 回答。 */
interface ChatMsg {
  role: 'user' | 'ai'
  text: string
  /** ai 消息：校验通过的引用 id；user 消息恒为空 */
  refs: number[]
  /** ai 消息：这一轮的工具调用过程（生成中实时更新） */
  steps: AgentStep[]
  /** 是否还在生成中（AI 气泡显示「思考中」动画） */
  running: boolean
  /**
   * 正在流式到达的正文草稿。
   *
   * <p><b>单独一个字段，不和 {@link text} 混用</b>：text 是「已经确定的最终答案」，
   * 只有 done 才写；draft 是还在往里灌的增量，随时可能被丢弃 —— 模型边写边决定
   * 「还是再查一次」时，这一轮的草稿就作废了（见 onStep 里清空它的原因）。
   * 混用一个字段的话，作废的那半句会留在气泡里，看起来像是回答被截断了。
   */
  draft: string
  /**
   * 过程是否折起来。
   *
   * <p>生成中必须是展开的 —— 那几行是「它在动」的唯一证据；答完就该折起来 ——
   * 结论才是用户要的东西，过程只在对账时才看。所以 done 的时候置 true，
   * 点那一行可以再展开。
   */
  folded: boolean
  /** 这一次总共等了多久（秒）。折叠行上要写，光写「4 步」用户不知道贵在哪 */
  secs: number
}

const messages = ref<ChatMsg[]>([])
const input = ref('')
const busy = ref(false)
const liveSteps = ref<AgentStep[]>([])
const scrollTop = ref(0)

/** 生成中已等待的秒数。模型一轮就要几秒，没有这个数字，「在跑」和「死了」长得一模一样 */
const waited = ref(0)
let ticker: ReturnType<typeof setInterval> | null = null

/**
 * 当前会话 id，空串表示还没开始（首问后由后端签发）。
 *
 * <p>它只活在组件里：浮层关掉重建就是新会话。这是有意的 —— 聊完一轮话题再开，
 * 带着三个月前的上下文提问，指代会指向用户早就忘了的东西。
 */
const threadId = ref('')

/**
 * 历史会话抽屉。
 *
 * <p>数据全在库里（{@code agent_run} 每轮都有 answer_json），这个抽屉只是把它读回来 ——
 * 关掉浮层就丢正文这件事，到这里才算有解。
 */
const showHistory = ref(false)
const threads = ref<ThreadSummary[]>([])
const histLoading = ref(false)
const histError = ref('')

let stopStream: (() => void) | null = null

function clearTicker(): void {
  if (ticker) {
    clearInterval(ticker)
    ticker = null
  }
}

function close(): void {
  stopStream?.()
  stopStream = null
  clearTicker()
  // 抽屉是面板内的临时层，面板关掉它自然也该收 —— 不然下次打开会先看到上次的历史
  showHistory.value = false
  emit('close')
}

/**
 * 桌面端 Esc。
 *
 * <p>遮罩改成 `pointer-events: none`（背景列表要能滑、能点）之后，「点空白处关闭」
 * 就没有了，键盘成了唯一的快捷出口 —— 少这一个，用户会觉得面板关不掉。
 *
 * <p>抽屉开着时 Esc 先关抽屉：它盖住了整个面板，此时按 Esc 却把面板一起关掉，
 * 用户会以为自己丢掉了一层上下文。
 */
function onKey(e: KeyboardEvent): void {
  if (e.key !== 'Escape' || !props.open) return
  if (showHistory.value) {
    showHistory.value = false
    return
  }
  close()
}

onMounted(() => {
  // #ifdef H5
  window.addEventListener('keydown', onKey)
  // #endif
})

/**
 * 往 AI 气泡里写东西。
 *
 * <p><b>必须按索引重新取一次，不能闭包持有 push 进去的那个对象。</b>
 * {@code messages} 是 ref，数组里的元素是被 reactive 包过的代理；而 push 时的局部变量
 * 指向的是原始对象。改原始对象的属性<b>不会</b>触发视图更新 —— 界面上就永远停在
 * 「思考中」，看起来像卡死（2026-11-28 真机就是这个）。所以每次写都走
 * {@code messages.value[idx]}，拿到的是代理，改它才算数。
 */
function patchMsg(idx: number, patch: Partial<ChatMsg>): void {
  const m = messages.value[idx]
  if (m) Object.assign(m, patch)
}

function pushStep(s: AgentStep): void {
  // 这里一律追加，不做「同 k 覆盖」：research 的 tool 步骤每轮都换一个工具，k 却都是
  // "tool" —— 按 k 覆盖的话，四次检索只会剩最后一次，过程像是只查了一次。
  liveSteps.value.push(s)
}

function toggleFold(idx: number): void {
  const m = messages.value[idx]
  if (m) m.folded = !m.folded
}

/**
 * 折叠行上的一句话摘要。
 *
 * <p>不是把步骤名拼一遍（折起来又列一遍等于没折），只留三个「这次干了多少活」的数字：
 * 模型跑了几轮、查了几次库、最后引了几条。加上总耗时，用户能自己对上「为什么这题慢」。
 */
function summaryOf(m: ChatMsg): string {
  const rounds = m.steps.filter((s) => s.k === 'think').length
  const tools = m.steps.filter((s) => s.k === 'tool').length
  const cite = m.steps.find((s) => s.k === 'cite')
  // 「剔掉 1 个」时 hint 才是有效数，优先取 hint
  const refs = m.refs.length || Number(((cite?.hint || cite?.value || '').match(/\d+/))?.[0] ?? 0)
  const parts = [`分析 ${rounds} 轮`]
  if (tools) parts.push(`检索 ${tools} 次`)
  if (refs) parts.push(`引用 ${refs} 条`)
  if (m.secs) parts.push(`${m.secs}s`)
  return parts.join(' · ')
}

function send(): void {
  const q = input.value.trim()
  if (!q || busy.value) return
  input.value = ''
  messages.value.push({ role: 'user', text: q, draft: '', refs: [], steps: [], running: false, folded: false, secs: 0 })

  // AI 气泡占位：生成中实时往里填步骤
  messages.value.push({ role: 'ai', text: '', draft: '', refs: [], steps: [], running: true, folded: false, secs: 0 })
  const aiIdx = messages.value.length - 1
  liveSteps.value = []
  busy.value = true
  waited.value = 0

  // ---- 正文增量：攒 40ms 再刷一次界面 ----
  //
  // 模型一次回答会推几百帧，每帧 2–5 个字。直接一帧一 patch，小程序端等于几百次
  // setData，滚动会一顿一顿的；攒成 40ms 一批（约 25 帧/秒），肉眼看就是连续吐字。
  let buf = ''
  let flushTimer: ReturnType<typeof setTimeout> | null = null
  const flushDraft = (): void => {
    flushTimer = null
    if (!buf) return
    const m = messages.value[aiIdx]
    if (!m) {
      buf = ''
      return
    }
    // 直接改代理上的字段（不是闭包里的原对象），才会触发渲染
    m.draft += buf
    buf = ''
    scrollToBottom()
  }
  const stopFlush = (): void => {
    if (flushTimer) {
      clearTimeout(flushTimer)
      flushTimer = null
    }
    buf = ''
  }
  const onDelta = (chunk: string): void => {
    buf += chunk
    if (!flushTimer) flushTimer = setTimeout(flushDraft, 40)
  }

  clearTicker()
  ticker = setInterval(() => {
    waited.value += 1
  }, 1000)

  stopStream = agentResearchStream(q, threadId.value, {
    onOpen: () => {
      scrollToBottom()
    },
    onStep: (s) => {
      pushStep(s)
      // 新的一步开始 = 上一轮的草稿作废。
      //
      // 为什么会有草稿却进入新的一步：模型偶尔边写正文边决定再查一次，那一轮的
      // content 会被编排层丢掉（它要的是 tool_calls）。草稿不清，气泡里就会留半句话，
      // 下一轮再从中间接着写，看起来像回答断了又接上。step 只会在轮与轮之间出现，
      // 正文轮中间不会有 step，所以这条规则不会误杀正在流的回答。
      if (messages.value[aiIdx]?.draft) {
        stopFlush()
        patchMsg(aiIdx, { draft: '' })
      }
      patchMsg(aiIdx, { steps: [...liveSteps.value] })
      scrollToBottom()
    },
    onDelta,
    onDone: (r) => {
      clearTicker()
      stopFlush()
      // 会话 id 由后端签发：首问回来这里存下，之后的追问都带上，才有跨轮的指代。
      // 只信后端给的 —— 前端自己造 id 会在「清空重来」时和后端的记录对不上。
      if (r.threadId) threadId.value = r.threadId
      patchMsg(aiIdx, {
        text: r.text || '',
        draft: '',
        refs: r.refs || [],
        steps: [...liveSteps.value],
        running: false,
        // 答完就折：过程是给「对账」用的，不该一直占着正文下面的位置
        folded: true,
        secs: waited.value
      })
      liveSteps.value = []
      busy.value = false
      scrollToBottom()
    },
    onError: (e: ApiError) => {
      clearTicker()
      stopFlush()
      patchMsg(aiIdx, {
        text: e.message || '生成失败，稍后再试',
        draft: '',
        steps: [...liveSteps.value],
        running: false,
        folded: true,
        secs: waited.value
      })
      liveSteps.value = []
      busy.value = false
      scrollToBottom()
    },
    onClose: () => {
      stopStream = null
      // 流结束了却还在 running：说明既没 done 也没 error（连接被中间层掐断之类）。
      // 不收这个尾，气泡会永远停在「思考中」，用户只能关窗重来。
      const m = messages.value[aiIdx]
      if (m?.running) {
        clearTicker()
        // 已经流出来半段：留着比丢掉好 —— 用户至少能看到已经说到了哪，而不是整条白发
        const half = (m.draft || '').trim()
        stopFlush()
        patchMsg(aiIdx, {
          text: half ? half + '\n\n（回答没写完，连接断了，再发一次试试）' : '连接断了，没等到回答。再点一次发送试试。',
          draft: '',
          running: false,
          folded: true,
          secs: waited.value
        })
        busy.value = false
      }
    }
  })
  scrollToBottom()
}

function scrollToBottom(): void {
  nextTick(() => {
    // scroll-top 只在值变化时才生效，固定给 999999 从第二次起就滚不动了
    scrollTop.value += 100000
  })
}

// ---------------------------------------------------------------- 历史会话（Step 4a）

/**
 * 请求序号，只用来丢弃过期响应。
 *
 * <p>抽屉里有两类异步：列表和详情。用户点开一条详情、又立刻返回列表刷新时，
 * 先发的详情请求可能后到，把刚刷出来的列表状态覆盖成「一条会话的消息」。
 * 一个自增序号就够了，不需要 AbortController（请求本身很便宜，没必要取消）。
 */
let histSeq = 0

async function loadThreads(): Promise<void> {
  const me = ++histSeq
  histLoading.value = true
  histError.value = ''
  try {
    const r = await agentThreads(20)
    if (me !== histSeq) return
    threads.value = r.items || []
  } catch (e) {
    if (me !== histSeq) return
    threads.value = []
    histError.value = (e as ApiError).message || '历史加载失败'
  } finally {
    if (me === histSeq) histLoading.value = false
  }
}

/**
 * 打开历史。
 *
 * <p><b>生成中也允许打开</b>（只是不能切进去）：等一次回答要十几秒，这期间想翻一下
 * 「上次问过什么」是很自然的事。整个禁掉的话，按钮点了没反应，像是坏了。
 */
function openHistory(): void {
  showHistory.value = true
  void loadThreads()
}

/**
 * 把某个历史会话还原成聊天记录。
 *
 * <p>还原后 {@code threadId} 一起接上，所以可以直接接着问「那第三条呢」——
 * 历史引用的 id 也在那一轮的 answer_json 里，后端按 thread_id 重新捞，白名单不用前端补。
 */
async function openThread(t: ThreadSummary): Promise<void> {
  if (busy.value) return
  const me = ++histSeq
  histLoading.value = true
  histError.value = ''
  try {
    const r = await agentThreadMessages(t.threadId)
    if (me !== histSeq) return
    messages.value = (r.messages || []).map((m) => ({
      role: m.role,
      text: m.text,
      draft: '',
      refs: m.refs || [],
      // 历史没有过程数据（接口刻意不下发）：空数组 + folded=true，
      // 渲染出来就是一条干净的结论，不会出现「0 轮 · 0 次」的假摘要
      steps: [],
      running: false,
      folded: true,
      secs: 0
    }))
    threadId.value = r.threadId
    showHistory.value = false
    scrollToBottom()
  } catch (e) {
    if (me !== histSeq) return
    histError.value = (e as ApiError).message || '这条记录读不出来'
  } finally {
    if (me === histSeq) histLoading.value = false
  }
}

/** 开一个新话题。回看过历史之后需要一个出口，否则新问题会接着上一段会话追问。 */
function newThread(): void {
  if (busy.value) return
  messages.value = []
  threadId.value = ''
  input.value = ''
  showHistory.value = false
}

/** 列表右侧的时间：今天只给时分，跨天给「月-日」。年份不显示 —— 一年前的会话不该还留在列表里。 */
function whenOf(sec: number): string {
  if (!sec) return ''
  const d = new Date(sec * 1000)
  const pad = (n: number): string => (n < 10 ? '0' + n : String(n))
  if (d.toDateString() === new Date().toDateString()) {
    return `${pad(d.getHours())}:${pad(d.getMinutes())}`
  }
  return `${d.getMonth() + 1}-${pad(d.getDate())}`
}

/**
 * 把 AI 正文拆成「普通文本 / 加粗段 / 引用段」。
 *
 * <p>模型的回答带两种标记：{@code **小标题**} 和 {@code [[id]]}。不解析的话，
 * 用户看到的是原样的星号和双中括号 —— 这不是"朴素"，是没做完。
 * 两处标记用一次扫描搞定，避免先替加粗再替引用时不慎把 id 里的数字当文本切走。
 */
interface Seg {
  text: string
  ref?: number
  bold?: boolean
}
function segs(t: string): Seg[] {
  const out: Seg[] = []
  const re = /\[\[(\d+)\]\]|\*\*([^*]+)\*\*/g
  let last = 0
  let m: RegExpExecArray | null
  while ((m = re.exec(t)) !== null) {
    if (m.index > last) out.push({ text: t.slice(last, m.index) })
    if (m[1] !== undefined) out.push({ text: '', ref: Number(m[1]) })
    else out.push({ text: m[2], bold: true })
    last = m.index + m[0].length
  }
  if (last < t.length) out.push({ text: t.slice(last) })
  if (out.length === 0) out.push({ text: t })
  return out
}
</script>

<template>
  <!-- 遮罩层不接点击：背景的新闻列表要能照常滑、照常点开条目 -->
  <view v-if="open" class="mask">
    <view class="chat" @tap.stop>
      <view class="grab" />

      <!-- 头部：标题 + 历史入口 + 关闭按钮 -->
      <view class="head">
        <view class="hl">
          <text class="st">自由提问</text>
          <text class="smeta">基于库里电报，带引用回答</text>
        </view>
        <view class="hr">
          <view class="hist" @tap="openHistory">历史</view>
          <view class="close" aria-label="关闭" @tap="close">×</view>
        </view>
      </view>

      <!-- 消息流 -->
      <scroll-view class="body" scroll-y :scroll-top="scrollTop" :scroll-into-view="'chat-bottom'">
        <view v-if="!messages.length" class="empty">
          <text class="empty-t">问问最近的市场动态</text>
          <text class="empty-d">例如「最近英伟达有什么消息」「半导体板块最近怎么了」</text>
        </view>

        <view v-for="(m, i) in messages" :key="i" class="msg" :class="m.role">
          <view class="bubble">
            <!-- AI 回复：正文 + 引用；引用做成可点 -->
            <template v-if="m.role === 'ai'">
              <!-- 还没等到第一段正文：只显示秒表。这一段就是「模型在 prefill」的沉默期 -->
              <text v-if="m.running && !m.text && !m.draft" class="thinking">
                {{ m.steps.length ? '正在准备回答' : '正在思考' }} {{ waited }}s
              </text>
              <!-- 正文正在流：草稿按原样显示（含 ** 与 [[id]] 标记），后面的方块是光标。
                   不在这里解析标记 —— 半截的 "**标" 或 "[[12" 解析出来会闪一下又变样 -->
              <text v-else-if="!m.text" class="txt">{{ m.draft }}<text class="caret">▍</text></text>
              <text v-else class="txt">
                <text v-for="(s, j) in segs(m.text)" :key="j">
                  <!-- 模型写的是 [[id]]（双括号是给解析器认的定界符），人看的是 [id]。
                       这里必须只加一层：原来照抄成 [[1201]]，正文里就多出一串括号 -->
                  <text v-if="s.ref !== undefined" class="ref" @tap="emit('pick', s.ref!)">[{{ s.ref }}]</text>
                  <text v-else-if="s.bold" class="bold">{{ s.text }}</text>
                  <text v-else>{{ s.text }}</text>
                </text>
              </text>
              <!-- 工具调用过程：每一条都是「已经完成的动作」，所以一律打勾；
                   「现在在等模型」由上面的秒表那行承担，不在这里再标一个进行中。
                   答完自动折成一行摘要（分析几轮 / 检索几次 / 引用几条 / 耗时），点一下展开 -->
              <view v-if="m.steps.length" class="steps">
                <view class="fold" @tap="toggleFold(i)">
                  <text class="fold-ic">{{ m.folded ? '▸' : '▾' }}</text>
                  <text class="fold-t">{{ summaryOf(m) }}</text>
                </view>
                <view v-if="!m.folded" class="step-list">
                  <view v-for="(s, j) in m.steps" :key="j" class="step">
                    <text class="step-ic">✓</text>
                    <text class="step-l">{{ s.label }}</text>
                    <text class="step-v">{{ s.value }}</text>
                  </view>
                </view>
              </view>
            </template>
            <!-- 用户消息：纯文本 -->
            <template v-else>
              <text class="txt">{{ m.text }}</text>
            </template>
          </view>
        </view>

        <view id="chat-bottom" class="anchor" />
      </scroll-view>

      <!-- 输入区 -->
      <view class="foot">
        <input
          v-model="input"
          class="inp"
          placeholder="输入问题，例如「英伟达最近怎么了」"
          confirm-type="send"
          :disabled="busy"
          @confirm="send"
        />
        <view class="send" :class="{ busy }" @tap="send">
          <text v-if="busy" class="send-spin" />
          <text v-else>↑</text>
        </view>
      </view>

      <!-- 历史会话抽屉：盖住整个面板。
           它是「选择层」而不是并排的第二栏 —— 手机宽度下并排会把两边都挤成一条缝，
           而这个动作本来就是「先挑一段，再回来接着聊」，串行比并排贴合意图。 -->
      <view v-if="showHistory" class="drawer" @tap.stop>
        <view class="d-head">
          <text class="d-title">历史提问</text>
          <view class="d-acts">
            <view class="d-btn" @tap="newThread">＋ 新对话</view>
            <view class="d-btn ghost" @tap="showHistory = false">返回</view>
          </view>
        </view>

        <scroll-view class="d-body" scroll-y>
          <view v-if="histLoading" class="d-hint">加载中…</view>
          <view v-else-if="histError" class="d-hint bad">{{ histError }}</view>
          <view v-else-if="!threads.length" class="d-hint">
            还没有历史提问。问过的每一次都会留在这里。
          </view>
          <view
            v-for="t in threads"
            :key="t.threadId"
            class="d-row"
            :class="{ on: t.threadId === threadId }"
            @tap="openThread(t)"
          >
            <text class="d-q">{{ t.first || '（没有标题）' }}</text>
            <view class="d-meta">
              <text class="d-turns">{{ t.turns }} 轮</text>
              <text class="d-time">{{ whenOf(t.lastAt) }}</text>
            </view>
          </view>
        </scroll-view>
      </view>
    </view>
  </view>
</template>

<style scoped>
/*
 * 遮罩层不再承担「压暗背景」的职责：它只是一块用来定位面板的透明容器。
 *
 * pointer-events: none 是关键 —— 背景的新闻列表要能照常滚动、照常点开条目。
 * 代价是「点空白处关闭」这个手势没了（点在外面的任何一下都要穿透给列表），
 * 所以关闭只剩两个入口：右上角的 ×，和桌面端的 Esc。
 */
.mask {
  position: fixed;
  inset: 0;
  z-index: 80;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  background: transparent;
  pointer-events: none;
}

.chat {
  width: 100%;
  max-width: 560px;
  height: 86vh;
  /* width:100% + 左右各 20px 内边距：不写 border-box 的话，元素实际宽 100%+40，
     在 414 宽的手机上右侧会有 40px 被裁掉（历史抽屉的「返回」按钮正好落在那 40px 里） */
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  /* 玻璃本体：半透明底色 + 背景模糊。blur 只作用于面板「背后」的东西，
     面板里的文字仍然是清晰的一层，可读性由这里的 0.52 底噪承担 */
  background: var(--glass);
  -webkit-backdrop-filter: blur(16px) saturate(160%);
  backdrop-filter: blur(16px) saturate(160%);
  /* 只有 1px 的高光边 + 顶部一道内阴影，毛玻璃的「厚度」全靠这两笔，
     换成实线边框立刻就没有玻璃感了 */
  border: 0.5px solid var(--glass-line);
  border-bottom: none;
  border-radius: 16px 16px 0 0;
  padding: 6px 20px calc(10px + env(safe-area-inset-bottom));
  box-shadow: var(--glass-shadow), inset 0 1px 0 rgba(255, 255, 255, 0.07);
  animation: rise 0.22s ease-out;
  /* 面板自己要把事件收回来，否则里面的滚动和点击会一起穿透到背景列表 */
  pointer-events: auto;
  /* 历史抽屉用 absolute 盖在面板上，定位基准必须是面板本身而不是视口 */
  position: relative;
}
@keyframes rise {
  from { transform: translateY(14px); opacity: 0.6; }
  to { transform: translateY(0); opacity: 1; }
}

/*
 * 小程序端没有 backdrop-filter，半透明底色会让正文糊在新闻列表上。
 * 这里退回接近不透明的实底 —— 玻璃是 H5 的增强，不是两端都必须的行为。
 */
/* #ifndef H5 */
.chat {
  background: rgba(16, 18, 22, 0.95);
}
.theme-light .chat {
  background: rgba(255, 255, 255, 0.97);
}
/* #endif */

/* 桌面端（≥768px）：右侧悬浮面板 */
@media (min-width: 768px) {
  .mask {
    align-items: stretch;
    justify-content: flex-end;
    padding: 12px;
  }
  .chat {
    width: 360px;
    max-width: none;
    height: 100%;
    border-radius: 16px;
    /* 桌面端四边都收边：它是浮在页面右侧的一块玻璃卡，不是贴底抽屉 */
    border: 0.5px solid var(--glass-line);
    padding: 16px 20px calc(16px + env(safe-area-inset-bottom));
    animation: slideIn 0.22s ease-out;
  }
  .grab { display: none; }
}
@keyframes slideIn {
  from { transform: translateX(18px); opacity: 0.6; }
  to { transform: translateX(0); opacity: 1; }
}

.grab {
  width: 34px;
  height: 3px;
  border-radius: 2px;
  /* 用文字色 + 低透明度而不是固定灰：两种主题下都刚好「比边线明显一点」 */
  background: var(--text);
  opacity: 0.18;
  margin: 4px auto 10px;
  flex: none;
}

/* ---------- 头部 ---------- */
.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex: none;
  padding-bottom: 10px;
  border-bottom: 0.5px solid var(--glass-line);
}
.hl { flex: 1; min-width: 0; }
.st {
  display: block;
  font-size: 15px;
  font-weight: 500;
  letter-spacing: 0.2px;
}
.smeta {
  display: block;
  margin-top: 2px;
  font-size: 11.5px;
  color: var(--dim);
}
.close {
  flex: none;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  border: 1px solid var(--glass-line);
  background: var(--glass-well);
  color: var(--muted);
  font-size: 16px;
  line-height: 24px;
  text-align: center;
  cursor: pointer;
  user-select: none;
}

/* 历史入口。做成和 × 同高的胶囊，两个一起构成右上角的操作组 ——
   单独放一个纯文字链接会显得像副标题，点不点得到看不出来。 */
.hr {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}
.hist {
  height: 26px;
  line-height: 24px;
  padding: 0 11px;
  border-radius: 13px;
  border: 1px solid var(--glass-line);
  background: var(--glass-well);
  color: var(--muted);
  font-size: 12px;
  cursor: pointer;
  user-select: none;
}

/* ---------------------------------------------------------------- 历史抽屉 */
/*
 * 盖满整个面板（含输入框）：这个动作的语义是「先挑一段，再回来接着聊」，
 * 串行比并排更贴合意图。手机宽度下并排会把两侧都挤成一条缝。
 *
 * 底色用 --glass-solid 而不是 --glass：列表要一行行扫，背景新闻标题在字里行间
 * 晃会明显更累眼。blur 保留，是为了让边缘还透着一点「玻璃」而不是一块实心板。
 */
.drawer {
  position: absolute;
  inset: 0;
  z-index: 6;
  display: flex;
  flex-direction: column;
  border-radius: 16px 16px 0 0;
  box-sizing: border-box;
  /* 绝对定位的包含块是 padding box，所以 inset:0 会盖住面板的内边距区。
     不补这 20px，列表文字会贴着屏幕边，和面板其它部分的缩进对不上 */
  padding: 6px 20px 0;
  background: var(--glass-solid);
  -webkit-backdrop-filter: blur(24px) saturate(150%);
  backdrop-filter: blur(24px) saturate(150%);
}
.d-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex: none;
  padding: 8px 0 10px;
  border-bottom: 0.5px solid var(--glass-line);
}
.d-title {
  font-size: 14px;
  font-weight: 500;
  letter-spacing: 0.2px;
}
.d-acts {
  display: flex;
  gap: 8px;
}
.d-btn {
  height: 26px;
  line-height: 24px;
  padding: 0 10px;
  border-radius: 13px;
  border: 1px solid var(--glass-line);
  background: var(--glass-well);
  color: var(--text);
  font-size: 12px;
  cursor: pointer;
  user-select: none;
}
.d-btn.ghost {
  color: var(--muted);
}
/* height: 0 + flex: 1 是 scroll-view 在 flex 列里拿到确定高度的写法：
   只写 flex: 1 时，小程序端算不出可滚区域，列表会撑到面板外面去 */
.d-body {
  flex: 1;
  height: 0;
  padding-top: 2px;
}
.d-hint {
  display: block;
  padding: 30px 12px;
  text-align: center;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--dim);
}
.d-hint.bad {
  color: var(--up);
}
.d-row {
  padding: 11px 2px;
  border-bottom: 0.5px solid var(--glass-line);
  cursor: pointer;
}
/* 当前会话：一道竖线而不是整行高亮。列表里最多只有一条是「当前」，
   整行变色会把它的视觉权重抬到和标题同级 */
.d-row.on {
  box-shadow: inset 2px 0 0 var(--amber);
  padding-left: 10px;
}
.d-q {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  font-size: 13.5px;
  line-height: 1.5;
  color: var(--text);
}
.d-meta {
  display: flex;
  gap: 10px;
  margin-top: 4px;
}
.d-turns,
.d-time {
  font-size: 11px;
  color: var(--dim);
}

/* ---------- 消息流 ---------- */
.body {
  flex: 1;
  min-height: 0;
  padding: 12px 0;
}
.empty {
  padding: 40px 12px;
  text-align: center;
}
.empty-t {
  display: block;
  font-size: 14px;
  color: var(--muted);
}
.empty-d {
  display: block;
  margin-top: 6px;
  font-size: 12px;
  color: var(--dim);
}

.msg {
  display: flex;
  margin-bottom: 12px;
}
.msg.user {
  justify-content: flex-end;
}
.msg.ai {
  justify-content: flex-start;
}
.bubble {
  max-width: 82%;
  padding: 9px 12px;
  border-radius: 12px;
  font-size: 13.5px;
  line-height: 1.6;
}
.msg.user .bubble {
  background: var(--sec-bg);
  border: 0.5px solid var(--sec-line);
  color: var(--text);
}
.msg.ai .bubble {
  /* 气泡也是玻璃上的「浅井」，不是一块实心底：实心会把背后的新闻列表整片挡住，
     面板看起来就又变回了原来的不透明抽屉 */
  background: var(--glass-well);
  border: 0.5px solid var(--glass-line);
  color: var(--text);
}
.txt {
  white-space: pre-wrap;
  word-break: break-word;
}
.ref {
  color: var(--amber);
  font-variant-numeric: tabular-nums;
  cursor: pointer;
}
.bold {
  font-weight: 600;
}
/*
 * 等待提示。除了报秒数，还得"在动"——模型一轮要好几秒，一行完全静止的字
 * 和一行卡死的字在屏幕上没有区别。呼吸动画的成本比转圈低，也不会抢注意力。
 */
.thinking {
  display: block;
  color: var(--dim);
  animation: breathe 1.6s ease-in-out infinite;
}
@keyframes breathe {
  0%, 100% { opacity: 0.5; }
  50% { opacity: 1; }
}
/*
 * 流式光标。它的作用是让"正在写"和"写完了"一眼可分 —— 没有它，模型偶尔 1 秒
 * 没吐字，界面看起来就像已经结束了。
 */
.caret {
  color: var(--amber);
  animation: blink 1s steps(1) infinite;
}
@keyframes blink {
  0%, 50% { opacity: 1; }
  50.01%, 100% { opacity: 0; }
}

/* 工具调用过程 */
.steps {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 0.5px dashed var(--glass-line);
}
/* 折叠行：一行摘要，点开才看明细。高度压在 18px 以内，别让它比正文还显眼 */
.fold {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: var(--dim);
  line-height: 1.6;
  cursor: pointer;
  user-select: none;
}
.fold-ic {
  font-size: 9px;
  width: 9px;
}
.fold-t {
  color: var(--dim);
}
.step-list {
  margin-top: 3px;
}
.step {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: var(--muted);
  line-height: 1.7;
}
.step-ic {
  color: var(--down);
  font-size: 10px;
}
.step-l {
  flex: none;
  min-width: 34px;
  color: var(--dim);
}
.step-v {
  color: var(--muted);
}

.anchor { height: 1px; }

/* ---------- 输入区 ---------- */
.foot {
  flex: none;
  display: flex;
  align-items: center;
  gap: 8px;
  padding-top: 10px;
  border-top: 0.5px solid var(--glass-line);
}
.inp {
  flex: 1;
  height: 38px;
  padding: 0 12px;
  border-radius: 9px;
  background: var(--glass-well);
  border: 0.5px solid var(--glass-line);
  color: var(--text);
  font-size: 13.5px;
}
.send {
  flex: none;
  width: 34px;
  height: 34px;
  border-radius: 50%;
  background: var(--text);
  color: var(--on-accent);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 16px;
  cursor: pointer;
}
.send.busy {
  opacity: 0.5;
}
.send-spin {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  border: 2px solid var(--on-accent);
  border-top-color: transparent;
  animation: turn 0.7s linear infinite;
}
@keyframes turn {
  to { transform: rotate(360deg); }
}
</style>
