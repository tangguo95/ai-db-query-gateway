<script setup lang="ts">
defineProps<{
  count: number
  allSelected: boolean
  running: boolean
  summary: string
  disabled?: boolean
}>()

defineEmits<{ toggleAll: [checked: boolean]; test: [] }>()
</script>

<template>
  <div class="batch-toolbar">
    <label class="select-all">
      <input
        type="checkbox"
        :checked="allSelected"
        :indeterminate="count > 0 && !allSelected"
        :disabled="running || disabled"
        @change="$emit('toggleAll', ($event.target as HTMLInputElement).checked)"
      />
      全选
    </label>
    <span>已选 {{ count }} 项</span>
    <el-button type="primary" plain :loading="running" :disabled="!count || running || disabled" @click="$emit('test')">
      批量测试并启用
    </el-button>
    <span role="status">{{ summary }}</span>
  </div>
</template>

<style scoped>
.batch-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 16px; padding: 12px 20px; border-bottom: 1px solid var(--line); font-size: 13px; color: var(--text-soft); }
.select-all { display: inline-flex; align-items: center; gap: 6px; }
</style>
