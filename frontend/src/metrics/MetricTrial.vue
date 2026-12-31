<script setup>
import { fieldLabel } from './fieldLabel.js'
import { partitionModes as modes, trialPartitions } from './dates.js'
import { computed, ref, watch, nextTick } from 'vue'
import { api } from '../api'
import { emptyFilter, condition } from './model'
import FilterBox from './FilterBox.vue'
import SelectionActions from './SelectionActions.vue'

const props = defineProps({
  draft: Object,
  fields: Array,
  source: Object,
  catalog: Array,
  published: Boolean,
  pendingDraft: Boolean,
})
defineEmits(['edit', 'publish', 'draft-trial'])
const config = props.draft.config
const partition = config.partition
const derived = config.calculation.mode === 'DERIVED'
const overrides = ref({})
const strategy = ref('shared')
const shared = ref({ mode: 'LATEST', start: '', end: '' })
const strategies = { shared: '统一设置', inherit: '沿用各指标设置', individual: '分别设置' }
const sources = new Map()
function collect(c) {
  for (const id of Object.values(c.bindings || {})) {
    const node = props.catalog.find((d) => d.id === id)
    if (!node || sources.has(id)) continue
    sources.set(id, node)
    collect(node.config)
    overrides.value[id] = { column: node.config.partition?.column, mode: '', start: null, end: null }
  }
}
collect(config)
const leaves = [...sources.values()].filter((d) => d.datasetId)
const hasPartitions = leaves.some((d) => d.config.partition?.column)
const mode = ref(''),
  start = ref(''),
  end = ref(''),
  groups = ref([]),
  extra = ref(emptyFilter())
const busy = ref(false),
  error = ref(''),
  result = ref(null),
  output = ref(null)
const allowed = derived
  ? config.dimensions.map((name) => ({ name }))
  : props.fields.filter((f) => config.dimensions.includes(f.name))
const scope = computed(() => ({
  fields: props.fields.map((f) => ({
    ...f,
    filter: f.filter && (config.trialFields === null || config.trialFields.includes(f.name)),
  })),
}))
const fixed = computed(() => !derived && condition(config.fixedFilter, { fields: props.fields }))
const direct = config.calculation.mode === 'DIRECT'
const calc = config.calculation
const formula =
  calc.expression ||
  (direct
    ? calc.field
    : calc.function === 'COUNT DISTINCT'
    ? 'COUNT(DISTINCT ' + calc.field + ')'
    : calc.function + '(' + calc.field + ')')
const format = new Intl.NumberFormat('zh-CN', {
  minimumFractionDigits: config.digits,
  maximumFractionDigits: config.digits,
})
function display(value, index) {
  if (value === null) return 'NULL'
  if (derived && index < result.value.columns.length - 1) return value
  if (index < groups.value.length || !/^-?\d+(\.\d+)?$/.test(value)) return value
  return format.format(value) + ' ' + config.unit
}
watch(
  [mode, start, end, groups, extra, overrides, strategy, shared],
  () => {
    result.value = null
    error.value = ''
  },
  { deep: true }
)
async function run(action) {
  error.value = ''
  result.value = null
  busy.value = true
  try {
    const day = ['DAY', 'RANGE'].includes(mode.value)
    if (day && !start.value) throw Error('请选择分区日期')
    if (mode.value === 'RANGE' && (!end.value || end.value < start.value)) throw Error('请核对分区范围')
    const partitionOverride = mode.value
      ? {
          column: partition.column,
          mode: mode.value,
          start: day ? start.value : null,
          end: mode.value === 'RANGE' ? end.value : null,
        }
      : null
    if (!derived && !extra.value.manual) condition(extra.value, scope.value)
    result.value = await api('/metrics/' + props.draft.id + '/' + action, {
      method: 'POST',
      body: {
        revision: props.draft.revision,
        groups: groups.value,
        partitionOverride,
        extraFilter: derived ? null : extra.value,
        published: props.published,
        partitions: trialPartitions(leaves, strategy.value, shared.value, overrides.value),
      },
    })
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
  await nextTick()
  output.value?.scrollIntoView({ block: 'nearest' })
}
</script>
<template>
  <fieldset :disabled="busy">
    <div class="panel pad">
      <div class="bar">
        <h2>{{ draft.name }} · {{ config.unit }}</h2>
        <button v-if="!published" @click="$emit('edit')">编辑草稿</button>
      </div>
      <p v-if="source">{{ source.name }} · {{ source.source }} · 修订 {{ draft.revision }}</p>
      <pre>{{ formula }}</pre>
      <template v-if="derived">
        <p v-if="!allowed.length">没有共同分组维度，按总值验算。</p>
        <template v-if="hasPartitions">
          <h3>本次分区读取</h3>
          <div class="options spaced" role="radiogroup" aria-label="分区设置方式">
            <label v-for="(label, key) in strategies" :key="key">
              <input type="radio" v-model="strategy" :value="key" />{{ $zh(label) }}
            </label>
          </div>
          <div v-if="strategy === 'shared'" class="fields spaced">
            <label
              >统一分区策略
              <select class="source-control" v-model="shared.mode" aria-label="统一分区策略">
                <option v-for="(name, key) in modes" :key="key" :value="key">{{ $zh(name) }}</option>
              </select>
            </label>
            <label v-if="['DAY', 'RANGE'].includes(shared.mode)"
              ><span class="required-mark">分区日期</span><input aria-required="true" type="date" v-model="shared.start"
            /></label>
            <label v-if="shared.mode === 'RANGE'"><span class="required-mark">结束日期</span><input aria-required="true" type="date" v-model="shared.end" /></label>
          </div>
          <p v-if="strategy === 'shared'" class="hint">
            仅对有分区的来源生效。{{
              shared.mode === 'LATEST' ? '各表分别读取最新分区，实际日期可能不同。' : ''
            }}
          </p>
        </template>
        <template v-if="hasPartitions && strategy === 'individual'">
          <div v-for="leaf in leaves" :key="leaf.id" class="fields spaced">
            <label
              >{{ leaf.name }} · {{ leaf.code }} V{{ leaf.publishedVersion }}
              <select v-if="leaf.config.partition.column" v-model="overrides[leaf.id].mode">
                <option value="">沿用指标 · {{ $zh(modes[leaf.config.partition.mode]) }}</option>
                <option v-for="(name, key) in modes" :value="key">{{ $zh(name) }}</option>
              </select>
              <span v-else>无分区</span>
            </label>
            <label v-if="['DAY', 'RANGE'].includes(overrides[leaf.id].mode)"
              ><span class="required-mark">起日</span><input aria-required="true" type="date" v-model="overrides[leaf.id].start"
            /></label>
            <label v-if="overrides[leaf.id].mode === 'RANGE'"
              ><span class="required-mark">止日</span><input aria-required="true" type="date" v-model="overrides[leaf.id].end"
            /></label>
          </div>
        </template>
        <template v-else-if="strategy === 'inherit' || !hasPartitions">
          <p v-for="leaf in leaves" :key="leaf.id" class="hint">
            {{ leaf.name }} ·
            {{ leaf.config.partition.column ? modes[leaf.config.partition.mode] : '无分区' }}
            {{ leaf.config.partition.start }} {{ leaf.config.partition.end }}
          </p>
        </template>
      </template>
      <p v-if="fixed">固定过滤</p>
      <pre v-if="fixed">{{ fixed }}</pre>
      <div class="fields spaced" v-if="partition?.column">
        <label
          >本次分区读取（{{ partition.column }}）<select
            class="source-control"
            aria-label="本次分区读取"
            v-model="mode"
          >
            <option value="">
              沿用指标 · {{ $zh(modes[partition.mode]) }} {{ partition.start }} {{ partition.end }}
            </option>
            <option v-for="(name, key) in modes" :value="key">{{ $zh(name) }}</option>
          </select></label
        >
        <label v-if="['DAY', 'RANGE'].includes(mode)"><span class="required-mark">分区日期</span><input aria-required="true" type="date" v-model="start" /></label>
        <label v-if="mode === 'RANGE'"><span class="required-mark">结束日期</span><input aria-required="true" type="date" v-model="end" /></label>
      </div>
    </div>
    <div v-if="allowed.length" class="panel pad spaced">
      <div class="bar">
        <h3>{{ direct ? '识别字段' : '分组维度' }}</h3>
        <SelectionActions
          label="验算分组"
          :count="groups.length"
          :total="allowed.length"
          @select="groups = $event ? allowed.map((f) => f.name) : []"
        />
      </div>
      <div class="options dimensions spaced">
        <label v-for="f in allowed" :key="f.name"
          ><input type="checkbox" v-model="groups" :value="f.name" />{{ fieldLabel(f) }}</label
        >
      </div>
      <p class="hint">{{ direct ? '直接取值保留原始行，不合并重复记录。' : '不选择维度时计算总值。' }}</p>
    </div>
    <div v-if="!derived" class="panel pad spaced">
      <FilterBox title="本次过滤" v-model="extra" :ds="scope" />
    </div>
    <div class="panel pad spaced" ref="output">
      <div class="bar">
        <h2>验算结果</h2>
        <div class="actions">
          <button @click="run('explain')">校验 SQL</button
          ><button class="primary" @click="run('trial')">执行验算</button>
          <button
            v-if="result?.executed && !published && draft.dirty"
            class="primary"
            @click="$emit('publish')"
          >
            {{ draft.publishedVersion && !draft.enabled ? '恢复发布' : '发布' }}
          </button>
        </div>
      </div>
      <p v-if="busy" role="status">正在核对来源和查询计划…</p>
      <p v-if="error" class="alert error" role="alert">{{ $zh(error) }}</p>
      <template v-if="result">
        <p role="status">
          {{ result.executed ? '验算完成' : 'SQL 校验通过'
          }}<span v-if="result.first">
            · 实际分区 {{ result.first }} {{ result.last ? '至 ' + result.last : '' }}</span
          >
        </p>
        <p v-for="item in result.sources">
          {{ sources.get(item.id)?.name }} · {{ item.code }} V{{ item.version }} ·
          {{ item.first || '无日期限制或无分区' }}
          {{ item.last ? '至 ' + item.last : '' }}
        </p>
        <p
          v-if="
            new Set(result.sources.filter((s) => s.first).map((s) => s.first + '-' + (s.last || s.first)))
              .size > 1
          "
          class="alert"
          role="alert"
        >
          各来源日期不同，请核对分区范围。
        </p>
        <p v-if="derived && result.rows.some((r) => r.at(-1) == null)" class="hint">
          结果为空，请核对来源数据和除数是否为零。
        </p>
        <template v-if="result.executed">
          <div class="scroll" v-if="result.rows.length">
            <table>
              <thead>
                <tr>
                  <th v-for="col in result.columns">{{ col }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in result.rows">
                  <td v-for="(v, i) in row">{{ display(v, i) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="empty" v-else>没有匹配数据，请检查分区与过滤条件。</p>
          <p v-if="result.truncated" class="hint">仅展示前 {{ result.rows.length }} 行。</p>
        </template>
        <details :open="!result.executed">
          <summary>查询 SQL 与绑定参数</summary>
          <pre>{{ result.sql }}</pre>
          <p v-if="result.parameters.length">按占位符顺序绑定　{{ result.parameters.join(' · ') }}</p>
        </details>
        <div v-if="result.executed" class="bar trial-footer">
          <template v-if="!published && draft.dirty">
            <span>本次验算使用草稿修订 {{ draft.revision }}，临时条件不会随版本发布。</span>
            <button class="primary" @click="$emit('publish')">
              {{ draft.publishedVersion && !draft.enabled ? '恢复并发布' : '发布此草稿' }}
            </button>
          </template>
          <template v-else-if="published && pendingDraft">
            <span>本次验算使用已发布的 V{{ draft.publishedVersion }}，另有待发布草稿。</span>
            <button class="primary" @click="$emit('draft-trial')">转到草稿验算并发布</button>
          </template>
          <span v-else>当前已发布 V{{ draft.publishedVersion }}，暂无待发布的修改。</span>
        </div>
      </template>
    </div>
  </fieldset>
</template>
<style scoped>
fieldset {
  min-width: 0;
  padding: 0;
  margin: 0;
  border: 0;
}
.spaced {
  margin-top: 16px;
}
.options {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
}
.options label {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 7px;
}
.options input {
  width: 16px;
  min-height: 16px;
}
.trial-footer {
  margin-top: 18px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
  color: #475569;
  font-size: 13px;
}
.dimensions label {
  padding: 7px 11px;
  border: 1px solid var(--line);
  border-radius: 6px;
  cursor: pointer;
  overflow-wrap: anywhere;
}
.dimensions label:has(:checked) {
  background: #eaf1fb;
  border-color: #b8cdeb;
  color: #17365d;
}
details {
  margin-top: 16px;
  overflow-wrap: anywhere;
}
</style>
