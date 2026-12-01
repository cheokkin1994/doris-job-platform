<script setup>
defineProps({ page: Number, total: Number, size: {type: Number, default: 20}, busy: Boolean })
const emit=defineEmits(['change'])
</script>
<template><div class="actions spaced"><button :disabled="busy || page <= 1" @click="emit('change',page-1)">上一页</button><span class="muted">第 {{ page }} 页 · 共 {{ total }} 条</span><button :disabled="busy || page*size>=total" @click="emit('change',page+1)">下一页</button></div></template>
