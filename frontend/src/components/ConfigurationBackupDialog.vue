<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api, errorMessage, exportConfigurationBackup, normalizeList } from '../api/client'
import type { ConfigurationBackupSelection } from '../api/client'

const emit = defineEmits<{ close: [] }>()
const scope = ref<'all' | 'custom'>('all')
const password = ref('')
const confirmation = ref('')
const busy = ref(false)
const loading = ref(false)
const loaded = ref(false)
const loadError = ref('')
const error = ref('')

const groups = [
  { key: 'dataSourceIds', label: '数据源' },
  { key: 'serverIds', label: 'Linux 服务器' },
  { key: 'clusterIds', label: 'Kubernetes 集群' },
  { key: 'tokenIds', label: '访问令牌配置' }
] as const
const selection = reactive<ConfigurationBackupSelection>({
  dataSourceIds: [],
  serverIds: [],
  clusterIds: [],
  tokenIds: [],
  securitySettings: false,
  adminProfile: false
})
const options = ref<Record<(typeof groups)[number]['key'], { id: string; name: string }[]>>({
  dataSourceIds: [], serverIds: [], clusterIds: [], tokenIds: []
})
const hasSelection = computed(() => selection.securitySettings || selection.adminProfile
  || groups.some(({ key }) => selection[key].length > 0))

async function loadResources() {
  if (loaded.value || loading.value) return
  loading.value = true
  loadError.value = ''
  try {
    const [dataSources, servers, clusters, tokens] = await Promise.all([
      api.dataSources(), api.servers(), api.kubernetesClusters(), api.tokens()
    ])
    options.value = {
      dataSourceIds: normalizeList(dataSources).items,
      serverIds: servers,
      clusterIds: clusters,
      tokenIds: normalizeList(tokens).items
    }
    loaded.value = true
  } catch (cause) {
    loadError.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

watch(scope, (value) => {
  error.value = ''
  if (value === 'custom') void loadResources()
})

async function submit() {
  if (busy.value || (scope.value === 'custom' && (!loaded.value || !hasSelection.value))) return
  error.value = ''
  if (password.value.length < 12 || password.value.length > 256) {
    error.value = '备份密码需为 12–256 个字符'
    return
  }
  if (password.value !== confirmation.value) {
    error.value = '两次输入的备份密码不一致'
    return
  }
  busy.value = true
  try {
    const file = await exportConfigurationBackup(password.value, scope.value === 'custom' ? selection : undefined)
    const url = URL.createObjectURL(file)
    const link = document.createElement('a')
    link.href = url
    link.download = '网关配置备份-' + new Date().toLocaleDateString('sv-SE') + '.gwbackup'
    document.body.appendChild(link)
    link.click()
    link.remove()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    ElMessage.success('配置备份已导出，请妥善保存备份密码')
    emit('close')
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" title="导出配置" width="min(560px, calc(100vw - 32px))"
    :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" @close="emit('close')">
    <el-form label-position="top" @submit.prevent="submit">
      <el-form-item label="导出范围">
        <el-radio-group v-model="scope" :disabled="busy">
          <el-radio value="all">全部配置</el-radio>
          <el-radio value="custom">自选资源</el-radio>
        </el-radio-group>
      </el-form-item>
      <p v-if="scope === 'all'" class="backup-note">
        包含数据源、Linux 服务器、Kubernetes 集群、访问令牌配置、安全设置和管理员资料。
      </p>
      <template v-else>
        <div v-if="loadError" class="load-error" role="alert">
          <span>{{ loadError }}</span>
          <el-button link type="primary" @click="loadResources">重试</el-button>
        </div>
        <div class="resource-grid">
          <el-form-item v-for="group in groups" :key="group.key" :label="group.label">
            <el-select v-model="selection[group.key]" multiple filterable clearable collapse-tags
              collapse-tags-tooltip :loading="loading" :disabled="busy || !loaded"
              :aria-label="group.label" placeholder="选择资源" no-data-text="暂无资源">
              <el-option v-for="item in options[group.key]" :key="item.id" :label="item.name" :value="item.id" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item>
          <el-checkbox v-model="selection.securitySettings" :disabled="busy">安全设置</el-checkbox>
          <el-checkbox v-model="selection.adminProfile" :disabled="busy">管理员资料</el-checkbox>
        </el-form-item>
      </template>
      <p class="backup-note">
        连接凭据随所选资源加密保存。访问令牌仅导出名称、权限、作用域和有效期。
      </p>
      <el-form-item label="备份密码">
        <el-input v-model="password" type="password" show-password autocomplete="new-password"
          :maxlength="256" :disabled="busy" placeholder="至少 12 个字符" />
      </el-form-item>
      <el-form-item label="确认备份密码">
        <el-input v-model="confirmation" type="password" show-password autocomplete="new-password"
          :maxlength="256" :disabled="busy" placeholder="再次输入备份密码" />
      </el-form-item>
      <p v-if="error" class="text-red" role="alert">{{ error }}</p>
    </el-form>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">取消</el-button>
      <el-button type="primary" :loading="busy" :disabled="scope === 'custom' && (!loaded || !hasSelection)"
        @click="submit">加密并导出</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.backup-note { color: var(--text-soft); line-height: 1.7; margin: 0 0 16px; }
.resource-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0 16px; }
.resource-grid .el-select { width: 100%; }
.load-error { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 14px; }
</style>
