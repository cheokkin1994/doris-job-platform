<script setup>
defineProps({ page: Number, total: Number, size: {type: Number, default: 20}, busy: Boolean })
const emit=defineEmits(['change'])
</script>
<template><div class="actions spaced"><button type="button" :disabled="busy || page <= 1" @click="emit('change',page-1)">上一页</button><span class="muted">第 {{ total ? (page - 1) * size + 1 : 0 }}–{{ Math.min(page * size, total) }} 条，共 {{ total }} 条 · 每页 {{ size }} 条 · 第 {{ page }} / {{ Math.max(1, Math.ceil(total / size)) }} 页</span><button type="button" :disabled="busy || page*size>=total" @click="emit('change',page+1)">下一页</button></div></template>
