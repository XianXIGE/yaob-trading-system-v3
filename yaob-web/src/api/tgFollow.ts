import request from './request'

// ===== 类型定义：与后端 com.yaob.telegram.dto 保持一致 =====

/** 管理员保存信号源（Token 提交后立即加密入库，响应仅返回掩码） */
export interface TgSourceRequest {
  token: string
  chatId: string
  chatTitle?: string
  senderWhitelist?: string[]
  accountName?: string
  enabled?: boolean
}

/** 信号源视图；Token 只回掩码，明文不回显 */
export interface TgSourceVO {
  id: number
  chatId: string
  chatTitle: string | null
  accountName: string
  enabled: boolean
  status: string
  paused: boolean
  tokenMasked: string
  senderWhitelist: string[]
}

/** 用户订阅/更新跟随配置；LIVE 需 confirmLive=true 且 M0 验收签字 */
export interface TgFollowRequest {
  sourceId: number
  accountName: string
  enabled: boolean
  followPct: number
  leverage: number
  maxPositions: number
  allowOpen: boolean
  allowClose: boolean
  allowReverse: boolean
  cooldownSec: number
  executionMode: 'DRY' | 'LIVE'
  confirmLive?: boolean
}

export interface TgFollowVO {
  id: number
  sourceId: number
  accountName: string
  enabled: boolean
  followPct: number | string
  leverage: number
  maxPositions: number
  allowOpen: boolean
  allowClose: boolean
  allowReverse: boolean
  cooldownSec: number
  executionMode: 'DRY' | 'LIVE'
  lastSyncAt: string | null
}

export interface TgSnapshotVO {
  id: number
  accountName: string | null
  parseStatus: string
  expectedCount: number | null
  messageTime: string | null
  rawText: string
  receivedAt: string
}

export interface TgSyncTaskVO {
  id: number
  action: string
  symbol: string | null
  direction: string | null
  planQty: number | string | null
  leverage: number | null
  status: string
  rejectRule: string | null
  rejectReason: string | null
  /** 关联订单；后端 VO 若暂未返回则显示 - */
  clientOrderId?: string | null
  exchangeOrderId?: string | null
  createdAt: string
}

export interface TgHealthVO {
  enabled: boolean
  pollerRunning: boolean
  lastSnapshotAt: string | null
  lastError: string | null
}

export interface TgPageResult<T> {
  list: T[]
  total: number
}

/** 日志查询参数；后端按需取用，未支持的字段会被忽略 */
export interface TgLogQuery {
  page?: number
  pageSize?: number
  accountName?: string
  parseStatus?: string
  status?: string
  symbol?: string
}

/**
 * request.ts 响应拦截器返回完整的 {code, msg, data}，统一在此解包。
 * 若后端直接返回 data 本体（无 code 包装），则原样返回。
 */
export function unwrapData<T>(res: unknown): T {
  const r = res as { data?: T } | null | undefined
  return (r && r.data !== undefined ? r.data : res) as T
}

/** 列表接口兼容 {list, total} 与纯数组两种返回形态 */
export function unwrapPage<T>(res: unknown): TgPageResult<T> {
  const data = unwrapData<any>(res)
  if (Array.isArray(data)) return { list: data, total: data.length }
  if (data && Array.isArray(data.list)) {
    return { list: data.list, total: Number(data.total ?? data.list.length) }
  }
  return { list: [], total: 0 }
}

// ===== 管理员接口 =====

/** 保存信号源（Token 加密，返回掩码） */
export function saveTgSource(data: TgSourceRequest) {
  return request.post('/tg/source', data)
}

/** 查看信号源配置（Token 掩码） */
export function getTgSource() {
  return request.get('/tg/source')
}

/** 连通性测试 */
export function testTgSource() {
  return request.post('/tg/source/test')
}

/** 全局急停/恢复（不自动平仓） */
export function pauseTgSource(paused: boolean) {
  return request.post('/tg/source/pause', { paused })
}

/** 管理员健康检查 */
export function getTgHealth() {
  return request.get('/tg/health')
}

// ===== 用户接口 =====

/** 可订阅源列表 */
export function getTgSources() {
  return request.get('/tg/sources')
}

/** 订阅/更新跟随配置 */
export function saveTgFollow(data: TgFollowRequest) {
  return request.post('/tg/follow', data)
}

/** 启用/停用 */
export function toggleTgFollow(data: { sourceId: number; accountName?: string; enabled: boolean }) {
  return request.post('/tg/follow/toggle', data)
}

/** 我的跟随配置 */
export function getTgFollow() {
  return request.get('/tg/follow')
}

/** 快照列表 */
export function getTgSnapshots(params?: TgLogQuery) {
  return request.get('/tg/snapshots', { params })
}

/** 同步任务日志 */
export function getTgSyncTasks(params?: TgLogQuery) {
  return request.get('/tg/sync-tasks', { params })
}

/** 人工重试失败动作 */
export function retryTgSyncTask(id: number) {
  return request.post(`/tg/sync-tasks/${id}/retry`)
}

/** 跟随统计（按 source 过滤） */
export function getTgStats(params?: { sourceId?: number }) {
  return request.get('/tg/stats', { params })
}
