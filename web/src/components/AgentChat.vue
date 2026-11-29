<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { agentResearchStream, agentThreadMessages, agentThreads } from '@/api/agent'
import type { AgentStep, ThreadSummary } from '@/api/agent'
import type { ApiError } from '@/api/http'

const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{ close: []; pick: [id: number] }>()

interface ChatMsg {
  role: 'user' | 'ai'
  text: string
  refs: number[]
  steps: AgentStep[]
  running: boolean
  draft: string
  folded: boolean
  secs: number
}

const messages = ref<ChatMsg[]>([])
const input = ref('')
const busy = ref(false)
const liveSteps = ref<AgentStep[]>([])
const scrollTop = ref(0)

const waited = ref(0)
let ticker: ReturnType<typeof setInterval> | null = null

const threadId = ref('')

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

function onKey(e: KeyboardEvent): void {
  if (e.key !== 'Escape' || !props.open) return
  if (showHistory.value) {
    showHistory.value = false
    return
  }
  close()
}

// ---------------------------------------------------------------- 下拉关闭
//
// 只动 transform：拖拽中每帧改 height 会让整棵子树重排，消息一多就掉帧。
const dragY = ref(0)
const dragging = ref(false)
const closing = ref(false)
const dim = ref(0)
let touchStart = 0
let touchLastY = 0
let touchLastAt = 0
let touchVel = 0
let dismissTimer: ReturnType<typeof setTimeout> | null = null

const chatStyle = computed(() => {
  const ty = closing.value ? '105%' : `${dragY.value}px`
  const ease = dragging.value ? 'none' : 'transform 260ms cubic-bezier(.22,.9,.3,1), opacity 260ms'
  const op = closing.value ? 0.5 : Math.max(0, 1 - dragY.value / 620)
  return `transform: translateY(${ty}); transition: ${ease}; opacity: ${op}`
})

function touchY(e: any): number {
  const t = e?.touches?.[0] || e?.changedTouches?.[0]
  return t ? t.clientY : 0
}

function onDragStart(e: any): void {
  if (closing.value) return
  dragging.value = true
  touchStart = touchY(e)
  touchLastY = touchStart
  touchLastAt = Date.now()
  touchVel = 0
}

function onDragMove(e: any): void {
  if (!dragging.value) return
  const y = touchY(e)
  const now = Date.now()
  const dt = now - touchLastAt || 16
  touchVel = (y - touchLastY) / dt
  touchLastY = y
  touchLastAt = now
  const dy = Math.max(0, y - touchStart)
  dragY.value = dy
  dim.value = Math.min(0.18, dy / 1400)
}

function onDragEnd(): void {
  if (!dragging.value) return
  dragging.value = false
  // 只看位移会误判「慢慢往下蹭一下」：手指停住时位移也在涨，但意图不是关。
  // 所以给快速下甩留一条更短的路（40px + 0.55px/ms）。
  if (dragY.value > 110 || (dragY.value > 40 && touchVel > 0.55)) {
    dismiss()
    return
  }
  dragY.value = 0
  dim.value = 0
}

function dismiss(): void {
  dragging.value = false
  closing.value = true
  dim.value = 0
  if (dismissTimer) clearTimeout(dismissTimer)
  dismissTimer = setTimeout(() => {
    dismissTimer = null
    close()
  }, 240)
}

watch(
  () => props.open,
  (v) => {
    if (!v) return
    if (dismissTimer) {
      clearTimeout(dismissTimer)
      dismissTimer = null
    }
    dragY.value = 0
    dragging.value = false
    closing.value = false
    dim.value = 0
  }
)

onMounted(() => {
  // #ifdef H5
  window.addEventListener('keydown', onKey)
  // #endif
})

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

function openHistory(): void {
  showHistory.value = true
  void loadThreads()
}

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

function newThread(): void {
  if (busy.value) return
  messages.value = []
  threadId.value = ''
  input.value = ''
  showHistory.value = false
}

function whenOf(sec: number): string {
  if (!sec) return ''
  const d = new Date(sec * 1000)
  const pad = (n: number): string => (n < 10 ? '0' + n : String(n))
  if (d.toDateString() === new Date().toDateString()) {
    return `${pad(d.getHours())}:${pad(d.getMinutes())}`
  }
  return `${d.getMonth() + 1}-${pad(d.getDate())}`
}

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
    <view class="dim" :style="{ opacity: dim }" />
    <view class="chat" :style="chatStyle" @tap.stop>
      <view
        class="grabzone"
        :class="{ on: dragging }"
        @touchstart.stop="onDragStart"
        @touchmove.stop.prevent="onDragMove"
        @touchend="onDragEnd"
        @touchcancel="onDragEnd"
      >
        <view class="grab" />
      </view>

      <!-- 头部：标题 + 历史入口 + 关闭按钮 -->
      <view class="head">
        <view class="hl">
          <text class="st">自由提问</text>
          <text class="smeta">基于库里电报，带引用回答</text>
        </view>
        <view class="hr">
          <view class="hist" @tap="openHistory">历史</view>
          <view class="close" aria-label="关闭" @tap="dismiss">×</view>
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
.dim {
  position: absolute;
  inset: 0;
  background: #000;
  opacity: 0;
  pointer-events: none;
  transition: opacity 0.2s;
}

.chat {
  width: 100%;
  max-width: 560px;
  height: 86vh;
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  background: var(--glass-sheet, rgba(16, 19, 24, 0.48));
  background-image: linear-gradient(180deg, rgba(255, 255, 255, 0.075), rgba(255, 255, 255, 0) 120px);
  -webkit-backdrop-filter: blur(34px) saturate(230%);
  backdrop-filter: blur(34px) saturate(230%);
  border: 0.5px solid var(--glass-line);
  border-bottom: none;
  border-radius: 16px 16px 0 0;
  padding: 6px 20px calc(10px + env(safe-area-inset-bottom));
  box-shadow: var(--glass-shadow), inset 0 1px 0 rgba(255, 255, 255, 0.12);
  animation: rise 0.22s ease-out;
  pointer-events: auto;
  position: relative;
  will-change: transform, opacity;
}
@keyframes rise {
  from { transform: translateY(14px); opacity: 0.6; }
  to { transform: translateY(0); opacity: 1; }
}

.theme-light .chat {
  background: rgba(255, 255, 255, 0.66);
}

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
    border: 0.5px solid var(--glass-line);
    padding: 16px 20px calc(16px + env(safe-area-inset-bottom));
    animation: slideIn 0.22s ease-out;
  }
  .grabzone { display: none; }
}
@keyframes slideIn {
  from { transform: translateX(18px); opacity: 0.6; }
  to { transform: translateX(0); opacity: 1; }
}

.grabzone {
  flex: none;
  height: 26px;
  margin: 0 -20px 2px;
  display: flex;
  align-items: center;
  justify-content: center;
  touch-action: none;
  cursor: grab;
}
.grab {
  width: 38px;
  height: 4px;
  border-radius: 3px;
  background: var(--text);
  opacity: 0.3;
  transition: opacity 0.18s, width 0.18s;
}
/* 小程序没有可靠的 :active，按下态靠 dragging 这个类来驱动 */
.grabzone.on .grab {
  opacity: 0.72;
  width: 46px;
}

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

.drawer {
  position: absolute;
  inset: 0;
  z-index: 6;
  display: flex;
  flex-direction: column;
  border-radius: 16px 16px 0 0;
  box-sizing: border-box;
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
.thinking {
  display: block;
  color: var(--dim);
  animation: breathe 1.6s ease-in-out infinite;
}
@keyframes breathe {
  0%, 100% { opacity: 0.5; }
  50% { opacity: 1; }
}
.caret {
  color: var(--amber);
  animation: blink 1s steps(1) infinite;
}
@keyframes blink {
  0%, 50% { opacity: 1; }
  50.01%, 100% { opacity: 0; }
}

.steps {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 0.5px dashed var(--glass-line);
}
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
