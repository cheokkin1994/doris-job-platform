<script setup>
defineProps({ label: String, count: Number, total: Number })
defineEmits(['select'])
</script>

<template>
  <span class="selection-actions" role="group" :aria-label="label">
    <span class="hint">{{ count }}/{{ total }}</span>
    <button type="button" class="link" :disabled="count === total" @click="$emit('select', true)">全选</button>
    <button type="button" class="link" :disabled="!count" @click="$emit('select', false)">取消全选</button>
  </span>
</template>

<style scoped>
.selection-actions {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  white-space: nowrap;
  font-weight: 400;
}
.selection-actions .hint { font-variant-numeric: tabular-nums; }
.selection-actions button:disabled { cursor: default; text-decoration: none; }
</style>
