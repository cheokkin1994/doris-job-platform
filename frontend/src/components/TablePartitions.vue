<script setup>
import { computed, ref } from 'vue'
import { dailyRows, gaps } from './partitionDays'
const props = defineProps({ rows: Array, properties: Array, labels: Object })
defineEmits(['refresh'])
const term = ref(''), start = ref(''), end = ref(''), empty = ref(false)
const policy = computed(() => props.properties.filter(p => p.key.startsWith('dynamic_partition.')))
const days = computed(() => dailyRows(props.rows))
const from = computed(() => start.value || days.value?.[0].date)
const to = computed(() => end.value || days.value?.at(-1).date)
const invalid = computed(() => from.value > to.value)
const missing = computed(() => days.value && !invalid.value ? gaps(days.value, from.value, to.value) : [])
const visible = computed(() => {
  const query = term.value.trim().toLowerCase()
  return (days.value || props.rows).filter(r =>
    (!days.value || (r.date >= from.value && r.date <= to.value)) &&
    (!empty.value || String(r.RowCount) === '0') &&
    (r.PartitionName + ' ' + r.Range).toLowerCase().includes(query))
})
</script>
<template>
  <div class="tools">
    <strong>分区字段 · {{ rows[0]?.PartitionKey || '—' }}</strong>
    <span>动态分区 · {{ policy.find(p => p.key === 'dynamic_partition.enable')?.value === 'true' ? '已启用' : policy.length ? '未启用' : '未配置' }}</span>
    <button @click="$emit('refresh')">刷新分区管理</button>
  </div>
  <details v-if="policy.length">
    <summary>查看动态分区策略</summary>
    <div class="tools"><span v-for="p in policy" :key="p.key">{{ $zh(labels[p.key] || p.key) }} · {{ p.value }}</span></div>
  </details>
  <div class="tools">
    <input type="search" v-model="term" placeholder="搜索分区名、日期" aria-label="搜索分区名、日期" />
    <template v-if="days">
      <label>开始日期 <input type="date" v-model="start" /></label>
      <label>结束日期 <input type="date" v-model="end" /></label>
    </template>
    <label><input type="checkbox" v-model="empty" /> 仅看估算 0 行</label>
    <button @click="term = start = end = ''; empty = false">重置</button>
  </div>
  <p v-if="!days">仅对可识别的单列日分区检查日期缺口。</p>
  <p v-else-if="invalid" role="alert">开始日期不能晚于结束日期</p>
  <div v-else class="report" role="status">
    日分区检查 · {{ from }} 至 {{ to }}（含首尾，不受搜索和行数筛选影响）
    <strong v-if="missing.length">缺失日期 · {{ missing.join('、') }}</strong>
    <span v-else>未发现缺失日期</span>
  </div>
  <p>共 {{ visible.length }} 个分区 · 行数来自 Doris 元数据，估算 0 行不代表实际无数据。</p>
  <div class="scroll">
    <table>
      <thead><tr><th>分区</th><th>{{ days ? '分区日期' : '范围' }}</th><th>分桶数</th><th>数据量</th><th>估算行数</th></tr></thead>
      <tbody><tr v-for="r in visible" :key="r.PartitionName">
        <td>{{ r.PartitionName }}</td><td :title="r.Range">{{ r.date || r.Range || '—' }}</td>
        <td>{{ r.Buckets }}</td><td>{{ r.DataSize }}</td><td>{{ r.RowCount ?? '—' }}</td>
      </tr></tbody>
    </table>
  </div>
</template>
<style scoped>
.tools, label { display:flex; align-items:center; gap:10px; flex-wrap:wrap }
.tools { margin:14px 0; font-size:13px }
input { width:auto }
summary { cursor:pointer; color:#2455a4 }
p, .report { font-size:13px; color:#475467 }
.report { background:#f5f7fa; padding:12px; border-radius:8px; max-height:120px; overflow:auto }
.report strong { display:block; color:#983b11; margin-top:6px }
.scroll { overflow:auto; max-height:55vh }
td, th { white-space:nowrap }
</style>
