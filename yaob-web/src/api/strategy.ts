import request from './request'

export function getStrategyParams() {
  return request.get('/get_strategy_params')
}

export function saveStrategyParams(strategyParams: Record<string, any>) {
  return request.post('/save_strategy_params', { strategy_params: strategyParams })
}

export function toggleStrategy(strategy: string) {
  return request.post('/toggle_strategy', { strategy })
}

export function addStrategy(strategy: string, params?: Record<string, any>, type?: string, description?: string) {
  return request.post('/add_strategy', { strategy, params, type, description })
}

export function deleteStrategy(strategy: string) {
  return request.delete('/delete_strategy', { params: { strategy } })
}

export function getStrategyStats() {
  return request.get('/strategy_stats')
}

/** 参数元数据（min/max/step/unit/label），与后端 StrategyParamSchema 同源 */
export function getParamSchema() {
  return request.get('/param_schema')
}

/** 参数体检：对库里现有参数跑一遍校验，只读不改 */
export function paramCheck() {
  return request.get('/param_check')
}

/**
 * 保存前预演校验：只读不写库。
 * 返回 { errors: 必须修正(阻断), warnings: 极端值(二次确认后可存) }
 */
export function validateStrategyParams(params: Record<string, any>) {
  return request.post('/param_validate', { strategy_params: params })
}
