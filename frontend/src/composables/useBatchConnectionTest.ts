import { computed, onScopeDispose, reactive, ref, watch, type Ref } from 'vue'
import { errorMessage } from '../api/client'

interface ConnectionResult {
  passed: boolean
  message: string
}

export function useBatchConnectionTest<T extends { id: string }>(items: Ref<T[]>) {
  const selectedIds = reactive(new Set<string>())
  const results = reactive(new Map<string, ConnectionResult>())
  const running = ref(false)
  const pendingId = ref('')
  const summary = ref('')
  const allSelected = computed(() => items.value.length > 0 && selectedIds.size === items.value.length)
  let disposed = false

  onScopeDispose(() => { disposed = true })

  watch(items, (available) => {
    const ids = new Set(available.map(item => item.id))
    for (const id of selectedIds) if (!ids.has(id)) selectedIds.delete(id)
    for (const id of results.keys()) if (!ids.has(id)) results.delete(id)
  })

  function toggle(id: string, event: Event) {
    if ((event.target as HTMLInputElement).checked) selectedIds.add(id)
    else selectedIds.delete(id)
  }

  function toggleAll(checked: boolean) {
    selectedIds.clear()
    if (checked) for (const item of items.value) selectedIds.add(item.id)
  }

  async function run(test: (item: T) => Promise<ConnectionResult>, refresh: () => Promise<void>) {
    const targets = items.value.filter(item => selectedIds.has(item.id))
    if (running.value || !targets.length) return

    running.value = true
    results.clear()
    let passed = 0
    try {
      // 逐项使用现有连接检查，避免整批占满网关的并发连接额度。
      for (const [index, item] of targets.entries()) {
        if (disposed) return
        pendingId.value = item.id
        summary.value = `正在测试 ${index + 1}/${targets.length}`
        let outcome: ConnectionResult
        try {
          outcome = await test(item)
        } catch (cause) {
          outcome = { passed: false, message: errorMessage(cause) }
        }
        results.set(item.id, outcome)
        if (outcome.passed) passed++
      }
      if (disposed) return
      pendingId.value = ''
      summary.value = `测试完成 · 通过 ${passed} 项，失败 ${targets.length - passed} 项`
      await refresh()
    } finally {
      pendingId.value = ''
      running.value = false
    }
  }

  return { selectedIds, allSelected, results, running, pendingId, summary, toggle, toggleAll, run }
}
