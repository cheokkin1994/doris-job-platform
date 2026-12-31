<script setup>
import { usePage } from '../usePage'
import PageControls from '../shared/PageControls.vue'
import { fieldLabel } from './fieldLabel.js'
import { partitionModes as partitions } from './dates.js'
import { codeError, codeHint } from './codeFormat'
import { computed, ref, onMounted, nextTick } from 'vue'
import { api } from '../api'
import MetricVersions from './MetricVersions.vue'
import DerivedFormula from './DerivedFormula.vue'
import MetricTrial from './MetricTrial.vue'
import MetricTags from './MetricTags.vue'
import DomainPicker from './DomainPicker.vue'
import FilterBox from './FilterBox.vue'
import SelectionActions from './SelectionActions.vue'
import { emptyFilter, condition } from './model'

const props = defineProps({ directory: Boolean, trialId: String })
defineEmits(['draft-trial'])
const pendingDraft = ref(false)
const catalog = ref([]),
  review = ref(null)
const tags = ref([])
const tagNames = (row) =>
  tags.value
    .filter((t) => row.tagIds.includes(t.id))
    .map((t) => t.name)
    .join('、')
const domains = ref([]),
  sets = ref([]),
  draft = ref(null),
  source = ref(null)
const trial = ref(false)
const busy = ref(false),
  error = ref(''),
  notice = ref(''),
  search = ref(''),
  filterDomain = ref('')
const errorBox = ref(null)
const modes = { DERIVED: '衍生指标', STANDARD: '标准聚合', DIRECT: '直接取值', CUSTOM: '自定义聚合' }
const required = {
  name: '指标名称',
  code: '指标编码',
  unit: '单位',
  department: '主责部门',
  owner: '业务负责人',
  techOwner: '技术负责人',
  definition: '业务定义',
}
const domainName = (id) => domains.value.find((d) => d.id === id)?.name
const { items: rows, page, total, loading, load: loadPage } = usePage('/metrics/page',
  () => ({ live: props.directory, domain: filterDomain.value, search: search.value }), error)
const dsSearch = ref('')
const { items: choices, page: dsPage, total: dsTotal, load: loadChoices } = usePage('/datasets/page',
  () => ({ search: dsSearch.value }), error)
const datasetOptions = computed(() => {
  const selected = sets.value.find(d => d.id === draft.value?.datasetId)
  return selected && !choices.value.some(d => d.id === selected.id) ? [selected, ...choices.value] : choices.value
})
const config = computed(() => draft.value.config)
const calc = computed(() => config.value.calculation)
const fields = computed(
  () =>
    source.value?.config.fields.map((f, i) => {
      const type = source.value.columns[i].type
        .toUpperCase()
        .split('(')[0]
        .replace(/V[23]$/, '')
      return {
        ...f,
        id: f.name,
        type: ['SMALLINT', 'TINYINT', 'LARGEINT', 'INTEGER', 'DOUBLE', 'FLOAT'].includes(type)
          ? 'DECIMAL'
          : type,
      }
    }) || []
)
const allowed = computed(() => fields.value.filter((f) => f.calc))
const dimensions = computed(() => fields.value.filter((f) => f.group))
const dimensionLabel = computed(() => calc.value.mode === 'DIRECT' ? '可显示的识别字段' : '可分组字段')
const partition = computed(() => config.value.partition)
const invalidFields = computed(() =>
  (config.value.dimensions || []).filter((id) => !dimensions.value.some((f) => f.name === id))
)
async function run(fn) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    await fn()
  } catch (e) {
    error.value = e.message
    await nextTick()
    if (review.value?.impact) reviewPanel.value.scrollTop = 0
    else errorBox.value?.scrollIntoView({ block: 'nearest' })
  } finally {
    busy.value = false
  }
}
async function lookups() {
  ;[domains.value, tags.value] = await Promise.all([api('/metric-domains'), api('/tags/options')])
}
async function load(next) {
  await Promise.all([lookups(), loadPage(next)])
}
async function datasetsFor(ids) {
  const unique = [...new Set(ids.filter(Boolean))]
  sets.value = (await Promise.all(unique.map(selected =>
    api('/datasets/page?' + new URLSearchParams({ page: 1, selected }))))).flatMap(r => r.items)
}
async function dependencies(ids) {
  catalog.value = ids.length ? await api('/metrics/catalog/dependencies', {
    method: 'POST', body: { ids, codes: [] }
  }) : []
}
onMounted(() => run(() => props.trialId ? Promise.all([loadPage(1), startTrial({ id: props.trialId })]) : load()))
function changeDomain() {
  const d = domains.value.find((t) => t.id === draft.value.domainId)
  config.value.department = d.dept
  config.value.owner = d.owner
}
function resetCalculation(mode) {
  config.value.calculation = {
    mode,
    ...(mode === 'STANDARD'
      ? { function: 'SUM', field: '' }
      : mode === 'CUSTOM'
      ? { expression: '' }
      : { field: '' }),
  }
}
function partitionFor(ds) {
  const column = ds.config.partition.column
  return { column, mode: column ? 'LATEST' : 'ALL' }
}
async function selectDataset(id) {
  if (id === draft.value.datasetId) return
  sets.value = datasetOptions.value.filter(d => d.id === id)
  const ds = id ? await api('/datasets/' + id) : null
  source.value = ds
  draft.value.datasetId = id
  draft.value.datasetRevision = ds?.config.revision
  resetCalculation(calc.value.mode)
  Object.assign(config.value, {
    dimensions: [],
    trialFields: null,
    fixedFilter: emptyFilter(),
    partition: ds ? partitionFor(ds) : null,
  })
  config.value.techOwner = ds?.config.owner || ''
}
const reviewPanel = ref(null)
const restoreDialog = ref(null)
const pendingRestore = ref(null)
function closeReview() {
  if (busy.value) return
  if (review.value?.impact) reviewPanel.value?.close()
  review.value = null
  error.value = ''
}
const inspecting = ref(false)
async function inspect(row, action) {
  inspecting.value = action === 'detail' || action === 'versions'
  try {
    await loadReview(row, action)
  } finally {
    inspecting.value = false
  }
}
async function loadReview(row, action) {
  const path = '/metrics/' + row.id
  if (action === 'detail') row = await api('/metrics/catalog/' + row.id)
  const version = row.publishedVersion
  const versions = []
  if (version && ['versions', 'publish'].includes(action)) {
    versions.push(await api(path + '/versions/' + version))
    if (action === 'versions' && version > 1) versions.push(await api(path + '/versions/' + (version - 1)))
  }
  await datasetsFor([row.datasetId, ...versions.map(v => v.snapshot.datasetId)])
  await dependencies([...new Set([...Object.keys(versions[0]?.context?.upstream || {}),
    ...Object.values(row.config?.bindings || {})])])
  const impact = ['publish', 'disable'].includes(action)
    ? await api(path + '/impact?disable=' + (action === 'disable'))
    : null
  if (action === 'publish' && impact.candidate.revision !== row.revision)
    throw Error('草稿已更新，请重新打开并验算')
  review.value = { row, action, versions, impact }
  await nextTick()
  if (impact) reviewPanel.value.showModal()
}
async function submit(body) {
  const { row, action } = review.value
  await api('/metrics/' + row.id + '/' + action, { method: 'POST', body })
  reviewPanel.value.close()
  review.value = null
  back()
  notice.value = row.name + (action === 'publish' ? ' 已发布' : ' 已停用')
  await load()
}
function askRestore(snapshot) {
  pendingRestore.value = snapshot
  restoreDialog.value.showModal()
}
async function restore(publish) {
  const { row } = review.value
  const snapshot = pendingRestore.value
  restoreDialog.value.close()
  await open(row, false, snapshot)
  if (snapshot.datasetId && !source.value) return
  notice.value = '已载入 V' + snapshot.publishedVersion + '，请核对当前字段和引用后保存草稿。'
  if (publish) await save('publish')
}
async function createDerived() {
  await open()
  config.value.calculation = { mode: 'DERIVED', expression: '' }
  config.value.dimensions = null
}
async function open(row, copy = false, snapshot = null) {
  await lookups()
  const data = row
    ? props.directory
      ? await api('/metrics/catalog/' + row.id)
      : await api('/metrics/' + row.id)
    : {
        name: '',
        code: '',
        domainId: '',
        datasetId: '',
        tagIds: [],
        config: {
          definition: '',
          unit: '',
          digits: 0,
          department: '',
          owner: '',
          techOwner: '',
          calculation: { mode: 'STANDARD', function: 'SUM', field: '' },
          dimensions: [],
          trialFields: null,
          fixedFilter: emptyFilter(),
        },
      }
  if (snapshot) {
    const { revision } = data
    if (revision !== row.revision) throw Error('草稿已变更，请刷新')
    Object.assign(data, JSON.parse(JSON.stringify(snapshot)), {
      revision,
    })
    data.tagIds = data.tagIds.filter((id) =>
      tags.value.some((t) => t.id === id && t.enabled && t.scope !== 'JOB')
    )
  }
  await dependencies(Object.values(data.config.bindings || {}))
  if (data.config.bindings) {
    const missing = []
    data.config.calculation.expression = data.config.calculation.expression.replace(
      /\$\{(\w+)\}/g,
      (token, code) => {
        const id = data.config.bindings[code.toUpperCase()]
        const node = catalog.value.find((d) => d.id === id)
        if (!node) missing.push(code)
        return node ? '${' + node.code + '}' : token
      }
    )
    if (missing.length) notice.value = '以下上游已停用，请修改引用或先恢复上游：' + missing.join('、')
    data.config.bindings = Object.fromEntries(
      Object.entries(data.config.bindings).map(([code, id]) => [
        catalog.value.find((d) => d.id === id)?.code || code, id,
      ])
    )
  }
  dsSearch.value = ''
  await datasetsFor([data.datasetId])
  if (!props.directory && data.config.calculation.mode !== 'DERIVED') await loadChoices(1)
  if (data.datasetId && !sets.value.some(d => d.id === data.datasetId)) {
    data.datasetId = ''
    data.datasetRevision = null
    data.stale = true
    notice.value = '原数据集已删除，请重新选择数据集，核对计算口径并保存草稿。'
  }
  const ds = data.datasetId ? await api('/datasets/' + data.datasetId) : null
  if (ds && !props.directory) {
    if (data.datasetRevision !== ds.config.revision)
      notice.value = '数据集已更新，请核对字段、分区和固定条件后重新保存。'
    data.datasetRevision = ds.config.revision
    if (data.config.partition.column !== ds.config.partition.column) data.config.partition = partitionFor(ds)
  }
  if (copy) {
    Object.assign(data, { id: null, revision: null, name: '', code: '' })
    data.tagIds = data.tagIds.filter((id) =>
      tags.value.some((t) => t.id === id && t.enabled && t.scope !== 'JOB')
    )
  }
  review.value = null
  draft.value = data
  source.value = ds
}
async function startTrial(row) {
  await open(row)
  if (!source.value && calc.value.mode !== 'DERIVED') return
  if (draft.value.stale) throw Error('请先核对主题域与数据集，并重新保存草稿')
  pendingDraft.value = false
  trial.value = true
  if (props.directory) pendingDraft.value = (await api('/metrics/' + row.id)).dirty
}
function back() {
  trial.value = false
  draft.value = source.value = null
  notice.value = error.value = ''
}
async function save(next = 'list') {
  const d = draft.value,
    c = config.value
  const missing = Object.entries(required)
    .filter(([key]) => !(d[key] ?? c[key])?.trim())
    .map(([, label]) => label)
  if (!d.domainId) missing.push('主题域')
  const derived = calc.value.mode === 'DERIVED'
  if (!derived && !source.value) missing.push('数据集')
  if (d.code && codeError(d.code)) throw Error('指标编码格式错误。' + codeHint)
  if (missing.length) throw Error('请填写' + missing.join('、'))
  if (!Number.isInteger(c.digits) || c.digits < 0 || c.digits > 10) throw Error('小数位数应为 0 至 10')
  if (derived && !calc.value.expression?.trim()) throw Error('请填写衍生公式')
  const p = c.partition,
    fixed = c.fixedFilter
  if (!derived) {
    if (calc.value.mode !== 'CUSTOM' && !allowed.value.some((f) => f.name === calc.value.field))
      throw Error('请选择可计算字段')
    if (invalidFields.value.length) throw Error('请移除失效字段')
    if (!fixed.manual) condition(fixed, { fields: fields.value })
    if (['DAY', 'RANGE'].includes(p.mode) && !p.start) throw Error('请选择分区日期')
    if (p.mode === 'RANGE' && (!p.end || p.end < p.start)) throw Error('请核对分区范围')
  }
  const body = {
    ...d,
    config: derived
      ? { ...c, partition: null, fixedFilter: null }
      : {
          ...c,
          trialFields: null,
          partition: {
            mode: p.mode,
            column: p.column,
            start: ['DAY', 'RANGE'].includes(p.mode) ? p.start : null,
            end: p.mode === 'RANGE' ? p.end : null,
          },
          fixedFilter: fixed.manual ? { ...fixed, rules: [] } : { ...fixed, sql: '' },
        },
  }
  const saved = await api('/metrics' + (d.id ? '/' + d.id + '/draft' : ''), {
    method: d.id ? 'PUT' : 'POST',
    body,
  })
  back()
  search.value = filterDomain.value = ''
  await load(1)
  if (next === 'trial') await startTrial(saved)
  if (next === 'publish') await inspect(saved, 'publish')
  notice.value = saved.name + ' 草稿已保存 · 修订 ' + saved.revision
}
const removalDialog = ref(null)
const removal = ref(null)
const removalError = ref('')
function askRemoval(row) {
  removal.value = row
  removalError.value = error.value = notice.value = ''
  removalDialog.value.showModal()
}
async function removeMetric() {
  const row = removal.value
  const suffix = row.enabled ? '/draft' : ''
  try {
    await api('/metrics/' + row.id + suffix + '?revision=' + row.revision, { method: 'DELETE' })
  } catch (e) {
    removalError.value = e.message
    return
  }
  removalDialog.value.close()
  notice.value = row.name + (row.enabled ? ' 已丢弃草稿' : ' 已删除')
  await load()
}
</script>
<template>
  <section class="mc">
    <div class="hero">
      <div>
        <h1>
          {{
            trial
              ? '指标验算'
              : draft
              ? draft.id
                ? '编辑指标'
                : '新增指标'
              : directory
              ? '指标目录'
              : '指标管理'
          }}
          <small v-if="draft">{{ calc.mode === 'DERIVED' ? '衍生指标' : '基础指标' }}</small>
        </h1>
        <p>
          {{
            trial
              ? '本次分区、分组与过滤不修改指标定义。'
              : draft
              ? '登记计算口径及允许的验算范围。'
              : directory
              ? '查看已发布指标的业务定义、计算口径与来源。'
              : '维护基础指标与衍生指标，核对影响后发布。'
          }}
        </p>
      </div>
      <div class="actions" v-if="!draft && !review">
        <button :disabled="busy" @click="run(load)">刷新</button
        ><button v-if="!directory" @click="run(createDerived)">＋ 新增衍生指标</button>
        <button v-if="!directory" class="primary" :disabled="busy" @click="run(() => open())">
          ＋ 新增指标
        </button>
      </div>
      <button v-else-if="draft" :disabled="busy" @click="back">
        ‹ 返回{{ directory ? '指标目录' : '指标管理' }}
      </button>
    </div>
    <div ref="errorBox">
      <p role="alert" v-if="error && !review?.impact" class="alert error">{{ $zh(error) }}</p>
      <p role="status" v-if="notice" class="alert">{{ $zh(notice) }}</p>
    </div>
    <fieldset :disabled="busy">
      <dialog ref="removalDialog" class="metric-modal" aria-labelledby="removal-title"
        @cancel="busy && $event.preventDefault()">
        <div v-if="removal" class="panel pad">
          <h2 id="removal-title">{{ removal.enabled ? '丢弃草稿' : '删除指标' }}</h2>
          <p><strong>{{ removal.name }}</strong> · {{ removal.code }}</p>
          <p v-if="removal.enabled">丢弃未发布的修改，恢复至当前发布版本 V{{ removal.publishedVersion }}。</p>
          <p v-else-if="removal.publishedVersion">将删除此已停用指标及未发布的修改，释放名称和编码。历史发布版本和操作记录会保留。</p>
          <p v-else>此指标尚未发布，删除草稿后无法恢复。</p>
          <p v-if="removalError" role="alert" class="alert error">{{ $zh(removalError) }}</p>
          <div class="actions">
            <button autofocus @click="removalDialog.close()">取消</button>
            <button class="primary" @click="run(removeMetric)">{{ removal.enabled ? '确认丢弃' : '确认删除' }}</button>
          </div>
        </div>
      </dialog>
      <dialog ref="restoreDialog" class="metric-modal" aria-label="恢复历史版本">
        <div class="panel pad">
          <h2>恢复历史版本 · V{{ pendingRestore?.publishedVersion }}</h2>
          <p>{{ pendingRestore?.name }} · {{ pendingRestore?.code }}</p>
          <p class="hint">保存后将替换当前草稿。发布前仍需核对验算结果和影响范围。</p>
          <div class="actions">
            <button @click="restoreDialog.close()">取消</button>
            <button @click="run(() => restore(false))">载入草稿</button>
            <button class="primary" @click="run(() => restore(true))">保存并发布</button>
          </div>
        </div>
      </dialog>
      <component v-if="review" :is="review.impact ? 'dialog' : 'div'" ref="reviewPanel"
        :class="{ 'metric-modal': review.impact, 'publish-modal': review.action === 'publish' }"
        :aria-label="review.action==='disable' ? '停用确认' : review.action==='publish' ? '发布确认' : undefined"
        @cancel.prevent="closeReview">
        <p v-if="error && review.impact" role="alert" class="alert error">{{ $zh(error) }}</p>
        <MetricVersions
        v-bind="review"
        :sets="sets"
        :domains="domains"
        :catalog="catalog"
        :tags="tags"
        @close="closeReview"
        @restore="askRestore"
        @submit="(body) => run(() => submit(body))"
        @trial="(r) => run(() => startTrial(r))"
      />
      </component>
      <p v-if="inspecting" class="hint">正在读取…</p>
      <div v-if="!inspecting && !draft && (!review || review.impact)" class="panel gridcard">
        <div class="tools">
          <input
            type="search"
            v-model="search"
            :placeholder="
              directory ? '搜索名称、编码、定义、部门、标签或负责人' : '搜索名称、编码、标签、数据集或负责人'
            "
          /><select aria-label="筛选主题域" v-model="filterDomain">
            <option value="">全部主题域</option>
            <option v-for="d in domains" :value="d.id">{{ d.name }}</option></select
          ><span class="hint">共 {{ total }} 个指标</span>
        </div>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th>指标名称 / 编码</th>
                <th>主题域</th>
                <th>数据集</th>
                <th>计算方式</th>
                <th>业务负责人</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in rows" :key="r.id">
                <td>
                  <strong>{{ r.name }}</strong
                  ><code>{{ r.code }}</code>
                  <small class="hint">{{ tagNames(r) }}</small>
                </td>
                <td>{{ domainName(r.domainId) }}</td>
                <td>{{ r.datasetId ? r.datasetName || '数据集已删除' : '指标引用' }}</td>
                <td>{{ $zh(modes[r.mode]) }}</td>
                <td>{{ r.owner }}</td>
                <td>
                  <span v-if="r.publishedVersion" class="pill"
                    >{{ r.enabled ? '已发布' : '已停用' }} V{{ r.publishedVersion }}</span
                  >
                  <small v-if="r.dirty || r.stale"
                    >{{ r.stale ? '待核对' : '草稿' }} · {{ r.revision }}</small
                  >
                </td>
                <td>
                  <div class="actions">
                    <button class="link" @click="run(() => startTrial(r))">验算</button>
                    <button v-if="directory" class="link" @click="run(() => inspect(r, 'detail'))">
                      详情
                    </button>
                    <template v-else>
                      <button class="link" @click="run(() => open(r))">编辑</button
                      ><button class="link" @click="run(() => open(r, true))">复制</button
                      ><button v-if="r.dirty" class="link" @click="run(() => inspect(r, 'publish'))">
                        {{ r.publishedVersion && !r.enabled ? '恢复发布' : '发布' }}
                      </button>
                      <button
                        v-if="r.publishedVersion"
                        class="link"
                        @click="run(() => inspect(r, 'versions'))"
                      >
                        版本
                      </button>
                      <button v-if="r.enabled" class="link" @click="run(() => inspect(r, 'disable'))">
                        停用
                      </button>
                      <button
                        v-if="!r.enabled || r.dirty"
                        class="link"
                        @click="askRemoval(r)"
                      >
                        {{ r.enabled ? '丢弃' : '删除' }}
                      </button>
                    </template>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <PageControls v-if="total > 20" :page="page" :total="total" :busy="loading || busy" @change="loadPage" />
        <p class="empty" v-if="!rows.length">
          {{
            busy
              ? '正在读取…'
              : search || filterDomain
              ? '没有匹配的指标'
              : directory
              ? '暂无已发布指标'
              : '暂无指标，请先选择主题域和数据集建立草稿。'
          }}
        </p>
      </div>
      <MetricTrial
        v-else-if="trial"
        :draft="draft"
        :fields="fields"
        :source="source?.config"
        :catalog="catalog"
        :published="directory"
        :pending-draft="pendingDraft"
        @draft-trial="$emit('draft-trial',draft.id)"
        @edit="trial = false"
        @publish="run(() => inspect(draft, 'publish'))"
      />
      <template v-else-if="draft">
        <div class="panel pad">
          <h2>基本信息</h2>
          <p id="metric-code-hint" class="hint">
            指标编码全局唯一。{{ $zh(codeHint) }}建议使用主题域前缀，可省略。
          </p>
          <div class="fields spaced code-fields draft-fields">
            <label
              ><span class="required-mark">指标名称</span><input aria-required="true"
                aria-label="指标名称"
                v-model.trim="draft.name"
                maxlength="128"
                placeholder="主题域内唯一"
            /></label>
            <label
              ><span class="required-mark">指标编码</span><input aria-required="true"
                aria-label="指标编码"
                aria-describedby="metric-code-hint"
                v-model.trim="draft.code"
                maxlength="64"
                placeholder="例如 RES_PAPER_CNT"
            /></label>
            <DomainPicker by-id v-model="draft.domainId" :domains="domains" @change="changeDomain" />
            <label><span class="required-mark">单位</span><input aria-required="true" aria-label="单位" maxlength="32" v-model.trim="config.unit" /></label>
            <label><span class="required-mark">小数位数</span><input aria-required="true" type="number" min="0" max="10" v-model.number="config.digits" /></label>
            <MetricTags v-model="draft.tagIds" :tags="tags" />
            <label v-for="key in ['department', 'owner', 'techOwner']"
              ><span class="required-mark">{{ $zh(required[key]) }}</span><input aria-required="true" :aria-label="$zh(required[key])" maxlength="128" v-model.trim="config[key]"
            /></label>
          </div>
          <label class="spaced"
            ><span class="required-mark">业务定义</span><textarea aria-required="true"
              aria-label="业务定义"
              rows="2"
              maxlength="2000"
              v-model.trim="config.definition"
            />
          </label>
        </div>
        <DerivedFormula
          v-if="calc.mode === 'DERIVED'"
          class="spaced"
          :id="draft.id"
          v-model="calc.expression"
          v-model:dimensions="config.dimensions"
        />
        <div v-else class="panel pad spaced">
          <h2>计算口径</h2>
          <div class="fields spaced">
            <label>搜索数据集<input type="search" v-model="dsSearch" placeholder="名称、编码、来源或负责人" /></label>
            <label
              ><span class="required-mark">数据集</span><select aria-required="true"
                aria-label="数据集"
                :value="draft.datasetId"
                @change="run(() => selectDataset($event.target.value))"
              >
                <option value="">请选择数据集</option>
                <option v-for="ds in datasetOptions" :value="ds.id">{{ ds.name }} · {{ ds.source }}</option>
              </select></label
            >
            <template v-if="source">
              <label
                >计算方式<select :value="calc.mode" @change="resetCalculation($event.target.value)">
                  <option v-for="(label, key) in modes" :value="key">{{ $zh(label) }}</option>
                </select></label
              >
              <label v-if="calc.mode === 'STANDARD'"
                >聚合函数<select v-model="calc.function">
                  <option v-for="fn in ['SUM', 'COUNT', 'COUNT DISTINCT', 'AVG', 'MIN', 'MAX']">
                    {{ fn }}
                  </option>
                </select></label
              >
              <label v-if="calc.mode !== 'CUSTOM'"
                ><span class="required-mark">计算字段</span><select aria-required="true" v-model="calc.field">
                  <option value="">请选择可计算字段</option>
                  <option v-for="f in allowed" :value="f.name">{{ fieldLabel(f) }}</option>
                </select></label
              >
            </template>
          </div>
          <PageControls v-if="dsTotal > 20" :page="dsPage" :total="dsTotal" @change="loadChoices" />
          <p v-if="!dsTotal && !dsSearch && !sets.length" class="hint">请先在资产中心登记数据集。</p>
          <template v-if="source">
            <p v-if="!allowed.length" class="alert error">数据集未开放可计算字段，请先在数据集管理中配置。</p>
            <template v-if="calc.mode === 'CUSTOM'"
              ><label class="spaced"
                ><span class="required-mark">自定义 AGG</span><textarea aria-required="true"
                  aria-label="自定义 AGG"
                  rows="3"
                  v-model="calc.expression"
                  placeholder="SUM(papers) / NULLIF(SUM(total), 0)"
                /></label
              ><span class="hint">可计算字段　{{ allowed.map((f) => f.name).join('、') }}</span></template
            >
            <div class="fields spaced" v-if="partition.column">
              <label
                >分区读取策略（{{ partition.column }}）<select
                  aria-label="分区读取策略"
                  v-model="partition.mode"
                >
                  <option v-for="(label, key) in partitions" :value="key">{{ $zh(label) }}</option>
                </select></label
              >
              <label v-if="['RANGE', 'DAY'].includes(partition.mode)"
                ><span class="required-mark">分区日期</span><input aria-required="true" type="date" v-model="partition.start"
              /></label>
              <label v-if="partition.mode === 'RANGE'"
                ><span class="required-mark">结束日期</span><input aria-required="true" type="date" v-model="partition.end"
              /></label>
            </div>
          </template>
        </div>
        <template v-if="source">
          <div class="panel pad spaced">
            <FilterBox
              :key="draft.datasetId"
              title="固定过滤"
              :ds="{ fields }"
              v-model="config.fixedFilter"
            />
          </div>
          <div class="panel pad spaced">
            <div class="bar field-heading">
              <h3>{{ $zh(dimensionLabel) }}</h3>
              <SelectionActions
                :label="dimensionLabel"
                :count="config.dimensions.length"
                :total="dimensions.length"
                @select="config.dimensions = $event ? dimensions.map((f) => f.name) : []"
              />
            </div>
            <div class="options spaced">
              <label v-for="f in dimensions" :key="f.name">
                <input type="checkbox" v-model="config.dimensions" :value="f.name" />{{ fieldLabel(f) }}
              </label>
              <span class="hint" v-if="!dimensions.length">数据集未开放此类字段</span>
            </div>
            <button class="link" v-for="id in invalidFields" :key="id"
              @click="config.dimensions = config.dimensions.filter((f) => f !== id)">
              移除失效字段 {{ id }}
            </button>
          </div>
          <p v-if="Array.isArray(config.trialFields)" class="hint">保存草稿后，验算筛选将沿用数据集设置，已发布版本保持不变。</p>
        </template>
        <div class="foot spaced">
          <span class="hint">保存后可选择分区和维度进行验算。</span>
          <div class="actions">
            <button @click="run(save)">保存草稿</button>
            <button class="primary" @click="run(() => save('trial'))">保存并验算</button>
          </div>
        </div>
      </template>
    </fieldset>
  </section>
</template>
<style scoped>
.metric-modal {
  padding: 0;
  border: 1px solid #e2e8f0;
  max-width: 580px;
  max-height: 86dvh;
  border-radius: 12px;
  box-shadow: 0 20px 56px #17365d30;
}
.metric-modal.publish-modal { max-width: 800px; }
.metric-modal::backdrop { background: #102b4a66; }
.metric-modal :deep(h2) { color: #17365d; }
.metric-modal :deep(.panel) { border: none; }
.metric-modal .actions { justify-content: flex-end; }

fieldset {
  min-width: 0;
  border: 0;
  padding: 0;
  margin: 0;
}
.spaced {
  margin-top: 16px;
}
.mc .field-heading {
  justify-content: flex-start;
  gap: 14px;
}
.field-heading :deep(.selection-actions) {
  margin-left: auto;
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
</style>
