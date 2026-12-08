<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  errorMessage, importConfigurationBackup, previewConfigurationBackup,
  type ConfigurationBackupPreview, type ConfigurationBackupSelection, type ConfigurationImportItem
} from '../api/client'

const emit = defineEmits<{ close: []; imported: [] }>()
const password = ref('')
const file = ref<File | null>(null)
const encodedFile = ref('')
const preview = ref<ConfigurationBackupPreview | null>(null)
const results = ref<ConfigurationImportItem[] | null>(null)
const mode = ref<'all' | 'custom'>('all')
const selection = reactive<ConfigurationBackupSelection>({
  dataSourceIds: [], serverIds: [], clusterIds: [], tokenIds: [], securitySettings: false, adminProfile: false
})
const confirmCloudDataRisk = ref(false)
const busy = ref(false)
const error = ref('')
const warning = ref('')

const groupDefinitions = [
  { key: 'dataSourceIds', source: 'dataSources', label: '数据源' },
  { key: 'serverIds', source: 'servers', label: 'Linux 服务器' },
  { key: 'clusterIds', source: 'kubernetesClusters', label: 'Kubernetes 集群' },
  { key: 'tokenIds', source: 'tokens', label: '访问令牌' }
] as const

const groups = computed(() => groupDefinitions.map(group => ({
  ...group, resources: preview.value?.[group.source] ?? []
})).filter(group => group.resources.length > 0))
const selectedCount = computed(() => groups.value.reduce((sum, group) => sum + selection[group.key].length, 0)
  + Number(selection.securitySettings) + Number(selection.adminProfile))
const needsTokenConfirmation = computed(() => mode.value === 'all'
  ? Boolean(preview.value?.tokens.length)
  : selection.tokenIds.length > 0)

const typeLabels: Record<ConfigurationImportItem['type'], string> = {
  DATASOURCE: '数据源', SERVER: 'Linux 服务器', KUBERNETES: 'Kubernetes 集群',
  TOKEN: '访问令牌', SECURITY: '设置', PROFILE: '资料'
}
const statusLabels: Record<ConfigurationImportItem['status'], string> = {
  IMPORTED: '已恢复', SKIPPED: '已跳过', FAILED: '未完成'
}

function chooseFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0] ?? null
}

function resetPreview() {
  preview.value = null
  file.value = null
  encodedFile.value = ''
  password.value = ''
  error.value = ''
  mode.value = 'all'
  confirmCloudDataRisk.value = false
  for (const group of groupDefinitions) selection[group.key] = []
  selection.securitySettings = false
  selection.adminProfile = false
}

async function readBackup() {
  if (busy.value) return
  error.value = ''
  const backup = file.value
  if (!backup || backup.size === 0 || backup.size > 12 * 1024 * 1024) {
    error.value = '请选择不超过 12 MiB 的网关备份文件'
    return
  }
  if (password.value.length < 12 || password.value.length > 256) {
    error.value = '备份密码需为 12–256 个字符'
    return
  }

  busy.value = true
  try {
    const bytes = new Uint8Array(await backup.arrayBuffer())
    let binary = ''
    for (let i = 0; i < bytes.length; i += 8192) binary += String.fromCharCode(...bytes.subarray(i, i + 8192))
    const encoded = btoa(binary)
    preview.value = await previewConfigurationBackup(password.value, encoded)
    encodedFile.value = encoded
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    busy.value = false
  }
}

async function restoreBackup() {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    const response = await importConfigurationBackup(password.value, encodedFile.value,
      mode.value === 'all' ? undefined : selection, confirmCloudDataRisk.value)
    results.value = response.items
    warning.value = response.warning ?? ''
    resetPreview()
    emit('imported')
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    busy.value = false
  }
}

async function copyToken(token: string) {
  try {
    await navigator.clipboard.writeText(token)
    ElMessage.success('已复制令牌')
  } catch {
    ElMessage.error('请选中并手动复制令牌')
  }
}
</script>

<template>
  <el-dialog :model-value="true" title="导入配置" width="min(640px, 94vw)"
    :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" @close="emit('close')">
    <template v-if="results">
      <p class="backup-note">已恢复 {{ results.filter(i => i.status === 'IMPORTED').length }} 项，
        已跳过 {{ results.filter(i => i.status === 'SKIPPED').length }} 项，
        未完成 {{ results.filter(i => i.status === 'FAILED').length }} 项。</p>
      <p v-if="results.some(item => item.token)" class="backup-note">新令牌只在此处显示一次，关闭前请保存。</p>
      <p v-if="warning" class="text-amber" role="status">{{ warning }}</p>
      <div class="backup-list">
        <div v-for="(item, index) in results" :key="index" class="backup-result">
          <strong>{{ typeLabels[item.type] }} · {{ item.name }}</strong>
          <span :class="{ 'text-red': item.status === 'FAILED' }">{{ statusLabels[item.status] }} · {{ item.message }}</span>
          <div v-if="item.token" class="token-value">
            <el-input :model-value="item.token" readonly :aria-label="`${item.name}的新令牌`" />
            <el-button @click="copyToken(item.token)">复制令牌</el-button>
          </div>
        </div>
      </div>
    </template>

    <template v-else-if="preview">
      <p class="backup-note">{{ preview.version === 1 ? '旧版数据源备份' : '网关配置备份' }} · {{ file?.name }}</p>
      <el-radio-group v-model="mode" :disabled="busy" aria-label="恢复范围">
        <el-radio-button value="all">恢复全部</el-radio-button>
        <el-radio-button value="custom">自选资源</el-radio-button>
      </el-radio-group>
      <div class="backup-list resource-list">
        <section v-for="group in groups" :key="group.key" class="resource-group">
          <div class="resource-heading">
            <strong>{{ group.label }}（{{ group.resources.length }}）</strong>
            <el-button v-if="mode === 'custom'" link type="primary" :disabled="busy"
              @click="selection[group.key] = selection[group.key].length === group.resources.length
                ? [] : group.resources.map(item => item.id)">
              {{ selection[group.key].length === group.resources.length ? '取消全选' : '全选' }}
            </el-button>
          </div>
          <el-checkbox-group v-if="mode === 'custom'" v-model="selection[group.key]" :disabled="busy"
            :aria-label="group.label">
            <el-checkbox v-for="item in group.resources" :key="item.id" :value="item.id" :label="item.name" />
          </el-checkbox-group>
          <p v-else>{{ group.resources.map(item => item.name).join('、') }}</p>
        </section>
        <section v-if="preview.securitySettings || preview.adminProfile" class="resource-group">
          <strong>其他配置</strong>
          <template v-if="mode === 'custom'">
            <el-checkbox v-if="preview.securitySettings" v-model="selection.securitySettings" :disabled="busy" label="安全设置" />
            <el-checkbox v-if="preview.adminProfile" v-model="selection.adminProfile" :disabled="busy" label="管理员资料" />
          </template>
          <p v-else>{{ [preview.securitySettings && '安全设置', preview.adminProfile && '管理员资料'].filter(Boolean).join('、') }}</p>
        </section>
      </div>
      <p class="backup-note">已存在的资源会跳过。选中的安全设置和管理员资料会覆盖当前值。</p>
      <el-checkbox v-if="needsTokenConfirmation" v-model="confirmCloudDataRisk" :disabled="busy" class="token-confirm">
        我确认新签发的令牌查询结果可能发送给云端 AI
      </el-checkbox>
    </template>

    <template v-else>
      <p class="backup-note">选择加密备份文件，可恢复全部配置或挑选需要的资源。支持旧版数据源备份。</p>
      <el-form label-position="top" @submit.prevent="readBackup">
        <el-form-item label="备份文件">
          <input type="file" accept=".gwbackup" :disabled="busy" aria-label="备份文件" @change="chooseFile" />
        </el-form-item>
        <el-form-item label="备份密码">
          <el-input v-model="password" type="password" show-password autocomplete="off" aria-label="备份密码"
            :maxlength="256" :disabled="busy" placeholder="请输入备份文件的密码" />
        </el-form-item>
      </el-form>
    </template>
    <p v-if="error" class="text-red" role="alert">{{ error }}</p>

    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">{{ results ? '完成' : '取消' }}</el-button>
      <el-button v-if="preview" :disabled="busy" @click="resetPreview">更换文件</el-button>
      <el-button v-if="preview" type="primary" :loading="busy"
        :disabled="(mode === 'custom' && selectedCount === 0) || (needsTokenConfirmation && !confirmCloudDataRisk)"
        @click="restoreBackup">确认导入{{ mode === 'custom' ? `（${selectedCount} 项）` : '' }}</el-button>
      <el-button v-else-if="!results" type="primary" :loading="busy" @click="readBackup">读取备份</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.backup-note { color: var(--text-soft); line-height: 1.65; margin: 0 0 14px; overflow-wrap: anywhere; }
.backup-list { max-height: min(43vh, 420px); overflow: auto; }
.resource-list { margin: 12px 0; border-top: 1px solid var(--line); }
.resource-group, .backup-result { padding: 10px 0; border-bottom: 1px solid var(--line); overflow-wrap: anywhere; }
.resource-heading, .token-value { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.resource-group p { margin: 4px 0 0; color: var(--text-dim); }
.resource-group .el-checkbox { display: flex; width: fit-content; max-width: 100%; height: auto; margin: 5px 0; }
.resource-group :deep(.el-checkbox__label), .token-confirm :deep(.el-checkbox__label) { white-space: normal; }
.backup-result { display: flex; flex-direction: column; gap: 5px; }
.backup-result strong, .resource-group strong { color: var(--text); }
input[type=file] { color: var(--text); max-width: 100%; }
</style>
