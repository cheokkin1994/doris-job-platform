<script setup>
defineProps({ result: Object })
</script>
<template>
  <div v-if="result" class="result">
    <p class="muted">{{ result.rows.length }} 行 · {{ result.elapsedMs }} ms · {{ result.demo ? '本地演示查询' : 'Doris 查询' }}<span v-if="result.truncated"> · 结果已截断，仅展示行数上限内的数据</span></p>
    <div class="table-scroll"><table><thead><tr><th v-for="(column, i) in result.columns" :key="i" scope="col">{{ column }}</th></tr></thead><tbody><tr v-for="(row, i) in result.rows" :key="i"><td v-for="(value, j) in row" :key="j">{{ value === null ? 'NULL' : value }}</td></tr></tbody></table></div>
    <p v-if="!result.rows.length" class="empty">查询完成，返回 0 行。</p>
  </div>
</template>
