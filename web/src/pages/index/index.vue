<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { onAppHide, onAppShow, onPullDownRefresh, onReachBottom } from '@dcloudio/uni-app'
import NewsItem from '@/components/NewsItem.vue'
import AgentChat from '@/components/AgentChat.vue'
import AskBot from '@/components/AskBot.vue'
import { useNewsFeed, type SearchMode } from '@/composables/useNewsFeed'
import { useAuth } from '@/stores/auth'
import { useTheme } from '@/stores/theme'
import { ApiError } from '@/api/http'
import { stampShort } from '@/utils/format'
import { pingVisit } from '@/utils/visit'

const auth = useAuth()
const theme = useTheme()
const {
  items,
  weakItems,
  weakOpen,
  toggleWeak,
  total,
  keyword,
  mode,
  loading,
  error,
  notice,
  matched,
  state,
  reload,
  loadMore,
  search,
  reveal,
  analyze,
  isAnalyzing,
  start: startPolling,
  stop: stopPolling,
  setVisible
} = useNewsFeed()

const booting = ref(true)
const refreshing = ref(false)
const kwInput = ref('')
const searchOpen = ref(false)
const form = ref({ u: '', p: '' })
const gateErr = ref('')
const gateBusy = ref(false)
const reForm = ref({ u: '', p: '' })
const reErr = ref('')
const reBusy = ref(false)
let debounce: ReturnType<typeof setTimeout> | null = null

const chatOpen = ref(false)
const highlightId = ref(0)
let highlightTimer: ReturnType<typeof setTimeout> | null = null

// 开关常驻顶栏，不放在公仔上：隐藏后仍要有恢复入口，否则自锁
const ASKBOT_KEY = 'cls.askbot'
const askbotVisible = ref(true)
try {
  askbotVisible.value = uni.getStorageSync(ASKBOT_KEY) !== 'hide'
} catch (e) {
}

function toggleAskbot(): void {
  if (!auth.canChat) return
  askbotVisible.value = !askbotVisible.value
  // 入口藏了却留着对话窗，状态对不上
  if (!askbotVisible.value) chatOpen.value = false
  try {
    uni.setStorageSync(ASKBOT_KEY, askbotVisible.value ? 'show' : 'hide')
  } catch (e) {
  }
}

const stats = computed(() => auth.stats)

const srcShort = computed(() => (stats.value?.source || 'cls.cn').split(/\s+/)[0])
const srcFull = computed(() => stats.value?.source || 'cls.cn')

const dotClass = computed(() => {
  const s = stats.value
  if (!s) return ''
  if (s.lastError) return 'err'
  return s.lastRunAt ? 'ok' : 'warn'
})

const lastText = computed(() =>
  stats.value?.lastRunAt ? '抓取于 ' + stampShort(stats.value.lastRunAt) : '等待首次抓取'
)

const callTitle = computed(() =>
  stats.value?.analysisCapped
    ? '今日分析已达上限，明天再试'
    : stats.value?.analysisAuto
      ? '后台自动分析'
      : '手动点击分析'
)

const moreText = computed(() => {
  // 语义结果只在真有问题时才算：搜索框空着时列表是信息流，文案得跟着信息流走
  if (mode.value === 'semantic' && keyword.value) {
    switch (state.value) {
      case 'loading':
        return '语义检索中…'
      case 'err':
        return error.value + '，点一下重试'
      default:
        // 空态要给出路：语义搜不到多半是问法太绕，或者想找的其实是某个具体公司名
        if (!total.value) {
          return '没有语义相近的电报 · 换个说法，或切「关键词」搜公司名、代码'
        }
        // 折叠着还说「全部 20 条」会让人以为下面还有内容没渲染出来
        if (weakItems.value.length && !weakOpen.value) {
          return '已显示 ' + items.value.length + ' 条 · 折叠 ' + weakItems.value.length + ' 条'
        }
        return '已显示全部 ' + total.value + ' 条语义匹配'
    }
  }
  switch (state.value) {
    case 'loading':
      return '加载中…'
    case 'more':
      return '加载更早的记录…'
    case 'err':
      return error.value + '，点一下重试'
    case 'empty':
      return keyword.value ? '没有匹配「' + keyword.value + '」的记录' : '正在抓取首批数据…'
    case 'end':
      return keyword.value
        ? '已显示全部 ' + items.value.length + ' 条匹配'
        : '已经到底了 · 共 ' + items.value.length + ' 条'
    default:
      return keyword.value ? '向下滚动查看更多匹配' : '向下滚动加载更早的记录'
  }
})

onMounted(async () => {
  // #ifdef H5
  window.addEventListener('keydown', onKeydown)
  // #endif
  auth.watchSession()
  try {
    await auth.boot()
  } catch (e) {
    gateErr.value = e instanceof ApiError ? e.message : '连不上服务器'
  } finally {
    booting.value = false
  }
  if (auth.logged) {
    pingVisit()
    await reload()
    startPolling()
  }
})

watch(
  () => auth.needLogin,
  (v) => {
    if (!v) return
    reForm.value = { u: auth.lastUser || auth.user, p: '' }
    reErr.value = ''
  }
)

// 切后台时停掉轮询：手机上一直发请求既费电，也没人看
onAppHide(() => setVisible(false))
onAppShow(() => setVisible(true))

onUnmounted(() => {
  // #ifdef H5
  window.removeEventListener('keydown', onKeydown)
  // #endif
  stopPolling()
  if (debounce) clearTimeout(debounce)
  if (highlightTimer) clearTimeout(highlightTimer)
})

onReachBottom(() => {
  void loadMore()
})

onPullDownRefresh(async () => {
  await reload()
  uni.stopPullDownRefresh()
})

async function submitLogin(): Promise<void> {
  const u = form.value.u.trim()
  const p = form.value.p
  if (!u) {
    gateErr.value = '请输入账号'
    return
  }
  gateBusy.value = true
  gateErr.value = ''
  try {
    await auth.login(u, p)
    form.value.p = ''
    pingVisit()
      await reload()
    startPolling()
  } catch (e) {
    gateErr.value = e instanceof ApiError ? e.message : '登录失败'
  } finally {
    gateBusy.value = false
  }
}

function doLogout(): void {
  stopPolling()
  auth.logout()
  items.value = []
  kwInput.value = ''
  searchOpen.value = false
}

async function submitRelogin(): Promise<void> {
  const u = reForm.value.u.trim()
  if (!u) {
    reErr.value = '请输入账号'
    return
  }
  reBusy.value = true
  reErr.value = ''
  try {
    await auth.relogin(u, reForm.value.p)
    reForm.value.p = ''
    } catch (e) {
    reErr.value = e instanceof ApiError ? e.message : '登录失败'
  } finally {
    reBusy.value = false
  }
}

function quitToGate(): void {
  stopPolling()
  auth.quitRelogin()
  items.value = []
  kwInput.value = ''
  searchOpen.value = false
}

function onKwInput(): void {
  if (debounce) clearTimeout(debounce)
  debounce = setTimeout(() => {
    // 发出去之后要把句柄清掉：留着它，关闭浮层时会以为「还有一次没结算」，
    // 白白多发一次同样的请求
    debounce = null
    void search(kwInput.value)
  }, 320)
}

function onConfirm(): void {
  if (debounce) clearTimeout(debounce)
  debounce = null
  void search(kwInput.value)
}

function clearSearch(): void {
  if (debounce) clearTimeout(debounce)
  debounce = null
  kwInput.value = ''
  void search('')
}

// 语义模式下不在正文里高亮：整句问题被切碎成关键词，反而看不清
const listKeyword = computed(() =>
  mode.value === 'semantic' && keyword.value ? '' : keyword.value
)

function switchMode(next: SearchMode): void {
  if (mode.value === next) return
  // 输入框空着时切 tab 只换列表形态：语义显示占位提示，关键词回到信息流
  void search(kwInput.value, next)
}

const hdHeight = ref(0)
const sboxStyle = computed(() => {
  const h = hdHeight.value
  return h > 0 ? { minHeight: h + 'px' } : {}
})

function measureHd(): void {
  uni
    .createSelectorQuery()
    .select('.hd')
    .boundingClientRect()
    .exec((res) => {
      const r = (res || [])[0] as Rect | null
      if (r && r.height > 0 && r.height !== hdHeight.value) {
        hdHeight.value = r.height
      }
    })
}

function openSearch(): void {
  if (!kwInput.value && keyword.value) {
    kwInput.value = keyword.value
  }
  searchOpen.value = true
  nextTick(measureHd)
}

function closeSearch(): void {
  if (debounce) {
    clearTimeout(debounce)
    debounce = null
    void search(kwInput.value)
  }
  searchOpen.value = false
}

function onKeydown(e: KeyboardEvent): void {
  if (e.key === 'Escape' && searchOpen.value) closeSearch()
}

async function manualRefresh(): Promise<void> {
  if (refreshing.value) return
  refreshing.value = true
  try {
    await reload()
  } finally {
    // 留一点时长让箭头转完一圈，否则快的时候看起来像没反应
    setTimeout(() => (refreshing.value = false), 500)
  }
}

function onMoreTap(): void {
  if (state.value === 'err') {
    // 语义没有下一页，重试只能是整次重查
    if ((mode.value === 'semantic' && keyword.value) || !items.value.length) void reload()
    else void loadMore()
    return
  }
  if (state.value === 'idle') void loadMore()
}

// 页脚的备案号。只有 H5 有页脚（见模板里的 #ifdef），所以这里也只编进 H5，
// 否则小程序包里会留一个永远调不到、还引用了 window 的函数。
function openBeian(): void {
  // #ifdef H5
  window.location.href = 'https://beian.miit.gov.cn/'
  // #endif
}

// 公安联网备案（2026-12-05 通过）。code 参数是公安备案号去掉「粤公网安备」和「号」，
// 官方查询页靠它定位记录；少了这串只会打开空白查询页。
function openGongan(): void {
  // #ifdef H5
  window.location.href = 'https://beian.mps.gov.cn/#/query/webSearch?code=44030002020833'
  // #endif
}

const TOP_MIN = 84

type Rect = { top: number; height: number; bottom: number }

async function scrollToCentered(id: number): Promise<void> {
  await nextTick()
  const { box, hd } = await new Promise<{ box?: Rect; hd?: Rect }>((resolve) => {
    uni
      .createSelectorQuery()
      .select('#news-' + id)
      .boundingClientRect()
      .select('.hd')
      .boundingClientRect()
      .exec((res) => {
        const arr = (res || []) as Array<Rect | null>
        resolve({ box: arr[0] || undefined, hd: arr[1] || undefined })
      })
  })
  const winH = uni.getSystemInfoSync().windowHeight || 0
  // 量不到就退回贴顶：首次渲染没完成时 boundingClientRect 会给 null，
  // 这时候硬算居中会滚到一个凭空的数上，比贴着顶栏差
  if (!box || !box.height || !winH) {
    uni.pageScrollTo({ selector: '#news-' + id, offsetTop: TOP_MIN, duration: 240 })
    return
  }
  const cover = hd && hd.height ? Math.round(hd.height) + 8 : TOP_MIN
  const centered = Math.round((winH - box.height) / 2)
  uni.pageScrollTo({
    selector: '#news-' + id,
    offsetTop: Math.max(cover, centered),
    duration: 240
  })
}

async function jumpToNews(id: number): Promise<void> {
  const where = await reveal(id)
  if (where === 'missing') {
    notice.value = '这条引用打不开了，原文可能已被删除'
    return
  }
  highlightId.value = id
  if (highlightTimer) clearTimeout(highlightTimer)
  highlightTimer = setTimeout(() => (highlightId.value = 0), 2600)
  await scrollToCentered(id)
}

function dismissNotice(): void {
  notice.value = ''
}
</script>

<template>
  <view class="app" :class="theme.resolved === 'light' ? 'theme-light' : ''">
    <view v-if="booting" class="boot">正在连接…</view>

    <!-- 登录层：移动端浏览器不弹 Basic 原生框，凭证只能由页面自己收 -->
    <view v-else-if="!auth.logged" class="gate">
      <view class="gate-form">
        <view class="gate-title">实时资讯助手</view>
        <view class="gate-sub">内部工具 · 请输入账号密码</view>
        <input v-model="form.u" class="inp" placeholder="账号" autocomplete="username" />
        <input
          v-model="form.p"
          class="inp"
          password
          placeholder="密码"
          autocomplete="current-password"
          @confirm="submitLogin"
        />
        <view class="gate-btn" :class="{ busy: gateBusy }" @tap="submitLogin">
          {{ gateBusy ? '验证中…' : '进入' }}
        </view>
        <view class="gate-err">{{ gateErr }}</view>
        <view class="gate-guest">
          游客账号 <text class="mono">guest</text> / <text class="mono">guest</text>
        </view>
      </view>
    </view>

    <template v-else>
      <view class="hd">
        <!-- 两行固定结构：账号相关的放上行，数据相关的放下行。
             混在一个 flex-wrap 里，窄屏会按字数随机折行，「退出」曾经被单独挤到第三行。 -->
        <view class="row">
          <view class="brand">
            <text class="dot" :class="dotClass" />
            <text class="h1">实时资讯助手</text>
            <text class="src" :title="srcFull">{{ srcShort }}</text>
          </view>
          <view class="acts">
            <text v-if="auth.badge" class="badge" :class="auth.isGuest ? 'guest' : 'ro'">{{ auth.badge }}</text>
            <text v-if="auth.noAuth" class="badge dev">本地模式 · 无鉴权</text>
            <text v-else class="btn" @tap="doLogout">退出</text>
          </view>
        </view>

        <view class="row sub">
          <view class="meta">
            <text class="mi">已收录 <text class="b">{{ stats?.total ?? 0 }}</text> 条</text>
            <text v-if="auth.showVisits" class="mi" title="按 IP 去重，同一 IP 一天只算一个访客">
              今日访客 <text class="b">{{ stats?.visitToday ?? 0 }}</text> · 累计
              <text class="b">{{ stats?.visitTotal ?? 0 }}</text>
            </text>
            <text
              v-if="stats?.analyzedToday !== undefined"
              class="mi"
              :class="{ capped: stats?.analysisCapped }"
              :title="callTitle"
            >今日调用 <text class="b">{{ stats?.analyzedToday ?? 0 }}</text><text
              v-if="stats?.analysisCap !== undefined"
              class="cap"
            >/{{ stats.analysisCap }}</text></text>
            <text class="mi">{{ lastText }}</text>
          </view>
          <view class="acts">
            <!-- 搜索入口。有关键词在生效时点亮：列表正被过滤着，入口不能和平时长得一样 -->
            <view
              class="btn icbtn"
              :class="{ on: !!keyword }"
              :title="keyword ? '搜索中：' + keyword : '搜索'"
              @tap="openSearch"
            >
              <view class="ic-glass" />
            </view>
            <text class="btn" :title="'主题：' + theme.label" @tap="theme.cycle()">{{ theme.icon }}</text>
            <text class="btn" :class="{ rotating: refreshing }" title="立即刷新" @tap="manualRefresh">↻</text>
            <!-- 助手显隐开关：常驻在这里，隐藏公仔后仍能点它恢复；游客不展示自由聊天 -->
            <view
              v-if="auth.canChat"
              class="btn icbtn"
              :class="{ on: askbotVisible }"
              :title="askbotVisible ? '隐藏对话助手' : '显示对话助手'"
              aria-role="button"
              :aria-label="askbotVisible ? '隐藏对话助手' : '显示对话助手'"
              @tap="toggleAskbot"
            >
              <view class="ic-bot" />
            </view>
          </view>
        </view>
      </view>

      <!-- 搜索浮层：盖住原来那两行顶栏。
           高度按 `.hd` 实测值给（见 hdHeight）：写死像素在窄屏必翻车 ——
           统计那段会折行，顶栏从 80px 变成 100px，写死的浮层就盖不住，
           第二行的按钮会从搜索条底下露出一半。
           刻意不做全屏遮罩：搜索态下列表还要能滚、能点开某条，
           把半屏盖上一层「点外面关闭」的膜，代价比收益大。
           关闭出口是「取消」和桌面端 Esc。 -->
      <view v-if="searchOpen" class="sbox-wrap" :style="sboxStyle">
        <!-- 两个 tab 是两套检索，不是同一次搜索的筛选：关键词走 LIKE（可分页、精确），
             语义走向量（整句、一次性 top-k）。混成一个输入框会让人以为语义结果也能往下翻 -->
        <view class="stabs">
          <text class="stab" :class="{ on: mode === 'semantic' }" @tap="switchMode('semantic')">语义</text>
          <text class="stab" :class="{ on: mode === 'keyword' }" @tap="switchMode('keyword')">关键词</text>
          <text class="stabs-tip">{{
            mode === 'semantic' ? '整句也能搜，按相似度排序' : '标题与正文精确匹配'
          }}</text>
        </view>
        <view class="sbox">
          <view class="sbox-ic">
            <view class="ic-glass" />
          </view>
          <input
            v-model="kwInput"
            class="sbox-inp"
            :focus="searchOpen"
            :placeholder="mode === 'semantic' ? '描述想找什么，例如：给服务器散热的生意' : '搜索标题或正文…'"
            confirm-type="search"
            @input="onKwInput"
            @confirm="onConfirm"
          />
          <text v-if="kwInput" class="sbox-x" title="清空" @tap="clearSearch">×</text>
          <text class="sbox-done" @tap="closeSearch">取消</text>
        </view>
      </view>

      <view
        v-if="keyword && matched && mode === 'keyword'"
        class="hitinfo"
        title="点击修改搜索"
        @tap="openSearch"
      >
        找到 {{ matched }} 条匹配「{{ keyword }}」
      </view>
      <view
        v-else-if="mode === 'semantic' && keyword && total"
        class="hitinfo"
        title="点击修改问题"
        @tap="openSearch"
      >
        <template v-if="weakItems.length">
          语义匹配 {{ total }} 条 · 高相关 {{ items.length }} 条
        </template>
        <template v-else>语义匹配 {{ total }} 条 · 按相似度排序</template>
      </view>

      <view v-if="notice" class="notice" @tap="dismissNotice">{{ notice }}</view>

      <view class="list">
        <view v-for="n in items" :id="'news-' + n.id" :key="n.id">
          <NewsItem
            :item="n"
            :keyword="listKeyword"
            :can-analyze="auth.canAnalyze"
            :analyzing="isAnalyzing(n.id)"
            :highlight="highlightId === n.id"
            @analyze="analyze(n.id)"
          />
        </view>
      </view>

      <!-- 弱相关折叠在这里：低于阈值的只降权不删除，删了就再也拿不回来 -->
      <view v-if="weakItems.length" class="weakbar" @tap="toggleWeak">
        <text class="weakbar-txt">
          {{ weakOpen ? '收起' : '展开' }} {{ weakItems.length }} 条语义相近（相关度较低）
        </text>
        <text class="weakbar-ic" :class="{ open: weakOpen }">›</text>
      </view>

      <view v-if="weakOpen && weakItems.length" class="list weak">
        <view v-for="n in weakItems" :id="'news-' + n.id" :key="n.id">
          <NewsItem
            :item="n"
            :keyword="''"
            :can-analyze="auth.canAnalyze"
            :analyzing="isAnalyzing(n.id)"
            :highlight="highlightId === n.id"
            @analyze="analyze(n.id)"
          />
        </view>
      </view>

      <view class="more" :class="state" @tap="onMoreTap">{{ moreText }}</view>

      <!--
        ICP 备案号：工信部要求网站在首页底部显著位置标明备案号并链接到查询系统。
        尾部 -1 是本站的「网站备案号」序号（粤ICP备2026197923号是主体备案号），
        阿里云备案详情里「关联网站备案号」写的就是带 -1 的那个，照抄。
        只在 H5 渲染 —— 小程序主体是平台侧的资质，页面上挂这个号没有意义。
        第二行是公安联网备案（2026-12-05 通过），图标用公安部提供的标识，
        自存在 static 下，不热链 beian.mps.gov.cn —— 那边的资源带哈希，会变。
      -->
      <!-- #ifdef H5 -->
      <view class="beian">
        <text class="beian-num" @tap="openBeian">粤ICP备2026197923号-1</text>
        <text class="beian-sep">·</text>
        <view class="beian-gongan" @tap="openGongan">
          <image class="beian-icon" src="/static/beian-gongan.png" mode="aspectFit" />
          <text class="beian-num">粤公网安备44030002020833号</text>
        </view>
      </view>
      <!-- #endif -->

      <!-- 问答入口：会动的小机器人，点开聊天窗口。关掉时连组件一起不渲染，省掉常驻动画；游客不展示 -->
      <AskBot v-if="auth.canChat && askbotVisible" :light="theme.resolved === 'light'" @open="chatOpen = true" />

      <AgentChat v-if="auth.canChat" :open="chatOpen" @close="chatOpen = false" @pick="jumpToNews" />

      <!--
        会话中途失效的浮层。
        和启动登录层的区别：列表还在下面，滚动位置没动。登录成功后 http 层
        会把断掉的请求重放，页面不需要 reload。
      -->
      <view v-if="auth.needLogin" class="relogin">
        <view class="relogin-card">
          <view class="gate-title">登录已过期</view>
          <view class="gate-sub">重新登录后，列表会停在原处自动续上</view>
          <input v-model="reForm.u" class="inp" placeholder="账号" autocomplete="username" />
          <input
            v-model="reForm.p"
            class="inp"
            password
            placeholder="密码"
            autocomplete="current-password"
            @confirm="submitRelogin"
          />
          <view class="gate-btn" :class="{ busy: reBusy }" @tap="submitRelogin">
            {{ reBusy ? '验证中…' : '重新进入' }}
          </view>
          <view class="gate-err">{{ reErr }}</view>
          <view class="gate-quit" @tap="quitToGate">退出登录</view>
        </view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.app {
  min-height: 100vh;
  background: var(--bg);
  color: var(--text);
  padding-bottom: 78px;
}

.boot {
  padding: 80px 20px;
  text-align: center;
  color: var(--dim);
  font-size: 13px;
}

.hd {
  position: sticky;
  top: 0;
  z-index: 9;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px 20px 10px;
  background: var(--bg);
  border-bottom: 0.5px solid var(--line);
}
.row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  min-width: 0;
  max-width: 860px;
  width: 100%;
  margin: 0 auto;
}
.row.sub {
  gap: 12px;
}
.acts {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: none;
}
.brand {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--dim);
  flex: none;
}
.dot.ok {
  background: var(--down);
  animation: pulse 2.4s infinite;
}
.dot.warn {
  background: var(--amber);
}
.dot.err {
  background: var(--up);
}
@keyframes pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.35;
  }
}
.h1 {
  font-size: 15px;
  font-weight: 500;
  letter-spacing: 0.2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.src {
  font-size: 12px;
  color: var(--dim);
  border: 0.5px solid var(--line-2);
  border-radius: 4px;
  padding: 1px 6px;
}

.meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 12px;
  font-size: 12px;
  color: var(--muted);
  min-width: 0;
}
.mi {
  white-space: nowrap;
}
.b {
  color: var(--text);
  font-weight: 500;
}
.cap {
  color: var(--dim);
}
.capped,
.capped .b,
.capped .cap {
  color: var(--amber);
}
.btn {
  font-size: 12px;
  color: var(--muted);
  border: 0.5px solid var(--line-2);
  border-radius: 6px;
  padding: 2px 9px;
  cursor: pointer;
}
.btn:hover {
  color: var(--text);
  border-color: var(--line-2);
}
.rotating {
  display: inline-block;
  animation: spin 0.8s linear infinite;
}
@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}
@media (prefers-reduced-motion: reduce) {
  .rotating {
    animation: none;
  }
  .dot.ok {
    animation: none;
  }
}
.badge {
  font-size: 12px;
  border-radius: 4px;
  padding: 1px 6px;
}
.badge.guest {
  color: var(--amber);
  border: 0.5px solid var(--amber-line);
}
.badge.ro {
  color: var(--dim);
  border: 0.5px solid var(--line-2);
}
.badge.dev {
  color: var(--amber);
  border: 0.5px solid var(--amber-line);
}

.icbtn {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 22px;
  padding: 0;
  box-sizing: border-box;
}
.ic-glass {
  position: relative;
  width: 10px;
  height: 10px;
  border: 1.3px solid currentColor;
  border-radius: 50%;
}
.ic-glass::after {
  content: '';
  position: absolute;
  right: -4px;
  bottom: -3px;
  width: 6px;
  height: 1.3px;
  border-radius: 1px;
  background: currentColor;
  transform: rotate(45deg);
}
.icbtn.on {
  color: var(--text);
  border-color: var(--line-2);
}
/* 机器人头：方脸 + 两根天线，和 .ic-glass 用同一套 1.3px 描边 */
.ic-bot {
  position: relative;
  width: 11px;
  height: 8px;
  border: 1.3px solid currentColor;
  border-radius: 2.5px;
  box-sizing: border-box;
}
.ic-bot::before {
  content: '';
  position: absolute;
  left: 50%;
  top: -4px;
  width: 1.3px;
  height: 2.5px;
  margin-left: -0.65px;
  border-radius: 1px;
  background: currentColor;
}
.ic-bot::after {
  content: '';
  position: absolute;
  left: 2px;
  top: 2.4px;
  width: 1.5px;
  height: 1.5px;
  border-radius: 50%;
  background: currentColor;
  box-shadow: 4.5px 0 0 currentColor;
}
/* 关掉时降饱和，一眼能看出当前是隐藏态 */
.icbtn:not(.on) .ic-bot {
  opacity: 0.45;
}

.sbox-wrap {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  z-index: 30;
  display: flex;
  flex-direction: column;
  justify-content: center;
  box-sizing: border-box;
  padding: 10px 16px;
  padding: calc(10px + env(safe-area-inset-top)) 16px 10px;
  background: var(--bg);
  border-bottom: 0.5px solid var(--line);
  box-shadow: 0 10px 24px rgba(0, 0, 0, 0.2);
  animation: sbDrop 0.18s ease-out;
}
.theme-light .sbox-wrap {
  box-shadow: 0 10px 24px rgba(56, 47, 33, 0.1);
}
.sbox {
  display: flex;
  align-items: center;
  gap: 8px;
  max-width: 860px;
  margin: 0 auto;
  height: 44px;
  box-sizing: border-box;
  padding: 0 10px 0 12px;
  border: 0.5px solid var(--line-2);
  border-radius: 12px;
  background: var(--panel);
}
@keyframes sbDrop {
  from {
    opacity: 0;
    transform: translateY(-10px);
  }
}
@media (prefers-reduced-motion: reduce) {
  .sbox-wrap {
    animation: none;
  }
}
.sbox-ic {
  flex: none;
  display: flex;
  align-items: center;
  color: var(--muted);
}
.sbox-inp {
  flex: 1;
  min-width: 0;
  height: 42px;
  background: transparent;
  color: var(--text);
  font-size: 16px;
}
.sbox-x {
  flex: none;
  width: 20px;
  height: 20px;
  line-height: 19px;
  text-align: center;
  border-radius: 50%;
  font-size: 14px;
  color: var(--muted);
  background: var(--glass-well);
  cursor: pointer;
}
.sbox-done {
  flex: none;
  padding-left: 8px;
  font-size: 13px;
  color: var(--muted);
  border-left: 0.5px solid var(--line-2);
  cursor: pointer;
}

.stabs {
  display: flex;
  align-items: center;
  gap: 6px;
  max-width: 860px;
  width: 100%;
  margin: 0 auto 8px;
  padding: 0 2px;
  box-sizing: border-box;
}
.stab {
  flex: none;
  height: 24px;
  line-height: 22px;
  padding: 0 12px;
  border-radius: 12px;
  box-sizing: border-box;
  font-size: 12px;
  color: var(--muted);
  background: var(--glass-well);
  border: 0.5px solid transparent;
  cursor: pointer;
}
.stab.on {
  color: var(--text);
  background: var(--panel);
  border-color: var(--line-2);
}
.stabs-tip {
  flex: 1;
  min-width: 0;
  font-size: 11px;
  color: var(--dim);
  text-align: right;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.hitinfo {
  padding: 0 20px 4px;
  font-size: 12px;
  color: var(--dim);
  max-width: 900px;
  width: 100%;
  margin: 0 auto;
  box-sizing: border-box;
  cursor: pointer;
}

.weakbar {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  margin: 20px auto 0;
  padding: 11px 20px;
  max-width: 900px;
  width: 100%;
  box-sizing: border-box;
  font-size: 12px;
  color: var(--muted);
  border-top: 0.5px solid var(--line);
  cursor: pointer;
}

.weakbar-ic {
  display: inline-block;
  font-size: 14px;
  line-height: 1;
  color: var(--dim);
  transition: transform 0.18s ease;
}

.weakbar-ic.open {
  transform: rotate(90deg);
}

.weak {
  opacity: 0.72;
  padding-top: 2px;
}

.notice {
  margin: 0 auto 8px;
  max-width: 860px;
  box-sizing: border-box;
  padding: 6px 10px;
  font-size: 12px;
  color: var(--up);
  border: 0.5px solid var(--up-line-weak);
  border-radius: 6px;
  cursor: pointer;
}

.list {
  padding: 8px 20px 0;
  max-width: 900px;
  width: 100%;
  margin: 0 auto;
  box-sizing: border-box;
}
.more {
  padding: 22px 20px;
  text-align: center;
  font-size: 12px;
  color: var(--dim);
  min-height: 30px;
  max-width: 900px;
  margin: 0 auto;
  box-sizing: border-box;
}
.more.more {
  color: var(--muted);
}
.more.err {
  color: var(--up);
  cursor: pointer;
}
.more.end::before {
  content: '';
  display: block;
  width: 40px;
  height: 0.5px;
  background: var(--line-2);
  margin: 0 auto 14px;
}
.more.idle {
  color: var(--muted);
  text-decoration: underline;
  text-underline-offset: 4px;
  cursor: pointer;
}

/* 备案号。11px 是故意的：写成 12px 就和上面的 .more 一个字号，
   读起来像正文尾巴；小一号才读得懂是页脚。 */
.beian {
  padding: 2px 20px 30px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 8rpx;
}
/* 分隔符和两个备案号同字号，但更淡一档，避免读成「号码的一部分」 */
.beian-sep {
  font-size: 11px;
  color: var(--dim);
  opacity: 0.5;
}
.beian-gongan {
  display: flex;
  align-items: center;
}
/* 公安图标必须和文字基线对齐，否则 62×67 的原图会把行高顶开 */
.beian-icon {
  width: 13px;
  height: 14px;
  margin-right: 4px;
}
.beian-num {
  font-size: 11px;
  color: var(--dim);
  letter-spacing: 0.2px;
  cursor: pointer;
  text-decoration: underline;
  text-decoration-color: transparent;
  text-underline-offset: 3px;
  transition: text-decoration-color 0.2s;
}
.beian-num:hover {
  text-decoration-color: var(--line-2);
}

.gate {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}
.gate-form {
  width: 100%;
  max-width: 300px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.gate-title {
  font-size: 18px;
  font-weight: 500;
  letter-spacing: 0.3px;
}
.gate-sub {
  font-size: 12px;
  color: var(--dim);
  margin-bottom: 10px;
}
.inp {
  background: var(--panel);
  border: 0.5px solid var(--line-2);
  border-radius: 8px;
  color: var(--text);
  font-size: 16px;
  padding: 10px 12px;
  height: 44px;
}
.gate-btn {
  margin-top: 4px;
  text-align: center;
  background: var(--text);
  color: var(--on-accent);
  font-size: 15px;
  font-weight: 500;
  border-radius: 8px;
  padding: 11px;
  cursor: pointer;
}
.gate-btn.busy {
  opacity: 0.55;
  cursor: default;
}
.gate-err {
  min-height: 18px;
  text-align: center;
  font-size: 12px;
  color: var(--up);
}
.gate-guest {
  text-align: center;
  font-size: 11px;
  color: var(--dim);
  border-top: 0.5px solid var(--line);
  padding-top: 10px;
}

.relogin {
  position: fixed;
  inset: 0;
  z-index: 90;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(10, 11, 13, 0.72);
  -webkit-backdrop-filter: blur(8px);
  backdrop-filter: blur(8px);
}
.theme-light .relogin {
  background: rgba(250, 249, 246, 0.78);
}
.relogin-card {
  width: 100%;
  max-width: 300px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  background: var(--panel);
  border: 0.5px solid var(--line-2);
  border-radius: 14px;
  padding: 20px;
  box-shadow: 0 18px 48px rgba(0, 0, 0, 0.32);
}
.gate-quit {
  margin-top: 2px;
  padding: 6px;
  text-align: center;
  font-size: 12px;
  color: var(--dim);
  border-top: 0.5px solid var(--line);
  cursor: pointer;
}
.mono {
  color: var(--muted);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
</style>
