<script setup>
import { computed, ref } from 'vue'
import { condition } from './model.js'
import { isDate, shortcuts } from './dates.js'
const props = defineProps({ title: String, ds: Object })
const filter = defineModel()
const columns = computed(() => props.ds.fields.filter((f) => f.filter))
const field = (r) => columns.value.find((f) => f.id === r.id)
const dateRule = (r) => isDate(field(r))
const numberRule = (r) => ['BIGINT', 'INT', 'DECIMAL'].includes(field(r)?.type)
const names = {
  '=': '等于',
  '<>': '不等于',
  '>': '大于',
  '>=': '大于等于',
  '<': '小于',
  '<=': '小于等于',
  BETWEEN: '介于',
  LIKE: '匹配 LIKE',
  CONTAINS: '包含',
  'IS NULL': '为空',
  'IS NOT NULL': '不为空',
}
const dateNames = { '>': '晚于', '>=': '不早于', '<': '早于', '<=': '不晚于' }
function operators(r) {
  if (field(r)?.type === 'BOOLEAN') return ['=', '<>', 'IS NULL', 'IS NOT NULL']
  const ops = ['=', '<>', '>', '>=', '<', '<=', 'BETWEEN']
  if (!dateRule(r)) ops.push('IN', 'NOT IN')
  if (!dateRule(r) && !numberRule(r)) ops.push('CONTAINS', 'LIKE')
  if (!ops.includes(r.op) && !r.op.includes('NULL')) ops.push(r.op)
  return [...ops, 'IS NULL', 'IS NOT NULL']
}
function changeField(r) {
  r.preset = null
  const wasRange = r.op === 'BETWEEN' && r.end !== undefined && /^\d{4}-/.test(r.value)
  if (dateRule(r) && wasRange) return
  Object.assign(r, { op: dateRule(r) ? 'BETWEEN' : '=', value: '', end: '' })
}
function add() {
  const f = columns.value.find((f) => !filter.value.rules.some((r) => r.id === f.id)) || columns.value[0]
  filter.value.rules.push({ id: f.id, op: isDate(f) ? 'BETWEEN' : '=', value: '', end: '' })
}
function pick(r, [start, end]) {
  Object.assign(r, { op: 'BETWEEN', value: start, end, preset: null })
}
function dynamic(r, name) {
  Object.assign(r, { preset: name, value: null, end: null })
}
function inputType(r) {
  if (['IN', 'NOT IN', 'LIKE'].includes(r.op)) return 'text'
  return dateRule(r) ? 'date' : numberRule(r) ? 'number' : 'text'
}
const error = ref('')
function manual() {
  error.value = ''
  try {
    if (!filter.value.sql && filter.value.rules.some(r => r.preset))
      throw Error('动态日期不会转成固定 SQL。请自行填写表达式，或切回条件配置保留动态规则。')
    if (!filter.value.sql) filter.value.sql = condition(filter.value, props.ds)
  } catch (e) {
    error.value = e.message
  }
  filter.value.manual = true
}
</script>
<template>
  <div class="bar">
    <h3>{{ $zh(title) }}</h3>
    <div class="switcher">
      <button :class="{ on: !filter.manual }" @click="filter.manual = false">条件配置</button>
      <button :class="{ on: filter.manual }" @click="manual">自定义 SQL</button>
    </div>
  </div>
  <template v-if="filter.manual">
    <textarea
      v-model="filter.sql"
      :aria-label="title + ' SQL'"
      spellcheck="false"
      rows="3"
      placeholder="填写 WHERE 后的表达式，留空表示不限制"
    ></textarea>
    <div class="hint">可用字段　{{ columns.map((f) => f.id).join('、') || '无' }}　·　仅当前模式生效</div>
    <small v-if="error && !filter.sql">{{ $zh(error) }}</small>
  </template>
  <template v-else>
    <div class="rule" v-for="(r, i) in filter.rules" :key="i">
      <select aria-label="筛选字段" v-model="r.id" @change="changeField(r)">
        <option v-for="f in columns" :value="f.id">{{ f.label }}</option>
      </select>
      <select aria-label="运算符" v-model="r.op" @change="r.preset = null">
        <option v-for="op in operators(r)" :value="op">
          {{ $zh((dateRule(r) && dateNames[op]) || names[op] || op) }}
        </option>
      </select>
      <div class="values">
        <template v-if="!r.op.includes('NULL')">
          <div v-if="r.preset" class="rule-value dynamic-range">
            <strong>动态 · {{ r.preset }}</strong>
            <span class="hint">{{ shortcuts()[r.preset]?.join(' 至 ') }}</span>
            <button class="link" @click="pick(r, shortcuts()[r.preset])">改为固定日期</button>
          </div>
          <div v-else class="rule-value">
            <select v-if="field(r)?.type === 'BOOLEAN'" v-model="r.value" aria-label="过滤值">
              <option disabled value="">请选择</option><option value="TRUE">是</option><option value="FALSE">否</option>
            </select>
            <input v-else
              :type="inputType(r)"
              :step="numberRule(r) ? 'any' : undefined"
              v-model="r.value"
              :aria-label="dateRule(r) ? (r.op === 'BETWEEN' ? '开始日期' : '筛选日期') : '过滤值'"
              :placeholder="r.op.includes('IN') ? '多个值用逗号分隔' : r.op === 'BETWEEN' ? '起始值' : '输入值'"
            />
            <template v-if="r.op === 'BETWEEN'">
              <span class="hint">至</span>
              <input
                :type="inputType(r)"
                :step="numberRule(r) ? 'any' : undefined"
                v-model="r.end"
                :aria-label="dateRule(r) ? '结束日期（含当天）' : '结束值'"
                placeholder="结束值"
              />
            </template>
          </div>
          <div class="presets" v-if="dateRule(r) && r.op === 'BETWEEN'">
            <button
              v-if="ds.source === 'ads.research_output' && r.id !== 'dt'"
              @click="pick(r, ['2025-01-01', '2025-12-31'])"
            >
              示例年度 2025
            </button>
            <button v-for="name in Object.keys(shortcuts())" :aria-pressed="r.preset === name" :class="{on:r.preset===name}" @click="dynamic(r, name)">{{ name }}</button>
          </div>
          <span class="hint" v-if="r.id === 'dt'">与来源分区条件同时生效</span>
        </template>
      </div>
      <button class="link" @click="filter.rules.splice(i, 1)">移除</button>
    </div>
    <div class="actions">
      <button class="link" :disabled="!columns.length" @click="add">＋ 添加条件</button>
      <span v-if="!filter.rules.length && columns.some(isDate)" class="hint"
        >选择日期字段后可直接设置日期范围</span
      >
      <select v-if="filter.rules.length > 1" style="width: auto" aria-label="匹配方式" v-model="filter.join">
        <option value="AND">全部符合 AND</option>
        <option value="OR">任一符合 OR</option>
      </select>
    </div>
  </template>
</template>
