<template>
  <div class="my-follow-page">
    <div class="page-header">
      <h3>我的 Telegram 跟单</h3>
    </div>

    <div v-if="loadError" class="error-banner">
      {{ loadError }}
      <el-button size="small" link type="primary" @click="fetchAll">重试</el-button>
    </div>

    <div class="yaob-card">
      <div class="yaob-card-title">
        <span>跟随配置</span>
        <el-button size="small" :loading="loading" @click="fetchAll">刷新</el-button>
      </div>
      <el-form ref="formRef" :model="form" :rules="rules" label-width="130px" v-loading="loading">
        <el-form-item label="信号源" prop="sourceId">
          <el-select v-model="form.sourceId" size="small" placeholder="请选择信号源" style="width: 100%; max-width: 360px;">
            <el-option
              v-for="s in sources"
              :key="s.id"
              :label="s.chatTitle ? `${s.chatTitle} (${s.chatId})` : s.chatId"
              :value="s.id"
            />
          </el-select>
          <div v-if="!sources.length && !loading" class="field-hint">暂无可订阅信号源，请联系管理员配置</div>
        </el-form-item>

        <el-form-item label="账号名" prop="accountName">
          <el-input v-model="form.accountName" size="small" placeholder="熬鹰" style="max-width: 360px;" />
        </el-form-item>

        <el-form-item label="订阅开关">
          <el-switch
            :model-value="form.enabled"
            :loading="toggling"
            active-text="已订阅"
            inactive-text="未订阅"
            @change="handleToggle"
          />
          <span class="field-hint inline">关闭后不再执行该源的跟单动作</span>
        </el-form-item>

        <el-form-item label="跟随比例 (%)" prop="followPct">
          <el-input-number v-model="form.followPct" :min="0" :max="20" :step="0.5" :precision="2" size="small" />
          <span class="field-hint inline">默认 5%，上限 20%</span>
        </el-form-item>

        <el-form-item label="杠杆" prop="leverage">
          <el-input-number v-model="form.leverage" :min="1" :max="20" :step="1" size="small" />
        </el-form-item>

        <el-form-item label="最大持仓数" prop="maxPositions">
          <el-input-number v-model="form.maxPositions" :min="1" :max="15" :step="1" size="small" />
        </el-form-item>

        <el-form-item label="允许动作">
          <div class="switch-group">
            <span><el-switch v-model="form.allowOpen" size="small" /> 开仓</span>
            <span><el-switch v-model="form.allowClose" size="small" /> 平仓</span>
            <span><el-switch v-model="form.allowReverse" size="small" /> 反转</span>
          </div>
          <div class="field-hint">关闭反转时，反转信号仅告警不执行</div>
        </el-form-item>

        <el-form-item label="冷却秒数" prop="cooldownSec">
          <el-input-number v-model="form.cooldownSec" :min="0" :step="10" size="small" />
          <span class="field-hint inline">两次快照同步的最小间隔</span>
        </el-form-item>

        <el-form-item label="执行模式">
          <el-switch
            :model-value="form.executionMode === 'LIVE'"
            active-text="LIVE"
            inactive-text="DRY"
            inline-prompt
            @change="handleModeChange"
          />
          <el-tag :type="form.executionMode === 'LIVE' ? 'danger' : 'info'" size="small" effect="plain" class="mode-tag">
            {{ form.executionMode === 'LIVE' ? '实盘模式（需 M0 验收）' : '干跑模式，不会真实下单' }}
          </el-tag>
        </el-form-item>

        <el-form-item>
          <el-button type="primary" size="small" :loading="saving" @click="handleSave">保存配置</el-button>
          <el-button size="small" @click="resetForm">重置</el-button>
        </el-form-item>
      </el-form>
    </div>

    <div class="yaob-card" v-if="follows.length">
      <div class="yaob-card-title">已保存的跟随配置 ({{ follows.length }})</div>
      <el-table :data="follows" size="small" style="width: 100%" class="hide-on-mobile" empty-text="暂无配置">
        <el-table-column label="信号源" min-width="120">
          <template #default="{ row }">{{ sourceLabel(row.sourceId) }}</template>
        </el-table-column>
        <el-table-column prop="accountName" label="账号名" width="100" />
        <el-table-column label="订阅" width="80">
          <template #default="{ row }">
            <el-tag :type="row.enabled ? 'success' : 'info'" size="small" effect="plain">
              {{ row.enabled ? '已订阅' : '未订阅' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="比例/杠杆" width="110">
          <template #default="{ row }">{{ row.followPct }}% / {{ row.leverage }}x</template>
        </el-table-column>
        <el-table-column label="模式" width="80">
          <template #default="{ row }">
            <el-tag :type="row.executionMode === 'LIVE' ? 'danger' : 'info'" size="small" effect="plain">
              {{ row.executionMode }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="lastSyncAt" label="最后同步" min-width="140" />
        <el-table-column label="操作" width="80">
          <template #default="{ row }">
            <el-button size="small" link type="primary" @click="applyConfig(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  getTgSources,
  getTgFollow,
  saveTgFollow,
  toggleTgFollow,
  unwrapData,
  type TgFollowRequest,
  type TgFollowVO,
  type TgSourceVO,
} from '@/api/tgFollow'

const sources = ref<TgSourceVO[]>([])
const follows = ref<TgFollowVO[]>([])
const formRef = ref<FormInstance>()
const loading = ref(false)
const saving = ref(false)
const toggling = ref(false)
const loadError = ref('')
const liveConfirmed = ref(false)

function defaultForm() {
  return {
    sourceId: 0 as number,
    accountName: '熬鹰',
    enabled: false,
    followPct: 5,
    leverage: 2,
    maxPositions: 3,
    allowOpen: true,
    allowClose: true,
    allowReverse: true,
    cooldownSec: 60,
    executionMode: 'DRY' as 'DRY' | 'LIVE',
  }
}

const form = reactive(defaultForm())

const rules: FormRules = {
  sourceId: [{ required: true, message: '请选择信号源', trigger: 'change' }],
  accountName: [{ required: true, message: '请输入账号名', trigger: 'blur' }],
  followPct: [
    { required: true, message: '请输入跟随比例', trigger: 'blur' },
    { type: 'number', min: 0, max: 20, message: '跟随比例必须在 0~20 之间', trigger: 'blur' },
  ],
  leverage: [{ type: 'number', min: 1, max: 20, message: '杠杆必须在 1~20 之间', trigger: 'blur' }],
  maxPositions: [{ type: 'number', min: 1, max: 15, message: '最大持仓数必须在 1~15 之间', trigger: 'blur' }],
  cooldownSec: [{ type: 'number', min: 0, message: '冷却秒数不能为负', trigger: 'blur' }],
}

function sourceLabel(id: number) {
  const s = sources.value.find((item) => item.id === id)
  return s ? (s.chatTitle || s.chatId) : `#${id}`
}

function applyConfig(cfg: TgFollowVO) {
  form.sourceId = cfg.sourceId
  form.accountName = cfg.accountName || '熬鹰'
  form.enabled = !!cfg.enabled
  form.followPct = Number(cfg.followPct ?? 5)
  form.leverage = cfg.leverage ?? 2
  form.maxPositions = cfg.maxPositions ?? 3
  form.allowOpen = cfg.allowOpen !== false
  form.allowClose = cfg.allowClose !== false
  form.allowReverse = cfg.allowReverse !== false
  form.cooldownSec = cfg.cooldownSec ?? 60
  form.executionMode = cfg.executionMode === 'LIVE' ? 'LIVE' : 'DRY'
  liveConfirmed.value = form.executionMode === 'LIVE'
}

function resetForm() {
  Object.assign(form, defaultForm())
  liveConfirmed.value = false
  if (sources.value.length) form.sourceId = sources.value[0].id
  formRef.value?.clearValidate()
}

async function fetchAll() {
  loading.value = true
  loadError.value = ''
  try {
    const [sourceRes, followRes] = await Promise.all([getTgSources(), getTgFollow()])
    sources.value = unwrapData<TgSourceVO[]>(sourceRes) || []
    const followData = unwrapData<TgFollowVO[]>(followRes)
    // GET /tg/follow 定稿返回数组（支持多主账号订阅）
    follows.value = Array.isArray(followData) ? followData : []
    if (follows.value.length) {
      // 刷新后优先保留用户当前编辑的「源 + 账号」组合
      const current = follows.value.find(
        (cfg) => cfg.sourceId === form.sourceId && cfg.accountName === form.accountName
      )
      applyConfig(current || follows.value[0])
    } else {
      resetForm()
    }
  } catch {
    loadError.value = '跟随配置加载失败'
  } finally {
    loading.value = false
  }
}

async function handleModeChange(toLive: boolean) {
  if (!toLive) {
    form.executionMode = 'DRY'
    liveConfirmed.value = false
    return
  }
  try {
    await ElMessageBox.confirm(
      'M0 安全前置未验收，禁止实盘。切换 LIVE 可能导致真实资金损失，请确认已完成 M0 验收并知悉风险。',
      'LIVE 二次确认',
      { type: 'error', confirmButtonText: '已完成验收，仍要切换', cancelButtonText: '取消', confirmButtonClass: 'el-button--danger' }
    )
    form.executionMode = 'LIVE'
    liveConfirmed.value = true
  } catch { /* 用户取消，保持 DRY */ }
}

async function handleToggle(enabled: boolean) {
  if (!form.sourceId) {
    ElMessage.warning('请先选择信号源并保存配置')
    return
  }
  toggling.value = true
  try {
    await toggleTgFollow({ sourceId: form.sourceId, accountName: form.accountName, enabled })
    form.enabled = enabled
    ElMessage.success(enabled ? '已启用跟随' : '已停用跟随')
    await fetchAll()
  } catch { /* handled */ } finally {
    toggling.value = false
  }
}

async function handleSave() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  if (form.executionMode === 'LIVE' && !liveConfirmed.value) {
    ElMessage.error('M0 安全前置未验收，禁止实盘；请重新确认 LIVE 切换')
    return
  }
  const payload: TgFollowRequest = {
    sourceId: form.sourceId,
    accountName: form.accountName.trim(),
    enabled: form.enabled,
    followPct: form.followPct,
    leverage: form.leverage,
    maxPositions: form.maxPositions,
    allowOpen: form.allowOpen,
    allowClose: form.allowClose,
    allowReverse: form.allowReverse,
    cooldownSec: form.cooldownSec,
    executionMode: form.executionMode,
    confirmLive: form.executionMode === 'LIVE' && liveConfirmed.value,
  }
  saving.value = true
  try {
    await saveTgFollow(payload)
    ElMessage.success('跟随配置已保存')
    await fetchAll()
  } catch { /* handled */ } finally {
    saving.value = false
  }
}

onMounted(fetchAll)
</script>

<style scoped>
.field-hint {
  font-size: 12px;
  color: #909399;
  line-height: 1.4;
}

.field-hint.inline {
  margin-left: 10px;
}

.switch-group {
  display: flex;
  gap: 20px;
  flex-wrap: wrap;
}

.switch-group span {
  font-size: 13px;
  color: #606266;
}

.switch-group .el-switch {
  margin-right: 4px;
  vertical-align: middle;
}

.mode-tag {
  margin-left: 12px;
}

.error-banner {
  margin-bottom: 16px;
  padding: 10px 12px;
  border: 1px solid #fbc4c4;
  border-radius: 4px;
  background: #fef0f0;
  color: #f56c6c;
  font-size: 13px;
  display: flex;
  align-items: center;
  justify-content: space-between;
}
</style>
