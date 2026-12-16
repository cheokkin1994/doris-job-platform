<script setup>
import { computed, ref, watch, nextTick, onMounted, onUnmounted } from 'vue'
import SchemaReview from './SchemaReview.vue'
import { verify, compare, health, checkMetric } from './schema.js'
import PartitionPicker from './PartitionPicker.vue'
import FilterBox from './FilterBox.vue'
import SelectionActions from './SelectionActions.vue'
import {
  copy,
  seed,
  upgradeDates,
  sources,
  dataset,
  emptyFilter,
  partitionLabel,
  trialDataset,
  formula,
  condition,
  query,
  evaluate,
  modes,
  example,
} from './model.js'
import { isDate, emptyDates, units } from './dates.js'
import { plan, impacts, calculate, withExamples } from './derived.js'
import './metrics.css'

const props = defineProps({ view: String, title: String })
const emit = defineEmits(['navigate'])
const key = 'must.metrics.demo.v1'
const db = ref(withExamples(upgradeDates(JSON.parse(localStorage.getItem(key)) || seed())))
const simulationKey = key + '.sources'
const simulated = ref(JSON.parse(localStorage.getItem(simulationKey)) || {})
const scenario = (d) => simulated.value[d.source] || 'original'
const reviewPanel = ref(null)
const healthByCode = computed(() =>
  Object.fromEntries(db.value.sets.map((d) => [d.code, health(d, scenario(d), references(d))]))
)
function changeScenario(value) {
  simulated.value[set.value.source] = value
  localStorage.setItem(simulationKey, JSON.stringify(simulated.value))
  error.value = ''
  message.value = ''
}
const message = ref(''),
  error = ref(''),
  screen = ref('list'),
  search = ref(''),
  domain = ref(''),
  status = ref('')
const item = ref(),
  edit = ref(),
  set = ref(),
  topic = ref(),
  origin = ref('')
const extra = ref(emptyFilter()),
  groups = ref([]),
  result = ref(null),
  publishable = ref(false),
  confirmed = ref(false)
const catalog = props.view === 'catalog'
const domains = computed(() => [...db.value.domains].sort((a, b) => a.sort - b.sort))
const domainName = (id) => domains.value.find((x) => x.code === id)?.name
const latest = (r) => r.versions.at(-1)
const active = (r) => r.draft || latest(r)
const shown = (r) => (catalog ? latest(r) : active(r))
const state = (r) => (r.draft ? (r.live ? '有草稿' : '草稿') : r.live ? '已发布' : '已下线')
const records = computed(() => db.value.metrics.filter((r) => !catalog || r.live))
const count = (id) => records.value.filter((r) => !id || shown(r).domain === id).length
const matches = (...values) => values.join(' ').toLowerCase().includes(search.value.trim().toLowerCase())
const filtered = computed(() =>
  records.value.filter((r) => {
    const m = shown(r)
    return (
      (!domain.value || domain.value === m.domain) &&
      (!status.value || state(r) === status.value) &&
      matches(m.name, m.code, m.dept, m.tags, m.definition, m.owner)
    )
  })
)
const dataFor = (m) => db.value.sets.find((d) => d.code === m.dataset)
const derived = computed(() => edit.value?.derived != null)
const impactConfirmed = ref(false)
const selection = ref('')
const sampleRatio = '${RES_PAPERS} / NULLIF(${HR_TEACHERS}, 0)'
const upstream = computed(() => db.value.metrics.filter((r) => r.live && r !== item.value).map(latest))
const affected = computed(() => (edit.value?.code ? impacts(db.value.metrics, edit.value.code) : []))
const analysis = computed(() => {
  if (!derived.value) return null
  try {
    return plan(db.value.metrics, edit.value)
  } catch (e) {
    return { error: e.message, leaves: [], allowed: [], versions: [] }
  }
})
const ds = computed(() =>
  derived.value ? analysis.value.leaves[0]?.snapshot : edit.value.snapshot || dataFor(edit.value)
)
const groupIds = computed(() => (derived.value ? analysis.value.allowed : edit.value.allowed))
const formulaInput = ref(null)
const operators = { '+': ' + ', '−': ' - ', '×': ' * ', '÷': ' / ', '(': '(', ')': ')' }
const functions = [
  { name: 'NULLIF', fallback: 0, hint: '值为 0 时返回 NULL，可用于避免除零' },
  { name: 'ROUND', fallback: 2, hint: '四舍五入，默认保留两位小数' },
  { name: 'COALESCE', fallback: 0, hint: '值为 NULL 时默认返回 0' },
]
async function insertFormula(text, fn) {
  const input = formulaInput.value
  const { selectionStart: start, selectionEnd: end, value } = input
  const selected = value.slice(start, end)
  const part = fn ? fn.name + '(' + (selected || ' ') + ', ' + fn.fallback + ')' : text
  edit.value.derived = value.slice(0, start) + part + value.slice(end)
  await nextTick()
  const cursor = start + (fn && !selected ? fn.name.length + 1 : part.length)
  input.focus()
  input.setSelectionRange(cursor, cursor + (fn && !selected ? 1 : 0))
}
function insertReference() {
  if (selection.value) insertFormula('${' + selection.value + '}')
  selection.value = ''
}
function createDerived() {
  create()
  if (screen.value !== 'editor') return
  edit.value.derived = ''
  edit.value.dataset = null
  edit.value.allowed = []
  edit.value.digits = 2
  selection.value = ''
}
function validate(m) {
  if (m.derived != null) return calculate(db.value.metrics, m, scenario)
  return checkMetric(m, m.snapshot || dataFor(m), scenario(m.snapshot || dataFor(m)))
}
const fieldUses = { group: '可分组', filter: '可筛选', calc: '可计算' }
const filterableFields = computed(() => ds.value.fields.filter((f) => f.filter))
const groupableFields = computed(() => ds.value.fields.filter((f) => f.group))
const groupableIds = computed(() => groupableFields.value.map((f) => f.id))
function selectColumn(key, enabled) {
  for (const field of set.value.fields) field[key] = enabled
}
const drawer = ref(null)
const isDraft = ref(false)
function showDetails(r, m = shown(r)) {
  item.value = r
  edit.value = copy(m)
  isDraft.value = r.draft === m
  nextTick(() => drawer.value.showModal())
}
const references = (d) =>
  db.value.metrics.filter((r) => [latest(r), r.draft].some((m) => m?.dataset === d.code))
const calcFields = computed(() => ds.value.fields.filter((f) => f.calc))
const fieldLabel = (id) => ds.value.fields.find((f) => f.id === id)?.label || id
const heading = computed(
  () =>
    ({
      list: props.title,
      editor: item.value ? '编辑指标' : '新增指标',
      trial: '指标验算',
      set: '数据集配置',
      preview: '数据预览',
      refs: '引用指标',
      topic: '主题域配置',
      history: '版本历史',
      detail: '指标详情',
    }[screen.value])
)
const summary = {
  catalog: '查阅已发布的指标定义、计算口径及数据来源。',
  metrics: '维护计算规则，验算草稿并管理发布版本。',
  domains: '按统计内容组织指标，统一名称与责任归属。',
  datasets: '配置来源表、分区读取方式及字段用途。',
}
function go(to) {
  error.value = ''
  message.value = ''
  screen.value = to
  window.scrollTo(0, 0)
}
function persist(text) {
  localStorage.setItem(key, JSON.stringify(db.value))
  go('list')
  message.value = text
}
function attempt(fn) {
  error.value = ''
  try {
    fn()
  } catch (e) {
    error.value = e.message
  }
}
function open(r, to, m = shown(r)) {
  item.value = r
  edit.value = copy(m)
  groups.value = []
  extra.value = emptyFilter()
  isDraft.value = r.draft === m
  if (to === 'editor') {
    delete edit.value.snapshot
    delete edit.value.publishedSQL
    if (!isDraft.value) edit.value.note = ''
  }
  go(to)
}
function subject(t) {
  origin.value = t?.code || ''
  topic.value = t
    ? copy(t)
    : { code: '', name: '', owner: '', dept: '', sort: domains.value.length + 1, enabled: true, desc: '' }
  go('topic')
}
function saveTopic() {
  const t = topic.value
  t.code = t.code.trim().toUpperCase()
  if (!t.name.trim() || !t.dept.trim() || !t.owner.trim() || !t.code)
    throw Error('请填写名称、编码、主责部门及负责人')
  if (domains.value.some((x) => x.code !== origin.value && (x.name === t.name || x.code === t.code)))
    throw Error('名称或编码已使用')
  if (origin.value)
    Object.assign(
      db.value.domains.find((x) => x.code === origin.value),
      t
    )
  else db.value.domains.push(t)
  persist('主题域已保存')
}
function openSet(d, to = 'set') {
  origin.value = d?.code || ''
  set.value = d ? copy(d) : dataset('dwd.staff', db.value.sets.length)
  go(to === 'refs' ? 'refs' : 'set')
  if (to === 'sync' || to === 'preview') nextTick(() => reviewPanel.value.inspect(to))
}
function applySchema(fields) {
  set.value.fields = fields
  set.value.syncedAt = new Date().toLocaleString('sv-SE')
  error.value = ''
}
function saveSet() {
  const d = set.value
  d.code = d.code.trim().toUpperCase()
  if (
    !d.code ||
    !d.name.trim() ||
    !d.owner.trim() ||
    !d.grain.trim() ||
    d.fields.some((f) => !f.label.trim())
  )
    throw Error('请填写完整的数据集信息')
  if (db.value.sets.some((x) => x.code !== origin.value && (x.name === d.name || x.code === d.code)))
    throw Error('名称或编码已使用')
  if (
    (d.partition === '指定分区' && !d.start) ||
    (d.partition === '分区范围' && (!d.start || !d.end || d.end < d.start))
  )
    throw Error('请检查分区日期')
  verify(d, scenario(d))
  if (compare(d, scenario(d)).changes.length) throw Error('来源表结构已变化，请先同步表结构并确认差异')
  for (const r of references(d)) {
    for (const m of [latest(r), r.draft]) {
      if (m?.dataset !== d.code) continue
      try {
        evaluate(m, d)
      } catch (e) {
        throw Error(m.name + ' 引用该字段，无法保存。' + e.message)
      }
    }
  }
  d.syncedAt ||= new Date().toLocaleString('sv-SE')
  if (origin.value)
    Object.assign(
      db.value.sets.find((x) => x.code === origin.value),
      d
    )
  else db.value.sets.push(d)
  persist('数据集已保存')
}
function create(r) {
  const t =
    domains.value.find((x) => x.enabled && x.code === domain.value) || domains.value.find((x) => x.enabled)
  if (!t) return (error.value = '请先启用一个主题域')
  item.value = null
  edit.value = r
    ? { ...copy(active(r)), code: '', name: active(r).name + '（副本）' }
    : {
        name: '',
        code: '',
        dept: t.dept,
        owner: t.owner,
        domain: t.code,
        tech: 'ITDO',
        tags: '',
        unit: '篇',
        digits: 0,
        definition: '',
        remarks: '',
        note: '',
        dataset: db.value.sets[0].code,
        mode: 0,
        fn: 'SUM',
        field: 'papers',
        expr: example,
        allowed: [],
        fixed: emptyFilter(),
      }
  delete edit.value.snapshot
  delete edit.value.publishedSQL
  if (!r) edit.value.allowed = groupableIds.value
  groups.value = []
  extra.value = emptyFilter()
  go('editor')
}
function changeDomain() {
  const d = domains.value.find((t) => t.code === edit.value.domain)
  if (!item.value) {
    edit.value.dept = d.dept
    edit.value.owner = d.owner
  }
}
function switchSet() {
  const field = calcFields.value.find((f) => f.type === 'BIGINT')
  Object.assign(edit.value, {
    partitionOverride: null,
    filterFields: null,
    allowed: groupableIds.value,
    fixed: emptyFilter(),
    field:
      field?.id || calcFields.value.find((f) => f.id === 'teacher_id')?.id || calcFields.value[0]?.id || '',
    fn: field ? 'SUM' : 'COUNT DISTINCT',
    expr: '',
  })
}
function save(run) {
  const m = edit.value
  m.code = m.code.trim().toUpperCase()
  if (![m.name, m.code, m.unit, m.dept, m.owner, m.tech, m.definition].every((v) => v.trim()))
    throw Error('请填写名称、编码、单位、业务定义和责任信息')
  if (!Number.isInteger(m.digits) || m.digits < 0 || m.digits > 8) throw Error('小数位数须为 0 至 8')
  if (!domains.value.some((t) => t.enabled && t.code === m.domain)) throw Error('请选用启用的主题域')
  if (
    db.value.metrics.some(
      (r) =>
        r !== item.value &&
        [latest(r), r.draft].some(
          (x) => x && (x.code === m.code || (x.domain === m.domain && x.name === m.name))
        )
    )
  )
    throw Error('编码已使用或主题域内存在同名指标')
  validate(m)
  if (!item.value) {
    db.value.metrics.unshift({ live: false, versions: [], draft: copy(m) })
    item.value = db.value.metrics[0]
  } else item.value.draft = copy(m)
  persist('已保存草稿，发布后才会更新目录。')
  if (run) trial(item.value)
}
const dates = ref(emptyDates())
const dateGroup = (id) => isDate(ds.value.fields.find((f) => f.id === id))
function openTrialLink() {
  if (!catalog || location.hash !== '#trial') return
  const r = records.value.find((r) => latest(r).code === 'RES_PAPERS')
  if (r) trial(r)
}
onMounted(() => {
  openTrialLink()
  window.addEventListener('hashchange', openTrialLink)
})
onUnmounted(() => window.removeEventListener('hashchange', openTrialLink))
function trial(r) {
  dates.value = { ...emptyDates(), parts: {} }
  impactConfirmed.value = false
  drawer.value?.close()
  open(r, 'trial')
  dates.value.filters = Object.fromEntries((analysis.value?.leaves || []).map((m) => [m.code, emptyFilter()]))
  extra.value = emptyFilter()
  groups.value = []
  result.value = null
  confirmed.value = false
  publishable.value = !catalog && !!r.draft
}
watch(
  [extra, groups, dates],
  () => {
    result.value = null
    confirmed.value = false
    error.value = ''
  },
  { deep: true }
)
const preview = computed(() => {
  try {
    if (derived.value)
      return screen.value === 'editor'
        ? validate(edit.value).sql
        : calculate(db.value.metrics, edit.value, scenario, groups.value, dates.value).sql
    return screen.value === 'editor'
      ? query(edit.value, ds.value).sql
      : query(edit.value, ds.value, groups.value, extra.value, dates.value).sql
  } catch (e) {
    return e.message
  }
})
function run() {
  result.value = null
  confirmed.value = false
  const start = performance.now()
  const res = derived.value
    ? calculate(db.value.metrics, edit.value, scenario, groups.value, dates.value)
    : checkMetric(edit.value, ds.value, scenario(ds.value), groups.value, extra.value, dates.value)
  result.value = { ...res, ms: (performance.now() - start).toFixed(2) }
  nextTick(() => document.querySelector('.mc .result')?.scrollIntoView({ block: 'nearest' }))
}
function publish() {
  if (!publishable.value || !confirmed.value || !impactConfirmed.value) return
  const r = item.value
  if (!domains.value.some((t) => t.enabled && t.code === edit.value.domain)) throw Error('请先启用该主题域')
  const m = copy(edit.value)
  m.date = new Date().toLocaleDateString('sv-SE')
  const base = validate(m)
  if (derived.value) m.dependencies = base.versions
  else m.snapshot = copy(ds.value)
  m.publishedSQL = base.sql
  const candidate = db.value.metrics.map((x) => (x === r ? { live: true, versions: [...r.versions, m] } : x))
  for (const entry of affected.value.filter((x) => !x.draft)) {
    try {
      calculate(candidate, entry.m, scenario)
    } catch (e) {
      throw Error(entry.m.name + ' 无法使用新版本：' + e.message)
    }
  }
  m.impact = affected.value.map((x) => x.path)
  r.versions.push(m)
  r.live = true
  r.draft = null
  status.value = ''
  domain.value = ''
  search.value = ''
  persist(m.name + ' 已发布 V' + r.versions.length + '，仅在本机生效。')
}
function restore(m) {
  if (item.value.draft && !confirm('替换当前草稿？')) return
  if (m.derived == null) evaluate(m, dataFor(m))
  item.value.draft = copy(m)
  delete item.value.draft.snapshot
  delete item.value.draft.publishedSQL
  persist('已恢复为草稿，请重新验算。')
}
function remove(r) {
  const blocking = affected.value.filter((x) => !x.draft)
  if (r.live && blocking.length) {
    error.value = '请先处理已发布的下游指标：' + blocking.map((x) => x.m.name).join('、')
    return
  }
  if (!confirm(r.live ? '下线后将从目录隐藏，历史版本保留。' : '删除当前草稿？')) return
  if (r.live) r.live = false
  else if (r.versions.length) r.draft = null
  else db.value.metrics.splice(db.value.metrics.indexOf(r), 1)
  persist('已更新指标状态')
}
</script>
<template>
  <section class="mc">
    <div class="hero">
      <div>
        <button v-if="screen !== 'list'" class="link" @click="go('list')">‹ 返回{{ title }}</button>
        <h1>{{ heading }} <small>本地演示</small></h1>
        <p v-if="screen === 'list'">{{ summary[view] }}</p>
        <p v-else-if="['trial', 'detail', 'history'].includes(screen)">{{ edit.name }}　{{ edit.code }}</p>
      </div>
      <div class="actions" v-if="screen === 'list'">
        <button v-if="catalog" @click="emit('navigate', 'metrics')">管理指标 →</button>
        <button v-if="view === 'metrics'" @click="createDerived">＋ 新增衍生指标</button>
        <button v-if="view === 'metrics'" class="primary" @click="create()">＋ 新增指标</button>
        <button v-if="view === 'domains'" class="primary" @click="subject()">＋ 新增主题域</button>
        <button v-if="view === 'datasets'" class="primary" @click="openSet()">＋ 登记数据集</button>
      </div>
    </div>
    <div v-if="message" class="alert" role="status">{{ message }}</div>
    <div v-if="error" class="alert error" role="alert">{{ error }}<button @click="error = ''">×</button></div>

    <template v-if="screen === 'list'">
      <div v-if="catalog || view === 'metrics'" :class="{ directory: catalog }">
        <div v-if="catalog" class="panel tree">
          <h3>主题域</h3>
          <button
            v-for="t in [
              { code: '', name: '全部指标' },
              ...domains.filter((t) => t.enabled || count(t.code)),
            ]"
            :class="{ on: domain === t.code }"
            @click="domain = t.code"
          >
            {{ t.name }} <span>{{ count(t.code) }}</span>
          </button>
        </div>
        <div class="panel gridcard">
          <div class="tools">
            <input type="search" v-model="search" placeholder="搜索指标名称、编码、口径或部门" />
            <template v-if="!catalog">
              <select v-model="domain" aria-label="主题域筛选">
                <option value="">全部主题域</option>
                <option v-for="t in domains" :value="t.code">{{ t.name }}</option>
              </select>
              <select v-model="status" aria-label="状态筛选">
                <option value="">全部状态</option>
                <option v-for="s in ['已发布', '草稿', '有草稿', '已下线']">{{ s }}</option>
              </select>
            </template>
            <span class="hint">共 {{ filtered.length }} 个指标</span>
          </div>
          <div class="scroll">
            <table>
              <thead>
                <tr>
                  <th>指标名称 / 编码</th>
                  <th>主题域</th>
                  <th>计算方式</th>
                  <th>单位</th>
                  <th>{{ catalog ? '主责部门' : '状态' }}</th>
                  <th>版本</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in filtered" :key="shown(r).code">
                  <td>
                    <button class="link name" @click="showDetails(r)">{{ shown(r).name }}</button
                    ><code>{{ shown(r).code }}</code>
                  </td>
                  <td>{{ domainName(shown(r).domain) }}</td>
                  <td>
                    <span class="pill" :class="'p' + shown(r).mode">{{
                      shown(r).derived != null ? '衍生指标' : modes[shown(r).mode]
                    }}</span>
                  </td>
                  <td>{{ shown(r).unit }}</td>
                  <td>
                    <template v-if="catalog">{{ shown(r).dept }}</template
                    ><span v-else class="dot" :class="{ live: r.live && !r.draft, draft: r.draft }">{{
                      state(r)
                    }}</span>
                  </td>
                  <td>{{ r.versions.length ? 'V' + r.versions.length : '—' }}</td>
                  <td>
                    <div class="actions">
                      <button v-if="!catalog" class="link" @click="open(r, 'editor')">编辑</button>
                      <button class="link" @click="trial(r)">验算</button>
                      <button class="link" v-if="catalog" @click="showDetails(r)">详情</button>
                      <button v-else class="link" @click="open(r, 'history')">版本与操作</button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-if="!filtered.length" class="empty">没有符合条件的指标</p>
        </div>
      </div>
      <div v-else class="panel gridcard">
        <div class="tools">
          <input type="search" v-model="search" placeholder="搜索名称、编码或来源" /><span class="hint">{{
            view === 'datasets' ? '本地样例表' : '单层分类'
          }}</span>
        </div>
        <div class="scroll">
          <table v-if="view === 'domains'">
            <thead>
              <tr>
                <th>主题域 / 编码</th>
                <th>主责部门</th>
                <th>负责人</th>
                <th>指标数</th>
                <th>排序</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="t in domains.filter((t) => matches(t.name, t.code, t.dept))">
                <td>
                  <b>{{ t.name }}</b
                  ><code>{{ t.code }}</code>
                </td>
                <td>{{ t.dept }}</td>
                <td>{{ t.owner }}</td>
                <td>{{ count(t.code) }}</td>
                <td>{{ t.sort }}</td>
                <td>{{ t.enabled ? '启用' : '停用' }}</td>
                <td><button class="link" @click="subject(t)">编辑</button></td>
              </tr>
            </tbody>
          </table>
          <table v-else>
            <thead>
              <tr>
                <th>数据集 / 编码</th>
                <th>关联表</th>
                <th>字段数</th>
                <th>分区读取</th>
                <th>结构状态</th>
                <th>引用指标</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="d in db.sets.filter((d) => matches(d.name, d.source, d.code))">
                <td>
                  <b>{{ d.name }}</b
                  ><code>{{ d.code }}</code>
                </td>
                <td>{{ d.source }}</td>
                <td>{{ d.fields.length }}</td>
                <td>{{ d.partition }}</td>
                <td>
                  <span
                    class="dot"
                    :class="{
                      live: healthByCode[d.code] === '正常',
                      draft: healthByCode[d.code] === '结构有变更',
                      error: !['正常', '结构有变更'].includes(healthByCode[d.code]),
                    }"
                    >{{ healthByCode[d.code] }}</span
                  >
                </td>
                <td>
                  <button class="link" @click="openSet(d, 'refs')">{{ references(d).length }} 个指标</button>
                </td>
                <td>
                  <div class="actions">
                    <button class="link" @click="openSet(d)">配置</button
                    ><button class="link" @click="openSet(d, 'sync')">同步</button>
                    <button class="link" @click="openSet(d, 'preview')">预览</button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </template>

    <div v-if="screen === 'topic'" class="panel pad">
      <div class="fields">
        <label>主题域名称<input v-model.trim="topic.name" /></label
        ><label>编码<input :disabled="!!origin" v-model="topic.code" /></label>
        <label>主责部门<input v-model.trim="topic.dept" /></label
        ><label>负责人<input v-model.trim="topic.owner" /></label>
        <label>排序<input type="number" v-model="topic.sort" /></label>
        <label
          >状态<select v-model="topic.enabled">
            <option :value="true">启用</option>
            <option :value="false">停用</option>
          </select></label
        >
      </div>
      <label class="spaced">描述<textarea v-model="topic.desc"></textarea></label>
      <button class="primary spaced" @click="attempt(saveTopic)">保存主题域</button>
    </div>
    <template v-if="screen === 'set'">
      <div class="panel pad fields">
        <label>数据集名称<input v-model.trim="set.name" /></label>
        <label>编码<input v-model="set.code" :disabled="!!origin" /></label>
        <label
          >关联表<select
            v-model="set.source"
            :disabled="!!origin"
            @change="set = dataset(set.source, db.sets.length)"
          >
            <option v-for="(_, s) in sources">{{ s }}</option>
          </select></label
        >
        <label class="wide-field">数据粒度<input v-model="set.grain" /></label>
        <label>更新频率<input v-model="set.frequency" /></label
        ><label>技术负责人<input v-model="set.owner" /></label>
        <label
          >分区读取（dt）<select v-model="set.partition">
            <option v-for="s in ['最新分区', '指定分区', '分区范围', '无限制']">{{ s }}</option>
          </select></label
        >
        <label v-if="['指定分区', '分区范围'].includes(set.partition)"
          >分区日期<input type="date" v-model="set.start"
        /></label>
        <label v-if="set.partition === '分区范围'">结束日期<input type="date" v-model="set.end" /></label>
        <label class="wide-field">描述<input v-model="set.desc" /></label>
      </div>
      <SchemaReview
        ref="reviewPanel"
        :key="set.source"
        :dataset="set"
        :scenario="scenario(set)"
        :records="references(set)"
        @scenario="changeScenario"
        @apply="applySchema"
      />
      <div class="panel gridcard spaced">
        <div class="tools">
          <h2>字段配置</h2>
          <span class="hint">样例分区　2025-12-31、2026-06-30</span>
        </div>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th>字段名</th>
                <th>显示名称</th>
                <th>类型</th>
                <th v-for="(label, key) in fieldUses" :key="key">
                  <div>{{ label }}</div>
                  <SelectionActions
                    :label="label"
                    :count="set.fields.filter((field) => field[key]).length"
                    :total="set.fields.length"
                    @select="selectColumn(key, $event)"
                  />
                </th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="f in set.fields">
                <td>
                  {{ f.id }}<code v-if="f.comment">来源注释　{{ f.comment }}</code>
                </td>
                <td><input v-model="f.label" :aria-label="f.id + '显示名称'" /></td>
                <td>{{ f.type }}</td>
                <td v-for="(label, k) in fieldUses" :key="k">
                  <input type="checkbox" :aria-label="f.label + label" v-model="f[k]" />
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
      <button class="primary spaced" @click="attempt(saveSet)">保存数据集</button>
    </template>
    <div class="panel gridcard" v-if="screen === 'refs'">
      <div class="tools">
        <h2>{{ set.name }}</h2>
        <span class="hint">{{ set.source }}</span>
      </div>
      <template v-if="references(set).length">
        <div class="tools" v-for="r in references(set)">
          <button
            class="link"
            @click="
              showDetails(
                r,
                [r.draft, latest(r)].find((m) => m?.dataset === set.code)
              )
            "
          >
            {{ [r.draft, latest(r)].find((m) => m?.dataset === set.code).name }}</button
          >{{ state(r) }}
        </div>
      </template>
      <p class="empty" v-else>暂无引用指标</p>
    </div>

    <template v-if="screen === 'editor'">
      <div class="panel pad">
        <h2>基本信息</h2>
        <div class="fields spaced">
          <label>指标名称<input v-model.trim="edit.name" placeholder="主题域内唯一" /></label>
          <label
            >指标编码<input v-model="edit.code" :disabled="!!item?.versions.length" placeholder="全局唯一"
          /></label>
          <label
            >主题域<select v-model="edit.domain" @change="changeDomain">
              <option v-for="t in domains" :disabled="!t.enabled" :value="t.code">{{ t.name }}</option>
            </select></label
          >
          <label>单位<input v-model="edit.unit" /></label>
          <label>小数位数<input v-model="edit.digits" type="number" min="0" max="8" /></label>
          <label>主责部门<input v-model="edit.dept" /></label
          ><label>业务负责人<input v-model="edit.owner" /></label>
          <label>技术负责人<input v-model="edit.tech" /></label
          ><label>标签<input v-model="edit.tags" /></label>
          <label>备注（选填）<input v-model="edit.remarks" /></label>
        </div>
        <label class="spaced"
          >业务定义<textarea
            rows="2"
            v-model="edit.definition"
            placeholder="统计范围、单位及特殊口径"
          ></textarea>
        </label>
      </div>
      <div v-if="derived" class="panel pad spaced">
        <h2>衍生指标公式</h2>
        <div class="actions spaced">
          <select aria-label="引用已发布指标" v-model="selection">
            <option value="">选择已发布指标</option>
            <option v-for="m in upstream" :value="m.code">{{ m.name }} · {{ m.code }}</option>
          </select>
          <button :disabled="!selection" @click="insertReference">插入指标</button>
          <button v-for="(sql, label) in operators" :key="label" @click="insertFormula(sql)">
            {{ label }}
          </button>
          <button v-for="fn in functions" :key="fn.name" :title="fn.hint" @click="insertFormula('', fn)">
            {{ fn.name }}
          </button>
        </div>
        <label class="spaced"
          >计算公式<textarea
            ref="formulaInput"
            aria-label="衍生公式"
            rows="3"
            v-model="edit.derived"
            placeholder="选择上游指标，使用四则运算、NULLIF、ROUND 或 COALESCE"
          ></textarea>
        </label>
        <p class="hint">自动跟随最新发布版本。建议用 NULLIF 处理分母为零的情况。</p>
        <button class="link" @click="edit.derived = sampleRatio">填入人均论文篇数范例</button>
        <p v-if="analysis.error" class="hint">{{ analysis.error }}</p>
        <div v-else>
          <h3>上游依赖</h3>
          <p v-for="v in analysis.versions">{{ v.name }}　{{ v.code }}　V{{ v.version }}</p>
          <details>
            <summary>预览 SQL</summary>
            <pre>{{ preview }}</pre>
          </details>
        </div>
      </div>
      <template v-else>
        <div class="panel pad spaced">
          <div class="bar">
            <h2>数据来源</h2>
            <span class="hint">{{ ds.source }}　·　{{ ds.grain }}　·　{{ ds.frequency }}</span>
          </div>
          <select aria-label="数据集" v-model="edit.dataset" @change="switchSet">
            <option v-for="d in db.sets" :value="d.code">{{ d.name }}</option>
          </select>
          <PartitionPicker class="spaced" v-model="edit.partitionOverride" :dataset="ds" :inherited="ds" />
          <div class="bar spaced">
            <h3>可分组字段</h3>
            <SelectionActions
              label="可分组字段"
              :count="edit.allowed.length"
              :total="groupableIds.length"
              @select="edit.allowed = $event ? [...groupableIds] : []"
            />
          </div>
          <div class="actions">
            <label class="check" v-for="f in groupableFields" :key="f.id"
              ><input type="checkbox" v-model="edit.allowed" :value="f.id" />{{ f.label }}</label
            >
          </div>
          <div class="bar spaced">
            <h3>验算可筛选字段</h3>
            <label class="check"
              ><input
                type="checkbox"
                :checked="!edit.filterFields"
                @change="edit.filterFields = $event.target.checked ? null : filterableFields.map((f) => f.id)"
              />沿用数据集</label
            >
            <SelectionActions
              v-if="edit.filterFields"
              label="验算可筛选字段"
              :count="edit.filterFields.length"
              :total="filterableFields.length"
              @select="edit.filterFields = $event ? filterableFields.map((f) => f.id) : []"
            />
          </div>
          <div v-if="edit.filterFields" class="actions">
            <label v-for="f in filterableFields" class="check"
              ><input type="checkbox" v-model="edit.filterFields" :value="f.id" />{{ f.label }}</label
            >
          </div>
          <p class="hint">仅限制验算时的临时条件，不改变固定过滤。</p>
        </div>
        <div class="panel pad spaced">
          <div class="bar">
            <h2>计算规则</h2>
            <div class="switcher">
              <button v-for="(s, i) in modes" :class="{ on: i === edit.mode }" @click="edit.mode = i">
                {{ s }}
              </button>
            </div>
          </div>
          <template v-if="edit.mode === 1">
            <textarea
              rows="3"
              aria-label="自定义 AGG"
              v-model="edit.expr"
              spellcheck="false"
              placeholder="仅填写聚合表达式，不含 SELECT 或别名"
            ></textarea>
            <button v-if="ds.source === 'ads.research_output'" class="link" @click="edit.expr = example">
              填入国际合作论文占比范例
            </button>
            <p class="hint">
              可计算字段　{{ calcFields.map((f) => f.id).join('、') }}　·　支持 SUM、COUNT
              DISTINCT、AVG、MIN、MAX、CASE WHEN、ROUND、NULLIF、COALESCE
            </p>
          </template>
          <div class="fields" v-else>
            <label v-if="!edit.mode"
              >聚合函数<select v-model="edit.fn">
                <option v-for="fn in ['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT DISTINCT']">
                  {{ fn }}
                </option>
              </select></label
            >
            <label
              >结果字段<select v-model="edit.field">
                <option v-for="f in calcFields" :value="f.id">{{ f.label }}（{{ f.id }}）</option>
              </select></label
            >
          </div>
          <hr />
          <FilterBox v-model="edit.fixed" :ds="ds" title="固定过滤条件" />
          <details>
            <summary>预览 SQL</summary>
            <pre>{{ preview }}</pre>
          </details>
        </div>
      </template>
      <div class="foot">
        <button @click="attempt(() => save(false))">保存草稿</button
        ><button class="primary" @click="attempt(() => save(true))">保存并验算</button>
      </div>
    </template>
    <template v-if="screen === 'history'">
      <div class="actions">
        <button @click="create(item)">复制指标</button>
        <button v-if="item.live || item.draft" class="danger" @click="remove(item)">
          {{ item.live ? '下线指标' : '删除草稿' }}
        </button>
      </div>
      <div v-for="(m, i) in [...item.versions].reverse()" class="panel pad spaced">
        <div class="bar">
          <h2>V{{ item.versions.length - i }}　{{ m.name }}</h2>
          <span>{{ m.date }}</span> <button @click="attempt(() => restore(m))">恢复为草稿</button>
        </div>
        <p>{{ m.note || '未填写变更说明' }}</p>
        <div class="hint">
          {{ m.definition }}　·　{{ m.derived != null ? '衍生指标' : dataFor(m).source }}
        </div>
        <p v-if="m.dependencies">
          发布时引用　{{ m.dependencies.map((v) => v.name + ' V' + v.version).join('、') }}
        </p>
        <pre v-if="m.derived">{{ m.derived }}</pre>
        <pre>{{ m.publishedSQL || query(m, dataFor(m)).sql }}</pre>
      </div>
      <p v-if="!item.versions.length" class="empty">此指标尚未发布</p>
    </template>

    <dialog ref="drawer" class="mc-drawer" aria-label="指标详情" @click.self="drawer.close()">
      <div v-if="edit && item" class="pad">
        <div class="bar">
          <h2>指标详情</h2>
          <button @click="drawer.close()">关闭</button>
        </div>
        <h1>{{ edit.name }}</h1>
        <code>{{ edit.code }}　{{ isDraft ? '草稿' : 'V' + item.versions.length }}</code>
        <p>{{ edit.definition }}</p>
        <div class="meta">
          <div
            v-for="(val, k) in {
              主题域: domainName(edit.domain),
              单位: edit.unit,
              主责部门: edit.dept,
              业务负责人: edit.owner,
              技术负责人: edit.tech,
              标签: edit.tags,
              发布日期: isDraft ? '' : edit.date,
              变更说明: edit.note,
              备注: edit.remarks,
            }"
          >
            <small>{{ k }}</small
            >{{ val || '—' }}
          </div>
        </div>
        <div v-if="derived">
          <h3>衍生公式</h3>
          <pre>{{ edit.derived }}</pre>
          <h3>当前上游 · 自动跟随最新发布版</h3>
          <p v-if="analysis.error">{{ analysis.error }}</p>
          <p v-for="v in analysis.versions">{{ v.name }}　V{{ v.version }}　{{ v.code }}</p>
        </div>
        <template v-else>
          <h3>{{ modes[edit.mode] }}</h3>
          <pre>{{ formula(edit) }}</pre>
          <h3>固定过滤条件</h3>
          <pre>{{ condition(edit.fixed, ds) || '无限制' }}</pre>
          <h3>数据来源</h3>
          <div class="source">
            <b>{{ ds.name }}</b
            ><span>{{ ds.source }}</span
            ><span>指标分区：{{ partitionLabel(edit.partitionOverride || ds) }}</span>
          </div>
          <p>可分组　{{ edit.allowed.map(fieldLabel).join('、') || '无' }}</p>
          <p>
            可筛选　{{
              trialDataset(edit, ds)
                .fields.filter((f) => f.filter)
                .map((f) => f.label)
                .join('、') || '无'
            }}
          </p>
        </template>
        <h3>下游引用</h3>
        <p v-for="x in affected.filter((a) => !catalog || !a.draft)">
          {{ x.m.name }} · {{ x.draft ? '草稿' : 'V' + x.version }} ·
          {{ x.path.length === 2 ? '直接' : '间接' }}
        </p>
        <p v-if="!affected.some((a) => !catalog || !a.draft)" class="hint">暂无下游引用</p>
        <button v-if="screen === 'list'" class="primary" @click="trial(item)">指标验算</button>
      </div>
    </dialog>
    <template v-if="screen === 'trial'">
      <div class="panel pad">
        <div class="bar">
          <h2>{{ edit.name }}（{{ edit.unit }}）</h2>
          <span class="pill">{{ isDraft ? '草稿' : 'V' + item.versions.length }}</span>
        </div>
        <p>{{ edit.definition }}</p>
        <template v-if="derived">
          <pre>{{ edit.derived }}</pre>
          <p v-if="analysis.error">{{ analysis.error }}</p>
          <div v-for="(m, i) in analysis.leaves" :key="m.code" class="source spaced">
            <b>{{ m.name }} · V{{ analysis.versions.find((v) => v.code === m.code).version }}</b>
            <span>{{ m.snapshot.source }}</span>
            <strong v-if="result && !groups.length">{{ result.values[i] }} {{ m.unit }}</strong>
            <PartitionPicker
              trial
              v-model="dates.parts[m.code]"
              :dataset="m.snapshot"
              :inherited="m.partitionOverride || m.snapshot"
            />
            <details v-if="trialDataset(m, m.snapshot).fields.some((f) => f.filter)" style="width: 100%">
              <summary>
                本次过滤条件 · {{ m.name
                }}{{
                  dates.filters[m.code].manual
                    ? dates.filters[m.code].sql
                      ? '（已设置）'
                      : ''
                    : dates.filters[m.code].rules.length
                    ? '（已设置）'
                    : ''
                }}
              </summary>
              <FilterBox
                v-model="dates.filters[m.code]"
                :ds="trialDataset(m, m.snapshot)"
                :title="m.name + '（仅本次）'"
              />
            </details>
          </div>
        </template>
        <template v-else>
          <div class="source">
            <b>{{ ds.name }}</b
            ><span>{{ ds.source }}</span>
            <PartitionPicker
              :key="item.versions.length"
              trial
              v-model="dates.partitionOverride"
              :dataset="ds"
              :inherited="edit.partitionOverride || ds"
            />
          </div>
          <div class="logic">
            <div>
              <h3>{{ modes[edit.mode] }}</h3>
              <pre>{{ formula(edit) }}</pre>
            </div>
            <div>
              <h3>固定过滤条件（只读）</h3>
              <pre>{{ condition(edit.fixed, ds) || '无限制' }}</pre>
            </div>
          </div>
        </template>
      </div>
      <template v-if="screen === 'trial'">
        <div class="panel pad spaced">
          <p v-if="derived && !groupIds.length" class="hint">
            {{ analysis.cross ? '跨数据集仅验算总值，各来源独立读取分区。' : '当前公式仅支持总值验算。' }}
          </p>
          <template v-else-if="edit.mode !== 2">
            <div class="bar">
              <div class="actions">
                <h3>分组字段</h3>
                <span class="hint">不勾选时按筛选范围整体计算</span>
              </div>
              <SelectionActions
                label="分组字段"
                :count="groups.length"
                :total="groupIds.length"
                @select="groups = $event ? [...groupIds] : []"
              />
            </div>
            <div class="actions">
              <div class="date-group" v-for="id in groupIds" :key="id">
                <label class="check"
                  ><input type="checkbox" v-model="groups" :value="id" />{{ fieldLabel(id) }}</label
                >
                <select
                  v-if="groups.includes(id) && dateGroup(id)"
                  :aria-label="fieldLabel(id) + '分组方式'"
                  :value="dates.grains[id] || '日'"
                  @change="dates.grains[id] = $event.target.value"
                >
                  <option v-for="(_, unit) in units" :value="unit">按{{ unit }}</option>
                </select>
              </div>
            </div>
          </template>
          <span v-else class="hint">直接读取原始结果，保留各行字段，不再汇总。</span>
          <hr />
          <FilterBox
            v-if="!derived && trialDataset(edit, ds).fields.some((f) => f.filter)"
            v-model="extra"
            :ds="trialDataset(edit, ds)"
            title="本次过滤条件（不保存）"
          />
          <details>
            <summary>预览 SQL</summary>
            <pre>{{ preview }}</pre>
          </details>
          <div class="actions spaced">
            <button class="primary" @click="attempt(run)">执行验算</button>
            <button v-if="publishable" @click="go('editor')">返回编辑</button>
            <span class="hint">只使用本地样例，不连接 Doris</span>
          </div>
        </div>
        <div v-if="result" class="panel gridcard spaced result">
          <div class="tools">
            <h2>验算结果</h2>
            <span class="hint">{{ result.results.length }} 行　·　{{ result.ms }} ms</span>
          </div>
          <div class="scroll">
            <table>
              <thead>
                <tr>
                  <th v-for="id in result.labels">
                    {{ fieldLabel(id)
                    }}{{ dateGroup(id) && edit.mode !== 2 ? '（' + (dates.grains[id] || '日') + '）' : '' }}
                  </th>
                  <th>{{ edit.name }}（{{ edit.unit }}）</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in result.results">
                  <td v-for="v in row">{{ v }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="empty" v-if="!result.results.length">没有匹配数据，请检查分区和过滤条件。</p>
        </div>
        <div v-if="publishable" class="panel pad spaced">
          <label>变更说明<input v-model="edit.note" placeholder="说明本次口径调整" /></label>
          <label class="check"
            ><input
              type="checkbox"
              v-model="confirmed"
            />已核对计算口径及验算结果，临时条件不随版本发布</label
          >
          <h3 class="spaced">发布影响范围 · {{ affected.length }} 项</h3>
          <p v-if="!affected.length" class="hint">未发现下游指标</p>
          <div v-for="x in affected" class="source spaced">
            <b>{{ x.m.name }}</b
            ><span>{{ x.draft ? '草稿' : 'V' + x.version }}</span>
            <span class="pill">{{ x.path.length === 2 ? '直接引用' : '间接引用' }}</span>
            <span>{{ x.path.join(' → ') }}</span
            ><span>{{ x.m.owner }}</span>
          </div>
          <label class="check spaced"
            ><input
              type="checkbox"
              v-model="impactConfirmed"
            />已确认发布影响范围，下游自动跟随最新版本</label
          >
          <button class="primary spaced" :disabled="!confirmed || !impactConfirmed" @click="attempt(publish)">
            发布 V{{ item.versions.length + 1 }}
          </button>
        </div>
      </template>
    </template>
    <p class="hint spaced">演示数据及修改仅保存在当前浏览器，不写入平台数据库。</p>
  </section>
</template>
