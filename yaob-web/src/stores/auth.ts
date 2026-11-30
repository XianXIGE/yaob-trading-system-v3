import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { login as apiLogin, logout as apiLogout, getMe } from '@/api/auth'

interface UserInfo {
  username: string
  is_vip: boolean
  is_admin: boolean
  vip_expire_at?: string | null
}

export const useAuthStore = defineStore('auth', () => {
  const user = ref<UserInfo | null>(
    (() => {
      const stored = sessionStorage.getItem('yaob_user')
      try { return stored ? JSON.parse(stored) : null } catch { return null }
    })()
  )

  const isLoggedIn = computed(() => !!user.value)
  // 注意：以下 isAdmin / isVip 仅用于前端 UI 展示（如菜单显隐、按钮禁用），不构成安全边界。
  // sessionStorage 中的内容可被用户篡改，真实权限校验一律在后端完成：
  // 管理端接口走 requireAdmin 拦截器，VIP 能力走 checkVip 校验；前端被篡改只会让 UI 显示错误，无法越权调用接口。
  const isAdmin = computed(() => user.value?.is_admin ?? false)
  const isVip = computed(() => user.value?.is_vip ?? false)
  const username = computed(() => user.value?.username ?? '')

  async function login(username: string, password: string) {
    const res = await apiLogin(username, password)
    // 后端返回 {code:200, data:{username, is_vip, is_admin, csrf_token}}
    const data = (res as any).data || res
    user.value = {
      username: data.username,
      is_vip: data.is_vip,
      is_admin: data.is_admin,
    }
    sessionStorage.setItem('yaob_user', JSON.stringify(user.value))
    if (data.csrf_token) sessionStorage.setItem('yaob_csrf', data.csrf_token)
    return user.value
  }

  async function fetchMe() {
    try {
      const res = await getMe()
      const data = (res as any).data || res
      if (data && data.username) {
        // 以服务端 /me 返回为准覆盖本地缓存：即使 sessionStorage 被篡改，也会在每次路由守卫刷新时纠正。
        user.value = {
          username: data.username,
          is_vip: data.is_vip,
          is_admin: data.is_admin,
          vip_expire_at: data.vip_expire_at,
        }
        sessionStorage.setItem('yaob_user', JSON.stringify(user.value))
        // 后端已改为 /me 不再轮换 CSRF token：仅当服务端返回值与本地不同时才写入，避免无谓覆盖导致并发写请求 403。
        const csrf = data.csrf_token as string | undefined
        if (csrf && csrf !== sessionStorage.getItem('yaob_csrf')) {
          sessionStorage.setItem('yaob_csrf', csrf)
        }
        return true
      }
      return false
    } catch {
      user.value = null
      // 会话失效时同步清除身份与 CSRF，避免残留 token 被后续写请求误用。
      sessionStorage.removeItem('yaob_user')
      sessionStorage.removeItem('yaob_csrf')
      return false
    }
  }

  async function logout() {
    try { await apiLogout() } catch { /* ignore */ }
    user.value = null
    sessionStorage.removeItem('yaob_user')
    sessionStorage.removeItem('yaob_csrf')
  }

  return { user, isLoggedIn, isAdmin, isVip, username, login, logout, fetchMe }
})
