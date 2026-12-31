<script setup>
import PageControls from '../shared/PageControls.vue'
import { usePage } from '../usePage'
import { aggregations, syncAggregation, valueOnly, columnDefinition, editableColumn, fieldChanges, quote } from './tableColumns'
import SourcePicker from '../metrics/SourcePicker.vue'
import TablePartitions from './TablePartitions.vue'
import TableSample from './TableSample.vue'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api } from '../api'
import { platformTime } from '../time'

const props = defineProps({ demo: Boolean, selecting: Boolean })
defineEmits(['job', 'back'])
const request = (path, body) => api('/table-admin' + path, body ? { method: 'POST', body } : {})
const db = ref(''),
  search = ref(''),
  catalog = ref({ databases: [], tables: [] })
const rows = computed(() => catalog.value.tables)
const page = ref(1)
const target = ref(''),
  detail = ref(null),
  tab = ref('字段结构'),
  extra = ref([])
const busy = ref(false),
  error = ref(''),
  notice = ref('')
const draft = ref(null),
  preview = ref(null),
  confirmation = ref('')
const editor = ref(null)
const historyDialog = ref(null)
const { items: recent, page: recentPage, total: recentTotal, load: loadRecent } =
  usePage('/table-admin/history/page', () => ({ target: '' }), error)
const { items: historyRows, page: historyPage, total: historyTotal, load: loadChanges } =
  usePage('/table-admin/history/page', () => ({ target: target.value }), error,
    () => !!detail.value && tab.value === '变更记录')
async function showHistory() {
  await loadRecent(1)
  historyDialog.value.showModal()
}
function resetList() {
  detail.value = null
  notice.value = error.value = ''
}
function revise() {
  preview.value = null
  confirmation.value = ''
}
const statusText = {
  SUBMITTED: '已提交（旧记录）',
  SUBMITTING: '提交中',
  RUNNING: '执行中',
  SUCCEEDED: '成功',
  FAILED: '失败',
  CHECK_REQUIRED: '需核对',
}
const models = { DUP: 'Duplicate', UNI: 'Unique', AGG: 'Aggregate' }
const size = (bytes) =>
  bytes === ''
    ? '—'
    : Number(bytes) < 1024
    ? bytes + ' B'
    : Number(bytes) < 1048576
    ? (bytes / 1024).toFixed(1) + ' KB'
    : (bytes / 1048576).toFixed(1) + ' MB'
const active = (history) => history?.some((r) => ['SUBMITTING', 'RUNNING'].includes(r.state))
const pending = computed(() => active(detail.value?.history))
const ddlDialog = ref(null)
const currentTable = computed(() => catalog.value.tables.find((row) => row.name === target.value))
const changes = computed(() => (draft.value?.kind === '编辑表结构' ? fieldChanges(draft.value.fields) : []))
const changeKinds = computed(() => new Map(changes.value.map((c) => [c.field, c.kind])))
const dragIndex = ref(null)
function moveField(to) {
  if (dragIndex.value === null) return
  const fields = draft.value.fields
  const from = dragIndex.value
  if (fields[from].isKey === fields[to].isKey) fields.splice(to, 0, fields.splice(from, 1)[0])
  dragIndex.value = null
}
function duplicate(f) {
  const { original, deleted, ...copy } = f
  return { ...copy, name: f.name + '_copy' }
}
function insertField(i, copy) {
  const fields = draft.value.fields
  const field = copy ? duplicate(fields[i]) : column()
  if (draft.value.kind === '编辑表结构') {
    field.inserted = i < fields.length - 1
    field.agg = /AGGREGATE KEY/i.test(detail.value.ddl) ? field.agg || 'SUM' : ''
  }
  if (draft.value.kind === '建表') {
    field.rowId = ++fieldId
    field.isKey = false
    i = Math.max(i, keyFields.value.length - 1)
  }
  fields.splice(i + 1, 0, field)
}
function undo(f, i) {
  if (f.original) draft.value.fields[i] = { ...f.original, original: f.original }
  else draft.value.fields.splice(i, 1)
}
function showMore(event) {
  const action = event.target.value
  event.target.value = ''
  if (action === '建表 DDL') ddlDialog.value.showModal()
  else if (action === '重载结构') run(() => open(target.value))
  else if (action) edit(action)
}
let pollTimer,
  disposed = false
onUnmounted(() => {
  disposed = true
  clearInterval(pollTimer)
})
async function poll() {
  if (busy.value || draft.value || (!pending.value && !(historyDialog.value?.open && active(recent.value))))
    return
  const last = detail.value
  busy.value = true
  try {
    if (historyDialog.value?.open) await loadRecent()
    if (!active(last?.history)) return
    const name = target.value
    const history = await request(url('history', name))
    if (disposed || last !== detail.value) return
    if (tab.value === '变更记录') await loadChanges()
    if (active(history)) last.history = history
    else {
      const data = await request(url('detail', name))
      if (last !== detail.value || disposed) return
      detail.value = data
      const ids = new Set(last.history.filter((r) => active([r])).map((r) => r.change_id))
      const entry = history.find((r) => ids.has(r.change_id))
      notice.value = entry
        ? '字段变更 · ' + statusText[entry.state] + ' ' + (entry.detail || '')
        : '已刷新表结构'
      await load()
    }
    error.value = ''
  } catch (e) {
    error.value = '刷新变更状态失败 · ' + e.message
  } finally {
    busy.value = false
  }
}
const tableProperties = computed(() => {
  const text = detail.value?.ddl.split(/PROPERTIES\s*\(/i).at(-1) || ''
  return Array.from(text.matchAll(/"([^"]+)"\s*=\s*"([^"]*)"/g), ([, key, value]) => ({ key, value }))
})
function editProperty(row) {
  edit('修改属性')
  draft.value.property = row.key
  draft.value.value = row.value
}
let fieldId = 0
const column = () => ({ rowId: ++fieldId, isKey: false, name: '', type: 'BIGINT', nullable: true, comment: '', defaultValue: '', agg: 'SUM' })
const types = [
  'DATE',
  'DATETIME',
  'DATETIME(3)',
  'DATETIME(6)',
  'CHAR(32)',
  'JSON',
  'BITMAP',
  'HLL',
  'ARRAY<STRING>',
  'ARRAY<INT>',
  'ARRAY<BIGINT>',
  'ARRAY<DATE>',
  'BIGINT',
  'INT',
  'TINYINT',
  'SMALLINT',
  'LARGEINT',
  'FLOAT',
  'VARCHAR(128)',
  'VARCHAR(255)',
  'DECIMAL(18,2)',
  'STRING',
  'BOOLEAN',
  'DOUBLE',
]
const propertyLabels = {
  replication_num: '副本数',
  'dynamic_partition.enable': '启用动态分区',
  'dynamic_partition.start': '起始偏移',
  'dynamic_partition.end': '结束偏移',
  'dynamic_partition.time_unit': '分区时间单位',
  'dynamic_partition.prefix': '分区名前缀',
  'dynamic_partition.buckets': '分区分桶数',
  compression: '压缩方式',
  replication_allocation: '副本分配',
  enable_unique_key_merge_on_write: '写时合并',
}
const properties = [
  'replication_num',
  'dynamic_partition.enable',
  'dynamic_partition.start',
  'dynamic_partition.end',
  'dynamic_partition.time_unit',
  'dynamic_partition.prefix',
  'dynamic_partition.buckets',
]
async function run(fn) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    await fn()
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
let listToken = 0
let searchTimer
async function load(next = page.value) {
  clearTimeout(searchTimer)
  const token = ++listToken
  const result = await request('?' + new URLSearchParams({ database: db.value, search: search.value, page: next }))
  if (token !== listToken) return
  const last = Math.max(1, Math.ceil(result.total / 20))
  if (next > last) return load(last)
  catalog.value = result
  page.value = next
}
watch([db, search], () => {
  listToken++
  catalog.value.tables = []
  catalog.value.total = 0
  clearTimeout(searchTimer)
  searchTimer = setTimeout(() => load(1).catch(e => error.value = e.message), 300)
}, { flush: 'sync' })
onUnmounted(() => clearTimeout(searchTimer))
onMounted(() => {
  if (!props.demo) {
    run(load)
    pollTimer = setInterval(poll, 3000)
  }
})
function url(path, name = target.value) {
  return '/' + path + '?target=' + encodeURIComponent(name)
}
async function open(name) {
  const data = await request(url('detail', name))
  detail.value = data
  target.value = name
  tab.value = '字段结构'
}
async function selectTab(name) {
  if (name === '分区管理') {
    const parts = await request(url('partitions'))
    if (tab.value === name) detail.value = await request(url('detail'))
    extra.value = parts
  }
  if (name === '变更记录') {
    const history = await request(url('history'))
    if (pending.value && !active(history)) detail.value = await request(url('detail'))
    else detail.value.history = history
  }
  tab.value = name
  if (name === '变更记录') await loadChanges(1)
}
function edit(kind, field = {}) {
  error.value = notice.value = confirmation.value = ''
  preview.value = null
  draft.value = {
    kind,
    database: db.value || '',
    name: '',
    model: 'DUPLICATE',
    bucket: [],
    buckets: '3',
    partitionId: null,
    replicas: 1,
    partition: 'daily',
    comment: '',
    raw: '',
    fields:
      kind === '编辑表结构'
        ? detail.value.columns.map(editableColumn)
        : kind === '建表'
        ? [
            { ...column(), isKey: true, name: 'dt', type: 'DATE', nullable: false },
          ]
        : [
            {
              ...column(),
              ...field,
              nullable: field.nullable !== 'NO',
              type:
                field.type
                  ?.toUpperCase()
                  .replace(/^(BIGINT|INT|SMALLINT|TINYINT)\(\d+\)$/, '$1')
                  .replace('DECIMALV3', 'DECIMAL') || 'BIGINT',
            },
          ],
    previous: field.name,
    property: properties[0],
    value: '',
    start: '',
    end: '',
  }
  if (kind === '建表') draft.value.partitionId = draft.value.fields[0].rowId
  editor.value.showModal()
}
function changeType(f, type) {
  f.type = type
  if (draft.value.kind === '建表' || f.agg) syncAggregation(f)
}
const keyLabel = computed(() => ({ DUPLICATE: '排序键', UNIQUE: '唯一键', AGGREGATE: '聚合键' })[draft.value?.model])
const keyFields = computed(() => draft.value?.fields.filter(f => f.isKey) || [])
function toggleKey(f, checked) {
  f.isKey = checked
  draft.value.fields.sort((a,b) => Number(b.isKey) - Number(a.isKey))
}
function definition(f) {
  const d = draft.value
  return columnDefinition(f, d.model === 'AGGREGATE' && !f.isKey ? f.agg || 'SUM' : '')
}
const bucketNames = computed(() => {
  const d = draft.value
  if (d?.kind !== '建表') return []
  const fields = d.model === 'DUPLICATE' ? d.fields : keyFields.value
  return [...new Set(fields.filter(f => !valueOnly(f.type)).map(f => f.name.trim()).filter(Boolean))]
})
const suggestedBucket = computed(() => {
  const d = draft.value
  const candidates = bucketNames.value.filter(name => d.partition === 'none' || name !== partitionColumn.value?.name.trim())
  return candidates.find(name => keyFields.value.some(f => f.name.trim() === name)) || candidates[0]
})
watch(bucketNames, names => {
  const d = draft.value
  if (d?.kind === '建表') d.bucket = d.bucket.filter(name => names.includes(name))
})
const dateFields = computed(() => draft.value?.kind === '建表'
  ? draft.value.fields.filter(f => f.type.trim().toUpperCase() === 'DATE' && f.name.trim())
  : [])
const partitionColumn = computed(() => draft.value?.partition === 'none'
  ? null : dateFields.value.find(f => f.rowId === draft.value?.partitionId))
watch(partitionColumn, field => {
  if (!field) return
  field.nullable = false
  if (!field.isKey) toggleKey(field, true)
})
const change = computed(() => {
  const d = draft.value
  if (!d) return null
  if (d.kind === '新建库') return { action: 'CREATE_DATABASE', target: d.name.trim(), clause: d.comment.trim() }
  const creating = ['建表', '复制表', 'DDL 建表'].includes(d.kind)
  const data = {
    target: creating ? d.database + '.' + d.name.trim() : target.value,
    action: 'ALTER',
    snapshot: detail.value?.snapshot,
    clause: '',
  }
  switch (d.kind) {
    case '建表': {
      const keys = keyFields.value
        .map((f) => quote(f.name))
        .join(', ')
      const partition =
        d.partition === 'daily'
          ? ' AUTO PARTITION BY RANGE (date_trunc(' + quote(partitionColumn.value?.name || '') + ", 'day')) ()"
          : d.partition === 'range'
          ? ' PARTITION BY RANGE (' + quote(partitionColumn.value?.name || '') + ') ()'
          : ''
      data.action = 'CREATE'
      data.clause =
        '(' +
        d.fields.map(definition).join(', ') +
        ') ' +
        d.model +
        ' KEY (' +
        keys +
        ')' +
        (d.comment ? " COMMENT '" + d.comment + "'" : '') +
        partition +
        ' DISTRIBUTED BY HASH (' +
        d.bucket.map(quote).join(', ') +
        ') BUCKETS ' +
        d.buckets +
        ' PROPERTIES ("replication_num"="' +
        d.replicas +
        '")'
      break
    }
    case 'DDL 建表':
      data.action = 'CREATE'
      data.clause = d.raw
      break
    case '复制表':
      data.action = 'COPY'
      data.clause = target.value
      break
    case '删除表':
      data.action = 'DROP'
      break
    case '编辑表结构':
      data.action = 'COLUMNS'
      data.clauses = changes.value.map((c) => c.clause)
      break
    case '重命名字段':
      data.clause = 'RENAME COLUMN ' + quote(d.previous) + ' ' + quote(d.name)
      break
    case '修改属性':
      data.clause = 'SET ("' + d.property + '"="' + d.value + '")'
      break
    default:
      data.clause = d.raw
  }
  return data
})
const destructive = computed(
  () =>
    changes.value.some((c) => c.kind === '删除') ||
    /删除/.test(draft.value?.kind) ||
    /^DROP\s/i.test(change.value?.clause.trim())
)
function useSql() {
  draft.value.raw = change.value.clause
  draft.value.kind = 'DDL 建表'
}
async function check() {
  if (change.value.action === 'CREATE_DATABASE') {
    const name = change.value.target
    if (!/^[a-zA-Z_][a-zA-Z0-9_]{0,63}$/.test(name)) throw Error('请按提示填写数据库名称')
    if (catalog.value.databases.some(n => n.toLowerCase() === name.toLowerCase())) throw Error('数据库已存在')
  }
  if (change.value.action === 'CREATE' || change.value.action === 'COPY') {
    if (!draft.value.database || !draft.value.name.trim()) throw Error('请选择数据库并填写表名')
  }
  if (draft.value.kind === '建表') {
    const d = draft.value
    if (!d.comment.trim()) throw Error('请填写表注释')
    const missing = d.fields.findIndex(f => !f.comment.trim())
    if (missing >= 0) throw Error('请填写第 ' + (missing + 1) + ' 个字段的注释')
    if (!keyFields.value.length) throw Error('请至少勾选一个' + keyLabel.value)
    const invalidKey = keyFields.value.find(f => valueOnly(f.type))
    if (invalidKey) throw Error(invalidKey.name + ' 的类型不能作为 Key，请取消该字段的勾选')
    if (!d.bucket.length || d.bucket.some(name => !bucketNames.value.includes(name))) throw Error('请选择有效的 Hash 分桶字段')
    if (d.partition !== 'none' && (!partitionColumn.value?.isKey || partitionColumn.value.nullable))
      throw Error('请选择 DATE 类型的分区字段')
    if (new Set(d.fields.map((f) => f.name.trim().toLowerCase())).size !== d.fields.length)
      throw Error('字段名重复')
  }
  if (draft.value.kind === '编辑表结构') {
    if (!changes.value.length) throw Error('请先修改字段')
    const names = draft.value.fields.filter((f) => !f.deleted).map((f) => f.name.trim().toLowerCase())
    if (!names.length || names.includes('')) throw Error('请保留至少一个字段并填写字段名')
    if (new Set(names).size !== names.length) throw Error('字段名重复')
  }
  preview.value = await request('/preview', change.value)
}
async function execute() {
  const data = { ...change.value, token: preview.value.token }
  try {
    await request('/execute', data)
  } catch (e) {
    revise()
    throw e
  }
  editor.value.close()
  notice.value = '已提交至 Doris'
  detail.value = null
  await load()
  if (data.action === 'CREATE_DATABASE') {
    const visible = catalog.value.databases.includes(data.target)
    db.value = visible ? data.target : ''
    search.value = ''
    notice.value = '已创建数据库 · ' + data.target + (visible ? '' : '。当前只读账号暂不可见，请核对授权后刷新。')
    return
  }
  if (data.action !== 'DROP') await open(data.target)
  if (data.action !== 'DROP' && (data.action === 'COLUMNS' || /COLUMN/i.test(data.clause))) {
    tab.value = '变更记录'
    await loadChanges(1)
    notice.value = pending.value ? '已提交，执行结果将自动更新。' : '请查看本次变更结果'
  }
}
function close() {
  draft.value = null
  preview.value = null
  error.value = ''
}
</script>

<template>
  <section class="tm">
    <div class="hero">
      <div>
        <h1>{{ detail ? target : '表管理' }}</h1>
        <p>
          {{ detail ? 'Doris OLAP · ' + detail.columns.length + ' 个字段' : '管理 Doris 物理表及结构变更' }}
        </p>
      </div>
      <div class="actions" v-if="!demo">
        <button v-if="selecting" @click="$emit('back')">返回 Job 编辑</button>
        <template v-if="detail">
          <button @click="resetList">返回列表</button>
          <select class="more" aria-label="更多操作" @change="showMore" :disabled="busy">
            <option value="">更多操作</option>
            <option value="建表 DDL">建表 DDL</option>
            <option value="复制表">复制表</option>
            <option value="重载结构">重载结构</option>
            <option :disabled="pending" value="自定义 DDL">自定义 DDL</option>
            <option :disabled="pending" value="删除表">删除表</option>
          </select>
          <button :disabled="pending || busy" @click="edit('编辑表结构')">编辑表结构</button>
          <button class="primary" @click="$emit('job', target)">
            {{ selecting ? '填入当前 Job' : '以此表新建 Job' }}
          </button>
        </template>
        <template v-else
          ><button @click="run(showHistory)">变更记录</button
          ><button @click="edit('新建库')">＋ 新建库</button
          ><button @click="edit('DDL 建表')">DDL 建表</button
          ><button class="primary" @click="edit('建表')">＋ 新建表</button></template
        >
      </div>
    </div>
    <p v-if="demo" class="panel pad">表管理需要连接 Doris，请使用本机 Doris 验收环境。</p>
    <template v-else>
      <p class="error" v-if="error && !draft" role="alert">{{ $zh(error) }}</p>
      <p v-if="notice" role="status">{{ $zh(notice) }}</p>
      <fieldset :disabled="busy" class="panel pad">
        <template v-if="!detail">
          <div class="bar table-filters">
            <SourcePicker v-model="db" database :sources="catalog.databases" class="database-picker" />
            <label>表名或注释<input type="search" v-model="search" placeholder="搜索表名、注释" /></label><button @click="run(load)">
              刷新</button
            ><span>共 {{ catalog.total || 0 }} 张表</span>
          </div>
          <div class="scroll">
            <table>
              <thead>
                <tr>
                  <th>库名 / 表名</th>
                  <th>表注释</th>
                  <th>模型</th>
                  <th title="来自 Doris 元数据 PARTITION_NUM，可在分区管理查看明细">分区数</th>
                  <th title="来自 Doris 元数据 TABLE_ROWS，可能与实时 COUNT(*) 不同">估算行数</th>
                  <th>容量</th>
                  <th>目标 Job</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in rows" :key="row.name">
                  <td>
                    <button class="link" @click="run(() => open(row.name))">{{ row.name }}</button>
                  </td>
                  <td>{{ row.comment }}</td>
                  <td>{{ $zh(models[row.model] || row.model || '—') }}</td>
                  <td>{{ row.partitions || '—' }}</td>
                  <td>{{ row.rows || '—' }}</td>
                  <td>{{ size(row.bytes) }}</td>
                  <td>{{ row.jobs }}</td>
                  <td>
                    <button class="link" @click="run(() => open(row.name))">管理</button>
                    <button class="link" @click="$emit('job', row.name)">
                      {{ selecting ? '填入当前 Job' : '新增 Job' }}
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <PageControls v-if="catalog.total > 20" :page="page" :total="catalog.total" @change="n => run(() => load(n))" />
          <p v-if="!db">请选择数据库查看表。</p>
          <p v-else-if="!rows.length">{{ busy ? '正在加载…' : '暂无匹配的表' }}</p>
        </template>
        <template v-else>
          <p v-if="currentTable">
            {{ $zh(models[currentTable.model] || currentTable.model) }} · {{ currentTable.partitions }} 个分区 ·
            {{ size(currentTable.bytes) }} · {{ currentTable.jobs }} 个目标 Job
          </p>
          <div class="bar tabs">
            <button
              v-for="name in ['字段结构', '分区管理', '表属性', '数据预览', '变更记录']"
              :class="{ chosen: name === tab }"
              @click="run(() => selectTab(name))"
            >
              {{ $zh(name) }}
            </button>
            <span v-if="pending">变更执行中 · 自动刷新</span>
          </div>
          <p>
            目标 Job、数据集及直接引用指标 · {{ detail.dependencies.join('、') || '无' }}（不含 SQL 来源血缘）
          </p>
          <template v-if="tab === '字段结构'">
            <div class="scroll">
              <table>
                <thead>
                  <tr>
                    <th>字段名</th>
                    <th>类型</th>
                    <th>Key</th>
                    <th>允许空值</th>
                    <th>默认值</th>
                    <th>注释</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="f in detail.columns">
                    <td>{{ f.name }}</td>
                    <td>{{ f.type }}</td>
                    <td>{{ f.key }}</td>
                    <td>{{ f.nullable }}</td>
                    <td>{{ f.defaultValue }}</td>
                    <td>{{ f.comment }}</td>
                    <td>
                      <button class="link" :disabled="pending" @click="edit('重命名字段', f)">改名</button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </template>
          <template v-else-if="tab === '表属性'"
            ><button :disabled="pending" @click="edit('修改属性')">修改属性</button>
            <div class="scroll">
              <table>
                <thead>
                  <tr>
                    <th>属性</th>
                    <th>当前值</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="r in tableProperties">
                    <td>
                      {{ $zh(propertyLabels[r.key] || r.key) }}
                      <small v-if="propertyLabels[r.key]">{{ r.key }}</small>
                    </td>
                    <td>{{ r.value }}</td>
                    <td>
                      <button
                        class="link"
                        v-if="properties.includes(r.key)"
                        :disabled="pending"
                        @click="editProperty(r)"
                      >
                        修改
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </template>
          <TableSample
            v-else-if="tab === '数据预览'"
            :key="detail.snapshot"
            :target="target"
            :columns="detail.columns"
          />
          <template v-else-if="tab === '变更记录'">
            <button @click="run(() => selectTab(tab))">刷新记录</button>
            <article v-for="r in historyRows" :key="r.change_id" class="record">
              <div class="bar">
                <strong :class="r.state">{{ $zh(statusText[r.state]) }}</strong> {{ r.actor }} ·
                {{ platformTime(r.created_at) }}
                <span v-if="r.job_id">Doris Job {{ r.job_id }} {{ r.progress }}</span>
              </div>
              <pre>{{ r.ddl_sql }}</pre>
              <p class="red" v-if="r.detail">{{ r.detail }}</p>
            </article>
            <PageControls v-if="historyTotal > 20" :page="historyPage" :total="historyTotal" @change="loadChanges" />
            <p v-if="!historyRows.length">暂无变更记录</p>
          </template>
          <TablePartitions v-else-if="tab === '分区管理'" :rows="extra" :properties="tableProperties"
            :labels="propertyLabels" @refresh="run(() => selectTab(tab))" />
        </template>
      </fieldset>
    </template>
    <dialog ref="ddlDialog">
      <div class="bar">
        <h2>建表 DDL</h2>
        <button @click="ddlDialog.close()">关闭</button>
      </div>
      <pre>{{ detail?.ddl }}</pre>
    </dialog>
    <dialog ref="historyDialog">
      <div class="bar">
        <h2>表变更记录</h2>
        <button @click="historyDialog.close()">关闭</button>
      </div>
      <PageControls v-if="recentTotal > 20" :page="recentPage" :total="recentTotal" @change="loadRecent" />
      <p v-if="!recent.length">暂无变更</p>
      <article v-for="r in recent">
        <strong>{{ r.target_name }}</strong> · {{ r.actor }} · {{ platformTime(r.created_at) }} · {{ $zh(statusText[r.state]) }}
        <pre>{{ r.ddl_sql }}</pre>
        <p v-if="r.detail">{{ r.detail }}</p>
      </article>
    </dialog>
    <dialog
      :class="{ databaseDialog: draft?.kind === '新建库', wide: draft?.kind === '编辑表结构', creating: draft?.kind === '建表' && !preview }"
      ref="editor"
      @close="close"
      @cancel="busy && $event.preventDefault()"
    >
      <fieldset v-if="draft" :disabled="busy">
        <div class="bar">
          <h2>{{ $zh(draft.kind) }}</h2>
          <button @click="editor.close()">取消</button>
        </div>
        <p v-if="error" role="alert" class="error">{{ $zh(error) }}</p>
        <template v-if="!preview">
          <div v-if="draft.kind === '新建库'" class="databaseForm">
            <label><span class="required-mark">数据库名称</span><input aria-required="true" v-model="draft.name" maxlength="64" placeholder="例如 ads_research" /></label>
            <span>以字母或下划线开头，仅限英文字母、数字和下划线，最多 64 个字符。</span>
            <label>建库备注（选填）<input v-model="draft.comment" maxlength="256" placeholder="仅保存到平台变更记录" /></label>
          </div>
          <div class="bar settings" v-if="['建表', '复制表', 'DDL 建表'].includes(draft.kind)">
            <SourcePicker v-model="draft.database" database :sources="catalog.databases" class="database-picker half" />
            <label class="half"><span class="required-mark">表名</span><input required v-model="draft.name" /></label>
          </div>
          <template v-if="draft.kind === '建表'">
            <div class="bar settings">
              <label class="half"
                >表模型<select v-model="draft.model">
                  <option>DUPLICATE</option>
                  <option>UNIQUE</option>
                  <option>AGGREGATE</option>
                </select></label
              >
              <label class="half"><span class="required-mark">表注释</span><input required maxlength="512" v-model="draft.comment" /></label>
            </div>
            <div class="bar settings">
              <label><span class="required-mark">分桶数</span><input aria-required="true" title="填写正整数，或输入 AUTO 由 Doris 自动估算桶数" v-model="draft.buckets" /></label
              ><label><span class="required-mark">副本数</span><input aria-required="true" type="number" min="1" v-model="draft.replicas" /></label>
              <label
                >分区方式<select v-model="draft.partition">
                  <option value="none">无分区</option>
                  <option value="daily">按日自动分区</option>
                  <option value="range">手动日期范围</option>
                </select></label
              >
              <label><span :class="{ 'required-mark': draft.partition !== 'none' }">分区字段</span><select :aria-required="draft.partition !== 'none'" v-model="draft.partitionId" :disabled="draft.partition === 'none'">
                <option v-if="draft.partition === 'none'" :value="draft.partitionId">不适用</option>
                <template v-else>
                  <option v-if="!partitionColumn" disabled :value="draft.partitionId">请选择日期字段</option>
                  <option v-for="f in dateFields" :key="f.rowId" :value="f.rowId">{{ f.name }}</option>
                </template>
              </select></label>
            </div>
            <div class="key-summary">
              <strong class="required-mark">{{ $zh(keyLabel) }}</strong>
              <span>{{ keyFields.map(f => f.name || '未命名').join(' + ') || '请在字段定义中勾选' }}</span>
              <span v-if="draft.model === 'UNIQUE' && keyFields.length">按以上字段组合去重</span>
            </div>
            <div class="key-summary" role="group" aria-label="Hash 分桶字段">
              <strong class="required-mark">Hash 分桶字段（可多选）</strong>
              <label v-for="name in bucketNames" :key="name">
                <input type="checkbox" v-model="draft.bucket" :value="name" />{{ name }}<span v-if="name === suggestedBucket">（推荐）</span>
              </label>
              <span v-if="draft.model !== 'DUPLICATE'">可选部分或全部 Key 列</span>
            </div>
            <div v-if="draft.partition !== 'none'">
              <span role="alert" v-if="!partitionColumn">请添加并选择 DATE 类型的分区字段。</span>
              <span v-else-if="!draft.bucket.length && !suggestedBucket" class="partition-hint">建议添加取值分散的业务字段用于分桶{{ draft.model === 'DUPLICATE' ? '。' : '，并勾选为' + keyLabel + '。' }}</span>
              <span class="partition-hint" v-else-if="draft.bucket.length === 1 && draft.bucket[0] === partitionColumn.name.trim()">按日分区时，同一天的记录会落在同一个桶。建议选择取值分散的业务字段分桶。</span>

            </div>
          </template>
          <template v-if="draft.kind === '编辑表结构'">
            <p>{{ target }} · 修改、插入或删除字段后统一预览。已有字段改名请在字段结构页操作。</p>
            <datalist id="batchTypes">
              <option v-for="t in types">{{ t }}</option>
            </datalist>
            <div class="scroll">
              <table class="batch">
                <thead>
                  <tr>
                    <th>变更</th>
                    <th class="required-mark">字段</th>
                    <th class="required-mark">类型</th>
                    <th>允许空值</th>
                    <th>默认值</th>
                    <th>注释</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(f, i) in draft.fields" :class="changeKinds.get(f)">
                    <td>{{ $zh(changeKinds.get(f) || '—') }}</td>
                    <td>
                      <input v-if="!f.original" v-model="f.name" aria-label="新增字段名" /><span v-else>{{
                        f.name
                      }}</span>
                    </td>
                    <td>
                      <input
                        list="batchTypes"
                        @input="changeType(f, $event.target.value)"
                        v-model="f.type"
                        :disabled="f.deleted"
                        :aria-label="f.name + '类型'"
                      />
                      <select v-if="f.agg" v-model="f.agg" :disabled="f.deleted">
                        <option v-for="a in aggregations(f.type)">
                          {{ a }}
                        </option>
                      </select>
                    </td>
                    <td>
                      <input
                        type="checkbox"
                        v-model="f.nullable"
                        :disabled="f.deleted"
                        :aria-label="f.name + '允许空值'"
                      />
                    </td>
                    <td>
                      <input v-model="f.defaultValue" :disabled="f.deleted" :aria-label="f.name + '默认值'" />
                    </td>
                    <td><input v-model="f.comment" :disabled="f.deleted" :aria-label="f.name + '注释'" /></td>
                    <td>
                      <button class="link" @click="insertField(i, false)" :disabled="f.deleted">插入</button
                      ><button class="link" @click="insertField(i, true)" :disabled="f.deleted">复制</button>
                      <button class="link red" v-if="f.original && !f.deleted" @click="f.deleted = true">
                        删除
                      </button>
                      <button class="link" v-if="changeKinds.has(f)" @click="undo(f, i)">
                        {{ f.original ? '还原' : '移除' }}
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div class="bar">
              <button @click="insertField(draft.fields.length - 1, false)">＋ 新增字段</button
              ><span>共 {{ changes.length }} 项变更</span>
              <button class="primary right" :disabled="!changes.length" @click="run(check)">预览 SQL</button>
            </div>
          </template>
          <template v-if="draft.kind === '建表'">
            <h3 class="fields-title">字段定义 · {{ draft.fields.length }}</h3>
            <p v-if="partitionColumn">分区字段 {{ partitionColumn.name }} 已锁定为非空{{ $zh(keyLabel) }}。切换分区字段或选择无分区后可修改。</p>
            <p>勾选后自动排到前面，可拖动左侧手柄调整同组顺序。支持 CHAR(n)、DATETIME(0–6) 和单层 ARRAY&lt;类型&gt;。JSON、ARRAY、BITMAP、HLL 仅用于非 Key 列。</p>
            <datalist id="columnTypes">
              <option v-for="t in types">{{ t }}</option>
            </datalist>
            <div
              class="bar field" :class="{ aggregate: draft.model === 'AGGREGATE' }"
              v-for="(f, i) in draft.fields"
              :key="f.rowId"
              @dragover.prevent
              @drop.prevent="moveField(i)"
            >
              <span draggable="true" @dragstart="dragIndex = i" @dragend="dragIndex = null" title="拖动排序"
                >⠿ {{ i + 1 }}</span
              >
              <label class="nullable">{{ $zh(keyLabel) }}
                <input type="checkbox" :checked="f.isKey" :disabled="f === partitionColumn || (!f.isKey && valueOnly(f.type))"
                  :aria-label="keyLabel + ' ' + (f.name || i + 1)" @change="toggleKey(f, $event.target.checked)" />
              </label>
              <label><span class="required-mark">字段名</span><input aria-required="true" v-model="f.name" :disabled="draft.kind === '修改字段'" /></label
              ><label><span class="required-mark">类型</span><input aria-required="true" :disabled="f === partitionColumn" list="columnTypes" v-model="f.type" @input="changeType(f, $event.target.value)" /></label>
              <label>默认值<input v-model="f.defaultValue" /></label
              ><label><span class="required-mark">字段注释</span><input required maxlength="512" v-model="f.comment" /></label>
              <label v-if="draft.model === 'AGGREGATE' && !f.isKey"
                >聚合<select v-model="f.agg">
                  <option v-for="a in aggregations(f.type)">{{ a }}</option>
                </select></label
              >
              <span v-else-if="draft.model === 'AGGREGATE'" class="key-label">Key</span>
              <label class="nullable">允许空值<input type="checkbox" v-model="f.nullable" :disabled="f === partitionColumn" /></label>
              <div class="field-actions">
                <button class="link" @click="insertField(i, false)">插入</button>
                <button class="link" @click="insertField(i, true)">复制</button>
                <button class="link red" v-if="draft.fields.length > 1" :disabled="f === partitionColumn" @click="draft.fields.splice(i, 1)">移除</button>
              </div>
            </div>
            <button v-if="draft.kind === '建表'" @click="draft.fields.push(column())">＋ 添加字段</button>
          </template>
          <label v-if="draft.kind === '重命名字段'"><span class="required-mark">新字段名</span><input aria-required="true" v-model="draft.name" /></label>
          <div class="bar property-editor" v-if="draft.kind === '修改属性'">
            <select v-model="draft.property" @change="draft.value = ''">
              <option v-for="n in properties" :value="n">{{ $zh(propertyLabels[n]) }} · {{ n }}</option></select
            ><select v-if="draft.property === 'dynamic_partition.enable'" v-model="draft.value">
              <option value="true">启用</option>
              <option value="false">关闭</option>
            </select>
            <select v-else-if="draft.property === 'dynamic_partition.time_unit'" v-model="draft.value">
              <option v-for="unit in ['HOUR', 'DAY', 'WEEK', 'MONTH', 'YEAR']">{{ unit }}</option>
            </select>
            <label v-else><span class="required-mark">属性值</span><input aria-required="true" v-model="draft.value" placeholder="属性值" /></label>
          </div>
          <template v-if="draft.kind.includes('DDL')">
            <p>
              {{
                change.action === 'CREATE'
                  ? '填写字段定义、键、分桶和属性，可从可视化模板复制。'
                  : '支持单项 ADD / DROP / MODIFY / RENAME COLUMN、范围分区、SET 属性和 MODIFY COMMENT。'
              }}
            </p>
            <code>{{ change.action === 'CREATE' ? 'CREATE' : 'ALTER' }} TABLE {{ change.target }}</code>
            <label><span class="required-mark">DDL 内容</span><textarea aria-required="true"
              v-model="draft.raw"
              rows="7"
              :placeholder="
                change.action === 'CREATE'
                  ? '(dt DATE COMMENT \'日期\') DUPLICATE KEY(dt) COMMENT \'示例表\' DISTRIBUTED BY HASH(dt) BUCKETS 3 PROPERTIES (&quot;replication_num&quot;=&quot;1&quot;)'
                  : 'ADD COLUMN papers BIGINT NULL'
              "
            ></textarea></label>
          </template>
          <pre v-if="!['编辑表结构', '新建库'].includes(draft.kind)"
            >{{ change.target }} · {{ change.action }} {{ change.clause }}</pre
          >
          <button v-if="draft.kind === '建表'" @click="useSql">转为 DDL 编辑</button>
          <button v-if="draft.kind !== '编辑表结构'" class="primary" @click="run(check)">预览 SQL</button>
        </template>
        <template v-else>
          <div v-if="changes.length" class="scroll">
            <table>
              <thead>
                <tr>
                  <th>变更</th>
                  <th>原定义</th>
                  <th>新定义</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="c in changes" :class="c.kind">
                  <td>{{ $zh(c.kind) }}</td>
                  <td>{{ c.before || '—' }}</td>
                  <td>{{ c.after || '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <pre>{{ preview.sql }}</pre>
          <p v-if="draft.kind === '新建库'">确认在当前 Doris 实例创建数据库 {{ change.target }}？<br />建库备注 · {{ change.clause || '无' }}</p>
          <p v-else>目标 Job、数据集及直接引用指标 · {{ preview.dependencies.join('、') || '无' }}</p>
          <p v-if="preview.blocked" class="red">请先处理关联 Job 或数据集。</p>
          <label v-if="destructive" class="red"
            ><span class="required-mark">删除可能导致数据丢失，输入 {{ change.target }} 确认</span><input aria-required="true" v-model="confirmation"
          /></label>
          <div class="bar">
            <button @click="revise">返回编辑</button
            ><button
              class="primary"
              :disabled="preview.blocked || (destructive && confirmation !== change.target)"
              @click="run(execute)"
            >
              确认执行
            </button>
          </div>
        </template>
      </fieldset>
    </dialog>
  </section>
</template>
<style scoped>
.tm,
fieldset {
  min-width: 0;
}
fieldset {
  border: none;
  margin: 0;
}
.bar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin: 12px 0;
}
.database-picker { width: 220px; }
.bar > select,
.bar > input {
  width: auto;
  min-width: 190px;
}
.bar h2 {
  margin-right: auto;
}
.bar span,
p {
  color: #52647b;
  font-size: 13px;
}
.scroll {
  overflow: auto;
  max-height: 62vh;
  margin-top: 12px;
}
td,
th {
  white-space: nowrap;
}
td button {
  margin-right: 8px;
}
.chosen {
  color: #17365d;
  background: #eaf1fb;
  border-color: #95b3da;
}
.red {
  color: #b42318;
}
dialog {
  width: min(890px, 94vw);
  max-height: 90vh;
  padding: 16px;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  color: #1d2939;
}
dialog.databaseDialog { width: min(500px, 94vw); }
.databaseForm, .databaseForm label { display: grid; gap: 8px; }
.databaseForm { margin-bottom: 20px; }
.databaseForm span { font-size: 12px; color: #52647b; margin-bottom: 10px; }
dialog::backdrop {
  background: #15284166;
}
.field {
  background: #f5f7fa;
  padding: 12px;
  border-radius: 8px;
}
.tm dialog.creating {
  width: min(1040px, 95vw);
  max-width: 95vw;
}
.creating .bar:first-child { margin-top: 0; }
.settings, .creating .field {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  align-items: end;
  gap: 14px;
}
.key-summary { display:flex; flex-wrap:wrap; align-items:center; gap:8px 16px; font-size:13px; margin:12px 0; overflow-wrap:anywhere; }
.creating .key-summary label { display:flex; align-items:center; gap:6px; cursor:pointer; }
.key-summary input[type=checkbox] { width:16px; height:16px; min-height:0; margin:0; accent-color:#2455a4; }
.key-summary span { color:#52647b; }
.partition-hint { font-size:13px; color:#934310; }
.settings .half { grid-column: span 2; width: 100%; }
.creating label, .settings label, .table-filters label {
  display: grid;
  gap: 6px;
  min-width: 0;
  font-size: 13px;
  line-height: 18px;
}
.table-filters, .property-editor { align-items: end; }
.table-filters > span { line-height: 40px; }
.table-filters > label, .table-filters > .database-picker { width: min(220px, 100%); }
.table-filters > button, .database-picker :deep(.source-control), .settings label > input {
  height: 40px;
  min-height: 40px;
}
.database-picker { line-height: 18px; }
.database-picker :deep(.source-control) {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  display: block;
}
.settings > label > span, .creating .field label > span { color: inherit; font-size: inherit; }
.creating label input:not([type=checkbox]), .creating label select,
.settings .half :deep(.source-control) {
  width: 100%;
  min-width: 0;
  height: 40px;
  min-height: 40px;
}
.fields-title { border-top: 1px solid #e2e8f0; padding-top: 14px; margin: 18px 0 10px; font-size: 14px; }
.creating .field {
  grid-template-columns: 36px 48px 1.2fr 1.2fr 1fr 1.4fr 64px 120px;
  gap: 10px;
  margin: 8px 0;
}
.creating .field.aggregate { grid-template-columns: 36px 48px 1fr 1.2fr 1fr 1.1fr 160px 64px 120px; }
.field-actions, .field > span { display: flex; gap: 10px; align-items: center; height: 40px; }
.field > span[draggable] { cursor: grab; }
.field-actions button.link { padding: 0; min-width: 0; font-size: 13px; }
.creating .nullable { justify-items: center; }
.creating .nullable input[type=checkbox] {
  width: 16px; height: 16px; min-height: 0; margin: 12px 0; accent-color: #2455a4;
}
.creating fieldset > button.primary { float: right; }
@media (max-width: 960px) {
  .settings, .creating .field, .creating .field.aggregate { grid-template-columns: repeat(2, minmax(0,1fr)); }
  .field > span[draggable], .field-actions { grid-column: 1 / -1; height: auto; }
}
.settings input[type='number'] { width: 100%; }
input[type='number'] {
  width: 88px;
}
input[type='checkbox'] {
  width: auto;
}
textarea,
pre {
  width: 100%;
  font: 13px/1.65 monospace;
}
pre {
  padding: 14px;
  background: #f5f7fa;
  color: #17365d;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
dialog.wide {
  width: min(1200px, 97vw);
  max-width: 97vw;
}
.batch input:not([type='checkbox']) {
  min-width: 105px;
  max-width: 165px;
}
.新增 {
  background: #effbf3;
}
.删除 {
  background: #fef2f2;
}
.修改 {
  background: #fff8e8;
}
.新增 td:first-child,
.SUCCEEDED {
  color: #067647;
}
.删除 td:first-child,
.FAILED,
.CHECK_REQUIRED {
  color: #b42318;
}
.修改 td:first-child {
  color: #92400e;
}
.record {
  border-bottom: 1px solid #e2e8f0;
  padding: 8px 0;
}
.more {
  width: auto;
}
.tabs button {
  border: 0;
  border-radius: 0;
  border-bottom: 2px solid transparent;
}
.tabs button.chosen {
  border-bottom-color: #2455a4;
}
[draggable='true'] {
  cursor: grab;
}
.right { margin-left:auto }
.tm button.link { color:#2455a4; background:transparent; border:0; padding:4px; min-height:0 }
.tm button.link.red { color:#b42318 }
.tm :deep([role="alert"]) {
  color: #b42318;
  background: #fef3f2;
  border-left: 3px solid #d92d20;
  border-radius: 5px;
  padding: 9px 12px;
  overflow-wrap: anywhere;
}
.tm button.link:hover { text-decoration:underline }
</style>
