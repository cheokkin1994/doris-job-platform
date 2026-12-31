<script setup>
import { partitionModes, resolvePartitionRule } from './dates.js'
import { computed, ref } from 'vue'
import { partitionDays, partitionLabel } from './model.js'

const props = defineProps({ dataset: Object, inherited: Object, trial: Boolean })
const choice = defineModel()
const expanded = ref(false)
const days = computed(() => partitionDays(props.dataset))
const effective = computed(() => choice.value || props.inherited || { partition: '最新分区' })
const matching = computed(() => {
  const { partition, start, end } = resolvePartitionRule(effective.value)
  if (partition === '最新分区') return days.value.slice(0, 1)
  if (partition === '指定分区') return days.value.filter((day) => day === start)
  if (partition === '分区范围') return days.value.filter((day) => day >= start && day <= end)
  return days.value
})
function change(partition) {
  choice.value = partition ? { partition } : null
  if (['指定分区', '分区范围'].includes(partition)) choice.value.start = days.value[0]
  if (partition === '分区范围') choice.value.end = days.value[0]
}
</script>

<template>
  <div v-if="trial && dataset.partitionColumn" class="partition-summary">
    <span>生产分区　{{ effective.partition }}（{{ matching.join('、') || '无匹配分区' }}）</span>
    <span v-if="choice">仅本次</span>
    <button class="link" :aria-expanded="expanded" @click="expanded = !expanded">
      {{ expanded ? '收起' : '修改' }}
    </button>
  </div>
  <div v-if="dataset.partitionColumn && (!trial || expanded)" class="partition-picker" :class="{ override: trial }">
    <label
      >{{ trial ? '本次分区读取（不保存）' : '分区读取策略' }}
      <select
        :aria-label="trial ? '本次分区读取' : '分区读取策略'"
        :value="choice?.partition || (trial ? '' : '最新分区')"
        @change="change($event.target.value)"
      >
        <option v-if="trial" value="">沿用指标：{{ $zh(partitionLabel(inherited)) }}</option>
        <option v-for="label in partitionModes" :key="label" :value="label">{{ $zh(label) }}</option>
      </select>
    </label>
    <label v-if="choice?.partition === '指定分区'"
      ><span class="required-mark">指定日期</span><select aria-required="true" v-model="choice.start" aria-label="指定分区日期">
        <option v-for="day in days" :key="day">{{ day }}</option>
      </select>
    </label>
    <template v-if="choice?.partition === '分区范围'">
      <label><span class="required-mark">分区起日</span><input aria-required="true" type="date" v-model="choice.start" /></label>
      <label><span class="required-mark">分区止日</span><input aria-required="true" type="date" v-model="choice.end" /></label>
    </template>
    <span v-if="!trial" class="hint" role="status"
      >实际分区 {{ dataset.partitionColumn }}　<b>{{ matching.join('、') || '无匹配分区' }}</b></span
    >
  </div>
</template>

<style scoped>
.partition-summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  margin-left: auto;
}
.override {
  width: 100%;
  border-top: 1px solid #d6e3f8;
  padding-top: 12px;
}

.partition-picker {
  display: flex;
  flex-wrap: wrap;
  align-items: end;
  gap: 12px 18px;
}
.partition-picker label:first-child {
  min-width: min(260px, 100%);
}
.partition-picker .hint {
  padding: 9px 0;
}
.partition-picker b {
  color: #214a7e;
}
</style>
