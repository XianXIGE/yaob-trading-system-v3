<template>
  <div class="tg-source-page">
    <div class="page-header">
      <h3>信号源配置（Telegram 跟单）</h3>
    </div>

    <template v-if="auth.isAdmin">
      <div class="yaob-card">
        <div class="yaob-card-title">
          <span>全局状态</span>
          <el-button size="small" :loading="healthLoading" @click="fetchHealth">刷新</el-button>
        </div>
        <div class="status-row">
          <el-tag :type="health?.pollerRunning ? 'success' : 'danger'" size="small" effect="plain">
            轮询线程：{{ health?.pollerRunning ? '运行中' : '未运行' }}
          </el-tag>
          <el-tag :type="source?.paused ? 'danger' : 'info'" size="small" effect="plain">
            全局急停：{{ source?.paused ? '已启用' : '未启用' }}
          </el-tag>
          <span class="status-text">最后快照：{{ health?.lastSnapshotAt || '-' }}</span>
          <span v-if="health?.lastError" class="status-text error-text">最后错误：{{ health.lastError }}</span>
        </div>
      </div>

      <div v-if="loadError" class="error-banner">
        {{ loadError }}
        <el-button size="small" link type="primary" @click="fetchSource">重试</el-button>
      </div>

      <div class="yaob-card">
        <div class="yaob-card-title">
          <span>信号源设置</span>
          <el-tag v-if="source?.status" :type="statusTagType" size="small" effect="plain">{{ source.status }}</el-tag>
        </div>
        <el-form ref="formRef" :model="form" :rules="rules" label-width="130px" v-loading="loading">
          <el-form-item label="Bot Token" prop="token">
            <el-input
              v-model="form.token"
              type="password"
              show-password
              size="small"
              autocomplete="new-password"
              placeholder="留空则沿用当前 Token"
            />
            <div v-if="source?.tokenMasked" class="field-hint">
              当前掩码：{{ source.tokenMasked }}（明文永不回显）
            </div>
          </el-form-item>

          <el-form-item label="chat_id" prop="chatId">
            <el-input v-model="form.chatId" size="small" placeholder="-100xxxxxxxxxx" />
          </el-form-item>

          <el-form-item label="群名称" prop="chatTitle">
            <el-input v-model="form.chatTitle" size="small" placeholder="可选，便于识别" />
          </el-form-item>

          <el-form-item label="账号名" prop="accountName">
            <el-input v-model="form.accountName" size="small" placeholder="熬鹰" />
          </el-form-item>

          <el-form-item label="发送者白名单" prop="whitelistText">
            <el-input
              v-model="form.whitelistText"
              type="textarea"
              :rows="3"
              size="small"
              placeholder='["alice", "12345678"]'
            />
            <div class="field-hint">JSON 字符串数组；留空表示不限制发送者</div>
          </el-form-item>

          <el-form-item label="启用信号源">
            <el-switch v-model="form.enabled" />
            <span class="field-hint inline">停用后不再接收该源消息</span>
          </el-form-item>

          <el-form-item>
            <el-button type="primary" size="small" :loading="saving" @click="handleSave">保存配置</el-button>
            <el-button size="small" :loading="testing" @click="handleTest">连通性测试</el-button>
            <el-button
              :type="source?.paused ? 'success' : 'danger'"
              plain
              size="small"
              :loading="pausing"
              @click="handlePause"
            >
              {{ source?.paused ? '恢复跟单' : '全局急停' }}
            </el-button>
          </el-form-item>
        </el-form>
      </div>
    </template>

    <el-empty v-else description="仅管理员可访问信号源配置" />
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import {
  getTgSource,
  saveTgSource,
  testTgSource,
  pauseTgSource,
  getTgHealth,
  unwrapData,
  type TgSourceRequest,
  type TgSourceVO,
  type TgHealthVO,
} from '@/api/tgFollow'

const auth = useAuthStore()

const source = ref<TgSourceVO | null>(null)
const health = ref<TgHealthVO | null>(null)
const formRef = ref<FormInstance>()
const form = reactive({
  token: '',
  chatId: '',
  chatTitle: '',
  accountName: '熬鹰',
  whitelistText: '[]',
  enabled: false,
})

const loading = ref(false)
const saving = ref(false)
const testing = ref(false)
const pausing = ref(false)
const healthLoading = ref(false)
const loadError = ref('')

const statusTagType = computed(() => {
  const s = (source.value?.status || '').toUpperCase()
  if (s === 'CONNECTED' || s === 'OK') return 'success'
  if (s === 'DISCONNECTED' || s === 'ERROR') return 'danger'
  return 'warning'
})

const rules: FormRules = {
  chatId: [{ required: true, message: '请输入 chat_id', trigger: 'blur' }],
  accountName: [{ required: true, message: '请输入账号名', trigger: 'blur' }],
  whitelistText: [
    {
      validator: (_rule: any, value: string, callback: any) => {
        if (!value || !value.trim()) { callback(); return }
        try {
          const parsed = JSON.parse(value)
          if (!Array.isArray(parsed) || parsed.some((v) => typeof v !== 'string')) {
            callback(new Error('必须是 JSON 字符串数组'))
          } else {
            callback()
          }
        } catch {
          callback(new Error('JSON 格式不正确'))
        }
      },
      trigger: 'blur',
    },
  ],
}

function applySource(data: TgSourceVO | null) {
  source.value = data
  if (!data) return
  form.chatId = data.chatId || ''
  form.chatTitle = data.chatTitle || ''
  form.accountName = data.accountName || '熬鹰'
  form.whitelistText = JSON.stringify(data.senderWhitelist || [])
  form.enabled = !!data.enabled
  // 明文 Token 永不回显；输入框保持为空
  form.token = ''
}

async function fetchSource() {
  loading.value = true
  loadError.value = ''
  try {
    const res = await getTgSource()
    applySource(unwrapData<TgSourceVO | null>(res))
  } catch {
    loadError.value = '信号源配置加载失败'
  } finally {
    loading.value = false
  }
}

async function fetchHealth() {
  healthLoading.value = true
  try {
    health.value = unwrapData<TgHealthVO | null>(await getTgHealth())
  } catch { /* handled by request interceptor */ } finally {
    healthLoading.value = false
  }
}

async function handleSave() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  const whitelist = form.whitelistText.trim() ? JSON.parse(form.whitelistText) : []
  // token 留空时提交当前掩码作为「沿用」哨兵；明文不会被回显或重新下发
  const token = form.token.trim() || source.value?.tokenMasked || ''
  if (!token) {
    ElMessage.warning('请填写 Bot Token')
    return
  }
  const payload: TgSourceRequest = {
    token,
    chatId: form.chatId.trim(),
    chatTitle: form.chatTitle.trim(),
    senderWhitelist: whitelist,
    accountName: form.accountName.trim(),
    enabled: form.enabled,
  }
  saving.value = true
  try {
    await saveTgSource(payload)
    ElMessage.success('信号源配置已保存')
    form.token = ''
    await fetchSource()
    await fetchHealth()
  } catch { /* handled */ } finally {
    saving.value = false
  }
}

async function handleTest() {
  testing.value = true
  try {
    await testTgSource()
    ElMessage.success('连通性测试通过，请观察返回提示确认群权限与隐私模式')
    await fetchHealth()
  } catch { /* handled */ } finally {
    testing.value = false
  }
}

async function handlePause() {
  const paused = !source.value?.paused
  try {
    await ElMessageBox.confirm(
      paused ? '全局急停将暂停所有 Telegram 跟单轮询，不会自动平仓。确定继续？' : '确定恢复 Telegram 跟单轮询吗？',
      paused ? '全局急停' : '恢复跟单',
      { type: paused ? 'warning' : 'info' }
    )
  } catch { return }

  pausing.value = true
  try {
    await pauseTgSource(paused)
    ElMessage.success(paused ? '已全局急停' : '已恢复跟单')
    await fetchSource()
    await fetchHealth()
  } catch { /* handled */ } finally {
    pausing.value = false
  }
}

onMounted(() => {
  if (!auth.isAdmin) return
  fetchSource()
  fetchHealth()
})
</script>

<style scoped>
.status-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}

.status-text {
  font-size: 12px;
  color: #606266;
}

.error-text {
  color: #f56c6c;
}

.field-hint {
  font-size: 12px;
  color: #909399;
  line-height: 1.4;
}

.field-hint.inline {
  margin-left: 10px;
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
