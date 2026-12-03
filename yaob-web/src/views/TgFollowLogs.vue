<template>
  <div class="tg-follow-logs-page">
    <div class="page-header">
      <h3>Telegram 跟单日志</h3>
    </div>

    <el-tabs v-model="activeTab" @tab-change="handleTabChange">
      <!-- 快照列表 -->
      <el-tab-pane label="快照列表" name="snapshots">
        <div class="yaob-card">
          <div class="filter-row">
            <el-input v-model="snapshotQuery.accountName" size="small" placeholder="账号名" clearable style="width: 140px;" @keyup.enter="handleSnapshotSearch" />
            <el-select v-model="snapshotQuery.parseStatus" size="small" placeholder="解析状态" clearable style="width: 150px;">
              <el-option v-for="s in parseStatuses" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
            <el-button size="small" type="primary" @click="handleSnapshotSearch">查询</el-button>
            <el-button size="small" @click="resetSnapshotQuery">重置</el-button>
          </div>
        </div>

        <div v-if="snapshotError" class="error-banner">
          {{ snapshotError }}
          <el-button size="small" link type="primary" @click="fetchSnapshots">重试</el-button>
        </div>

        <div class="yaob-card">
          <div class="yaob-card-title">快照记录 ({{ snapshotTotal }})</div>
          <el-table :data="snapshots" size="small" style="width: 100%" v-loading="snapshotLoading" empty-text="暂无快照记录">
            <el-table-column prop="id" label="ID" width="80" />
            <el-table-column prop="accountName" label="账号" width="100" />
            <el-table-column label="解析状态" width="130">
              <template #default="{ row }">
                <el-tag :type="parseTagType(row.parseStatus)" size="small" effect="plain">
                  {{ parseLabel(row.parseStatus) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="expectedCount" label="预期条数" width="90">
              <template #default="{ row }">{{ row.expectedCount ?? '-' }}</template>
            </el-table-column>
            <el-table-column prop="rawText" label="原文" min-width="260" show-overflow-tooltip />
            <el-table-column label="消息时间" width="150">
              <template #default="{ row }">{{ formatTime(row.messageTime) }}</template>
            </el-table-column>
            <el-table-column label="接收时间" width="150">
              <template #default="{ row }">{{ formatTime(row.receivedAt) }}</template>
            </el-table-column>
          </el-table>
          <el-pagination
            class="pagination"
            background
            layout="total, sizes, prev, pager, next, jumper"
            :page-sizes="[10, 20, 50]"
            :current-page="snapshotQuery.page"
            :page-size="snapshotQuery.pageSize"
            :total="snapshotTotal"
            @current-change="handleSnapshotPage"
            @size-change="handleSnapshotSize"
          />
        </div>
      </el-tab-pane>

      <!-- 同步任务列表 -->
      <el-tab-pane label="同步任务" name="tasks">
        <div class="yaob-card">
          <div class="filter-row">
            <el-input v-model="taskQuery.accountName" size="small" placeholder="账号名" clearable style="width: 130px;" @keyup.enter="handleTaskSearch" />
            <el-input v-model="taskQuery.symbol" size="small" placeholder="标的，如 BTCUSDT" clearable style="width: 160px;" @keyup.enter="handleTaskSearch" />
            <el-select v-model="taskQuery.status" size="small" placeholder="状态" clearable style="width: 130px;">
              <el-option v-for="s in taskStatuses" :key="s" :label="s" :value="s" />
            </el-select>
            <el-button size="small" type="primary" @click="handleTaskSearch">查询</el-button>
            <el-button size="small" @click="resetTaskQuery">重置</el-button>
          </div>
        </div>

        <div v-if="taskError" class="error-banner">
          {{ taskError }}
          <el-button size="small" link type="primary" @click="fetchTasks">重试</el-button>
        </div>

        <div class="yaob-card">
          <div class="yaob-card-title">同步任务 ({{ taskTotal }})</div>
          <el-table :data="tasks" size="small" style="width: 100%" v-loading="taskLoading" empty-text="暂无同步任务">
            <el-table-column prop="id" label="ID" width="80" />
            <el-table-column label="动作" width="90">
              <template #default="{ row }">
                <el-tag :type="actionTagType(row.action)" size="small" effect="plain">{{ row.action }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="symbol" label="标的" width="110">
              <template #default="{ row }">{{ row.symbol || '-' }}</template>
            </el-table-column>
            <el-table-column prop="direction" label="方向" width="80">
              <template #default="{ row }">{{ row.direction || '-' }}</template>
            </el-table-column>
            <el-table-column prop="planQty" label="计划数量" width="110">
              <template #default="{ row }">{{ row.planQty ?? '-' }}</template>
            </el-table-column>
            <el-table-column label="状态" width="100">
              <template #default="{ row }">
                <el-tag :type="statusTagType(row.status)" size="small" effect="plain">{{ row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="拒绝原因" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">
                <span v-if="row.rejectReason" class="reject-text">
                  {{ row.rejectRule ? row.rejectRule + '：' : '' }}{{ row.rejectReason }}
                </span>
                <span v-else>-</span>
              </template>
            </el-table-column>
            <el-table-column label="关联订单" min-width="160" show-overflow-tooltip>
              <template #default="{ row }">
                {{ row.clientOrderId || row.exchangeOrderId || '-' }}
              </template>
            </el-table-column>
            <el-table-column label="创建时间" width="150">
              <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="80" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-if="isRetryable(row.status)"
                  size="small"
                  link
                  type="primary"
                  :loading="retryingId === row.id"
                  @click="handleRetry(row)"
                >重试</el-button>
                <span v-else>-</span>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination
            class="pagination"
            background
            layout="total, sizes, prev, pager, next, jumper"
            :page-sizes="[10, 20, 50]"
            :current-page="taskQuery.page"
            :page-size="taskQuery.pageSize"
            :total="taskTotal"
            @current-change="handleTaskPage"
            @size-change="handleTaskSize"
          />
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getTgSnapshots,
  getTgSyncTasks,
  retryTgSyncTask,
  unwrapPage,
  type TgLogQuery,
  type TgSnapshotVO,
  type TgSyncTaskVO,
} from '@/api/tgFollow'

const activeTab = ref<'snapshots' | 'tasks'>('snapshots')

const parseStatuses = [
  { label: '已接收', value: 'RECEIVED' },
  { label: '解析成功', value: 'PARSED' },
  { label: '解析不完整', value: 'PARSE_INCOMPLETE' },
  { label: '过期', value: 'STALE' },
  { label: '已忽略', value: 'IGNORED' },
]
const taskStatuses = ['PENDING', 'SUCCESS', 'FAILED', 'REJECTED', 'SKIPPED']

function makeQuery(): TgLogQuery {
  return { page: 1, pageSize: 20, accountName: '', parseStatus: '', status: '', symbol: '' }
}

const snapshotQuery = reactive(makeQuery())
const taskQuery = reactive(makeQuery())

const snapshots = ref<TgSnapshotVO[]>([])
const snapshotTotal = ref(0)
const snapshotLoading = ref(false)
const snapshotError = ref('')

const tasks = ref<TgSyncTaskVO[]>([])
const taskTotal = ref(0)
const taskLoading = ref(false)
const taskError = ref('')
const retryingId = ref<number | null>(null)
const loadedTabs = ref<Record<string, boolean>>({})

function formatTime(value: string | null | undefined) {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}

function parseLabel(status: string) {
  return parseStatuses.find((s) => s.value === status)?.label || status
}

function parseTagType(status: string) {
  if (status === 'PARSED') return 'success'
  if (status === 'PARSE_INCOMPLETE' || status === 'STALE') return 'warning'
  if (status === 'IGNORED') return 'info'
  return 'primary'
}

function actionTagType(action: string) {
  if (action === 'OPEN') return 'success'
  if (action === 'CLOSE' || action === 'CLOSE_ALL') return 'danger'
  if (action === 'REVERSE') return 'warning'
  return 'info'
}

function statusTagType(status: string) {
  if (status === 'SUCCESS') return 'success'
  if (status === 'FAILED' || status === 'REJECTED') return 'danger'
  if (status === 'PENDING') return 'warning'
  return 'info'
}

function isRetryable(status: string) {
  return status === 'FAILED' || status === 'REJECTED'
}

async function fetchSnapshots() {
  snapshotLoading.value = true
  snapshotError.value = ''
  try {
    const res = await getTgSnapshots({
      page: snapshotQuery.page,
      pageSize: snapshotQuery.pageSize,
      accountName: snapshotQuery.accountName || undefined,
      parseStatus: snapshotQuery.parseStatus || undefined,
    })
    const page = unwrapPage<TgSnapshotVO>(res)
    snapshots.value = page.list
    snapshotTotal.value = page.total
  } catch {
    snapshotError.value = '快照列表加载失败'
  } finally {
    snapshotLoading.value = false
  }
}

async function fetchTasks() {
  taskLoading.value = true
  taskError.value = ''
  try {
    const res = await getTgSyncTasks({
      page: taskQuery.page,
      pageSize: taskQuery.pageSize,
      accountName: taskQuery.accountName || undefined,
      status: taskQuery.status || undefined,
      symbol: taskQuery.symbol || undefined,
    })
    const page = unwrapPage<TgSyncTaskVO>(res)
    tasks.value = page.list
    taskTotal.value = page.total
  } catch {
    taskError.value = '同步任务列表加载失败'
  } finally {
    taskLoading.value = false
  }
}

function handleSnapshotSearch() {
  snapshotQuery.page = 1
  fetchSnapshots()
}

function resetSnapshotQuery() {
  Object.assign(snapshotQuery, makeQuery())
  fetchSnapshots()
}

function handleSnapshotPage(page: number) {
  snapshotQuery.page = page
  fetchSnapshots()
}

function handleSnapshotSize(size: number) {
  snapshotQuery.pageSize = size
  snapshotQuery.page = 1
  fetchSnapshots()
}

function handleTaskSearch() {
  taskQuery.page = 1
  fetchTasks()
}

function handleTaskPage(page: number) {
  taskQuery.page = page
  fetchTasks()
}

function handleTaskSize(size: number) {
  taskQuery.pageSize = size
  taskQuery.page = 1
  fetchTasks()
}

function resetTaskQuery() {
  Object.assign(taskQuery, makeQuery())
  fetchTasks()
}

function handleTabChange(name: string | number) {
  if (name === 'tasks' && !loadedTabs.value.tasks) {
    loadedTabs.value.tasks = true
    fetchTasks()
  }
}

async function handleRetry(row: TgSyncTaskVO) {
  try {
    await ElMessageBox.confirm(`确定要重试同步任务 #${row.id}（${row.action} ${row.symbol || ''}）吗？`, '人工重试', { type: 'warning' })
  } catch { return }

  retryingId.value = row.id
  try {
    await retryTgSyncTask(row.id)
    ElMessage.success('已提交重试')
    await fetchTasks()
  } catch { /* handled */ } finally {
    retryingId.value = null
  }
}

onMounted(() => {
  loadedTabs.value.snapshots = true
  fetchSnapshots()
})
</script>

<style scoped>
.filter-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.pagination {
  margin-top: 14px;
  justify-content: flex-end;
}

.reject-text {
  color: #f56c6c;
  font-size: 12px;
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
