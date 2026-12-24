import { defineStore } from 'pinia'
import {
  clearLegacyBasic,
  clearTokens,
  readLastUser,
  readLegacyBasic,
  readTokens,
  rememberUser,
  writeTokens
} from '@/api/credentials'
import {
  abortWaitingLogin,
  ApiError,
  requestToken,
  resumeAfterLogin,
  revokeSession,
  setSessionLostHandler
} from '@/api/http'
import { fetchStatus } from '@/api/news'
import type { Role, Stats } from '@/api/types'

interface AuthState {
  user: string
  logged: boolean
  noAuth: boolean
  role: Role
  stats: Stats | null
  guestAiEnabled: boolean
  needLogin: boolean
  lastUser: string
}

export const useAuth = defineStore('auth', {
  state: (): AuthState => ({
    user: '',
    logged: false,
    noAuth: false,
    role: 'rw',
    stats: null,
    guestAiEnabled: true,
    needLogin: false,
    lastUser: readLastUser()
  }),

  getters: {
    canAnalyze: (s) => s.role !== 'ro' && (s.role !== 'guest' || s.guestAiEnabled),
    canChat: (s) => s.role !== 'ro' && (s.role !== 'guest' || s.guestAiEnabled),
    showVisits: (s) => s.role !== 'guest',
    isGuest: (s) => s.role === 'guest',
    badge: (s) => (s.role === 'guest' ? '游客' : s.role === 'ro' ? '只读' : '')
  },

  actions: {
    watchSession(): void {
      setSessionLostHandler(() => {
        this.needLogin = true
        this.lastUser = this.lastUser || this.user
      })
    },

    async boot(): Promise<void> {
      await this.migrateLegacy()
      const t = readTokens()
      this.user = t?.user ?? ''
      try {
        await this.sync(false)
      } catch (e) {
        if (!(e instanceof ApiError && e.status === 401)) throw e
        clearTokens()
        this.user = ''
        this.logged = false
        return
      }
      if (this.user) {
        rememberUser(this.user)
        this.lastUser = this.user
      }
    },

    async migrateLegacy(): Promise<void> {
      const legacy = readLegacyBasic()
      if (!legacy) return
      if (readTokens()) {
        // 已经有令牌了，旧键只是上次没清干净的残留
        clearLegacyBasic()
        return
      }
      try {
        const t = await requestToken(legacy.u, legacy.p)
        writeTokens(t)
        this.user = t.user
      } catch (e) {
        // 密码错了就算了，下面 sync 会 401，界面回到登录层
      } finally {
        clearLegacyBasic()
      }
    },

    async sync(waitLogin = true): Promise<void> {
      const st = await fetchStatus(waitLogin)
      this.role = st.role
      this.stats = st
      this.guestAiEnabled = st.guestAiEnabled !== false
      this.logged = true
      // 能拿到数据但本地没有任何令牌 = 服务端没开鉴权
      this.noAuth = !readTokens()
    },

    async login(user: string, pass: string): Promise<void> {
      const t = await requestToken(user, pass)
      writeTokens(t)
      this.user = t.user
      this.lastUser = t.user
      rememberUser(t.user)
      try {
        // sync(false)：这里刚换到令牌，验一次只为拿 role/stats。
        // 不能挂起 —— 万一这条也 401，默认的 waitLogin 会让人对着
        // 「验证中…」干等两分钟，看着像登录按钮坏了。
        await this.sync(false)
      } catch (e) {
        clearTokens()
        this.user = ''
        this.logged = false
        throw e
      }
    },

    async relogin(user: string, pass: string): Promise<void> {
      const t = await requestToken(user, pass)
      writeTokens(t)
      this.user = t.user
      this.lastUser = t.user
      rememberUser(t.user)
      // 同上：验证失败要立刻报错让人改，不能挂在那里等 120 秒
      await this.sync(false)
      this.needLogin = false
      resumeAfterLogin()
    },

    quitRelogin(): void {
      this.needLogin = false
      abortWaitingLogin()
      this.logout()
    },

    logout(): void {
      const t = readTokens()
      if (t) {
        revokeSession(t.refreshToken).catch(() => undefined)
      }
      clearTokens()
      clearLegacyBasic()
      this.needLogin = false
      this.user = ''
      this.logged = false
      this.stats = null
    }
  }
})
