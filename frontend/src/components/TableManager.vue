<script setup>
import { columnDefinition, editableColumn, fieldChanges, quote } from './tableColumns'
import TableSample from './TableSample.vue'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api } from '../api'
import { platformTime } from '../time'

const props = defineProps({ demo: Boolean, selecting: Boolean })
defineEmits(['job', 'back'])
const request = (path, body) => api('/table-admin' + path, body ? { method: 'POST', body } : {})
const db = ref(''),
  search = ref(''),
  catalog = ref({ databases: [], tables: [] })
const rows = computed(() =>
  catalog.value.tables.filter(
    (t) =>
      (!db.value || t.name.startsWith(db.value + '.')) &&
      (t.name + ' ' + t.comment).toLowerCase().includes(search.value.trim().toLowerCase())
  )
)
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
const historyDialog = ref(null),
  recent = ref([])
async function showHistory() {
  recent.value = await request('/history?target=')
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
  fields.splice(to, 0, fields.splice(dragIndex.value, 1)[0])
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
    if (historyDialog.value?.open) recent.value = await request('/history?target=')
    if (!active(last?.history)) return
    const name = target.value
    const history = await request(url('history', name))
    if (disposed || last !== detail.value) return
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
const displayKeys = ['PartitionName', 'Range', 'Buckets', 'DataSize', 'RowCount']
const labels = {
  PartitionName: '分区',
  Range: '范围',
  Buckets: '分桶数',
  DataSize: '数据量',
  RowCount: '行数',
}
const column = () => ({ name: '', type: 'BIGINT', nullable: true, comment: '', defaultValue: '', agg: 'SUM' })
const types = [
  'DATE',
  'DATETIME',
  'BIGINT',
  'INT',
  'VARCHAR(128)',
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
async function load() {
  catalog.value = await request('')
}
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
  if (name === '分区管理') extra.value = await request(url('partitions'))
  if (name === '变更记录') {
    const history = await request(url('history'))
    if (pending.value && !active(history)) detail.value = await request(url('detail'))
    else detail.value.history = history
  }
  tab.value = name
}
function edit(kind, field = {}) {
  error.value = notice.value = confirmation.value = ''
  preview.value = null
  draft.value = {
    kind,
    database: db.value || '',
    name: '',
    model: 'DUPLICATE',
    keys: 1,
    bucket: 'dt',
    buckets: 'AUTO',
    replicas: 1,
    partition: 'none',
    comment: '',
    raw: '',
    fields:
      kind === '编辑表结构'
        ? detail.value.columns.map(editableColumn)
        : kind === '建表'
        ? [
            { ...column(), name: 'dt', type: 'DATE', nullable: false },
            { ...column(), name: 'amount' },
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
  editor.value.showModal()
}
function definition(f, index) {
  const d = draft.value
  return columnDefinition(f, d.model === 'AGGREGATE' && index >= d.keys ? f.agg || 'SUM' : '')
}
const change = computed(() => {
  const d = draft.value
  if (!d) return null
  const creating = ['建表', '复制表', 'DDL 建表'].includes(d.kind)
  const data = {
    target: creating ? d.database + '.' + d.name.trim() : target.value,
    action: 'ALTER',
    snapshot: detail.value?.snapshot,
    clause: '',
  }
  switch (d.kind) {
    case '建表': {
      const keys = d.fields
        .slice(0, d.keys)
        .map((f) => quote(f.name))
        .join(', ')
      const partition =
        d.partition === 'daily'
          ? ' AUTO PARTITION BY RANGE (date_trunc(' + quote(d.fields[0].name) + ", 'day')) ()"
          : d.partition === 'range'
          ? ' PARTITION BY RANGE (' + quote(d.fields[0].name) + ') ()'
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
        quote(d.bucket) +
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
    case '新增分区':
      data.clause = 'ADD PARTITION ' + quote(d.name) + " VALUES [('" + d.start + "'), ('" + d.end + "'))"
      break
    case '删除分区':
      data.clause = 'DROP PARTITION ' + quote(d.previous)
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
  if (change.value.action === 'CREATE' || change.value.action === 'COPY') {
    if (!draft.value.database || !draft.value.name.trim()) throw Error('请选择数据库并填写表名')
  }
  if (draft.value.kind === '建表') {
    const d = draft.value
    if (!Number.isInteger(d.keys) || d.keys < 1 || d.keys > d.fields.length) throw Error('请核对 Key 列数')
    if (!d.fields.slice(0, d.keys).some((f) => f.name === d.bucket)) throw Error('请从 Key 列选择分桶字段')
    if (d.partition !== 'none' && d.fields[0].type.toUpperCase() !== 'DATE')
      throw Error('日期分区要求首列使用 DATE')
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
  if (data.action !== 'DROP') await open(data.target)
  if (data.action !== 'DROP' && (data.action === 'COLUMNS' || /COLUMN/i.test(data.clause))) {
    tab.value = '变更记录'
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
            <option>建表 DDL</option>
            <option>复制表</option>
            <option>重载结构</option>
            <option :disabled="pending">自定义 DDL</option>
            <option :disabled="pending">删除表</option>
          </select>
          <button :disabled="pending || busy" @click="edit('编辑表结构')">编辑表结构</button>
          <button class="primary" @click="$emit('job', target)">
            {{ selecting ? '填入当前 Job' : '以此表新建 Job' }}
          </button>
        </template>
        <template v-else
          ><button @click="run(showHistory)">变更记录</button
          ><button @click="edit('DDL 建表')">DDL 建表</button
          ><button class="primary" @click="edit('建表')">＋ 新建表</button></template
        >
      </div>
    </div>
    <p v-if="demo" class="panel pad">表管理需要连接 Doris，请使用本机 Doris 验收环境。</p>
    <template v-else>
      <p class="error" v-if="error && !draft" role="alert">{{ error }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <fieldset :disabled="busy" class="panel pad">
        <template v-if="!detail">
          <div class="bar">
            <select v-model="db" aria-label="数据库">
              <option value="">全部数据库</option>
              <option v-for="name in catalog.databases">{{ name }}</option>
            </select>
            <input type="search" v-model="search" placeholder="搜索表名、注释" /><button @click="run(load)">
              刷新</button
            ><span>共 {{ rows.length }} 张表</span>
          </div>
          <div class="scroll">
            <table>
              <thead>
                <tr>
                  <th>库名 / 表名</th>
                  <th>表注释</th>
                  <th>模型</th>
                  <th>分区数</th>
                  <th>估算行数</th>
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
                  <td>{{ models[row.model] || row.model || '—' }}</td>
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
          <p v-if="!rows.length">{{ busy ? '正在加载…' : '暂无匹配的表' }}</p>
        </template>
        <template v-else>
          <p v-if="currentTable">
            {{ models[currentTable.model] || currentTable.model }} · {{ currentTable.partitions }} 个分区 ·
            {{ size(currentTable.bytes) }} · {{ currentTable.jobs }} 个目标 Job
          </p>
          <div class="bar tabs">
            <button
              v-for="name in ['字段结构', '分区管理', '表属性', '数据预览', '变更记录']"
              :class="{ chosen: name === tab }"
              @click="run(() => selectTab(name))"
            >
              {{ name }}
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
                      {{ propertyLabels[r.key] || r.key }}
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
            <article v-for="r in detail.history" :key="r.change_id" class="record">
              <div class="bar">
                <strong :class="r.state">{{ statusText[r.state] }}</strong> {{ r.actor }} ·
                {{ platformTime(r.created_at) }}
                <span v-if="r.job_id">Doris Job {{ r.job_id }} {{ r.progress }}</span>
              </div>
              <pre>{{ r.ddl_sql }}</pre>
              <p class="red" v-if="r.detail">{{ r.detail }}</p>
            </article>
            <p v-if="!detail.history.length">暂无变更记录</p>
          </template>
          <template v-else>
            <div class="bar">
              <button v-if="tab === '分区管理'" :disabled="pending" @click="edit('新增分区')">新增分区</button
              ><button @click="run(() => selectTab(tab))">刷新{{ tab }}</button>
            </div>
            <div v-if="extra.length" class="scroll">
              <table>
                <thead>
                  <tr>
                    <th v-for="k in displayKeys">{{ labels[k] }}</th>
                    <th v-if="tab === '分区管理'">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in extra">
                    <td v-for="k in displayKeys">
                      {{ row[k] }}
                    </td>
                    <td v-if="tab === '分区管理'">
                      <button
                        v-if="row.PartitionKey"
                        :disabled="pending"
                        class="link red"
                        @click="edit('删除分区', { name: row.PartitionName })"
                      >
                        删除分区
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p v-else>暂无{{ tab }}</p>
          </template>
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
        <h2>最近 50 次变更</h2>
        <button @click="historyDialog.close()">关闭</button>
      </div>
      <p v-if="!recent.length">暂无变更</p>
      <article v-for="r in recent">
        <strong>{{ r.target_name }}</strong> · {{ r.actor }} · {{ platformTime(r.created_at) }} · {{ statusText[r.state] }}
        <pre>{{ r.ddl_sql }}</pre>
        <p v-if="r.detail">{{ r.detail }}</p>
      </article>
    </dialog>
    <dialog
      :class="{ wide: draft?.kind === '编辑表结构' }"
      ref="editor"
      @close="close"
      @cancel="busy && $event.preventDefault()"
    >
      <fieldset v-if="draft" :disabled="busy">
        <div class="bar">
          <h2>{{ draft.kind }}</h2>
          <button @click="editor.close()">取消</button>
        </div>
        <p v-if="error" role="alert" class="error">{{ error }}</p>
        <template v-if="!preview">
          <div class="bar" v-if="['建表', '复制表', 'DDL 建表'].includes(draft.kind)">
            <label
              >数据库<select v-model="draft.database">
                <option value="" disabled>请选择数据库</option>
                <option v-for="n in catalog.databases">{{ n }}</option>
              </select></label
            >
            <label>表名<input v-model="draft.name" /></label>
          </div>
          <template v-if="draft.kind === '建表'">
            <div class="bar">
              <label
                >表模型<select v-model="draft.model">
                  <option>DUPLICATE</option>
                  <option>UNIQUE</option>
                  <option>AGGREGATE</option>
                </select></label
              >
              <label
                >前 N 列为 Key<input type="number" min="1" :max="draft.fields.length" v-model="draft.keys"
              /></label>
              <label>表注释<input v-model="draft.comment" /></label>
            </div>
            <div class="bar">
              <label
                >Hash 分桶字段<select v-model="draft.bucket">
                  <option v-for="f in draft.fields.slice(0, draft.keys)">{{ f.name }}</option>
                </select></label
              >
              <label>分桶数<input v-model="draft.buckets" /></label
              ><label>副本数<input type="number" min="1" v-model="draft.replicas" /></label>
              <label
                >首列分区<select v-model="draft.partition">
                  <option value="none">无分区</option>
                  <option value="daily">按日自动分区</option>
                  <option value="range">手动日期范围</option>
                </select></label
              >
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
                    <th>字段</th>
                    <th>类型</th>
                    <th>允许空值</th>
                    <th>默认值</th>
                    <th>注释</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(f, i) in draft.fields" :class="changeKinds.get(f)">
                    <td>{{ changeKinds.get(f) || '—' }}</td>
                    <td>
                      <input v-if="!f.original" v-model="f.name" aria-label="新增字段名" /><span v-else>{{
                        f.name
                      }}</span>
                    </td>
                    <td>
                      <input
                        list="batchTypes"
                        v-model="f.type"
                        :disabled="f.deleted"
                        :aria-label="f.name + '类型'"
                      />
                      <select v-if="f.agg" v-model="f.agg" :disabled="f.deleted">
                        <option v-for="a in ['SUM', 'MIN', 'MAX', 'REPLACE', 'REPLACE_IF_NOT_NULL']">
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
            <datalist id="columnTypes">
              <option v-for="t in types">{{ t }}</option>
            </datalist>
            <div
              class="bar field"
              v-for="(f, i) in draft.fields"
              :key="i"
              @dragover.prevent
              @drop.prevent="moveField(i)"
            >
              <span draggable="true" @dragstart="dragIndex = i" @dragend="dragIndex = null" title="拖动排序"
                >⠿ {{ i + 1 }}</span
              >
              <button @click="insertField(i, false)">插入</button
              ><button @click="insertField(i, true)">复制</button>
              <label>字段名<input v-model="f.name" :disabled="draft.kind === '修改字段'" /></label
              ><label>类型<input list="columnTypes" v-model="f.type" /></label>
              <label>默认值<input v-model="f.defaultValue" /></label
              ><label>注释<input v-model="f.comment" /></label>
              <label v-if="draft.model === 'AGGREGATE' && i >= draft.keys"
                >聚合<select v-model="f.agg">
                  <option v-for="a in ['SUM', 'MIN', 'MAX', 'REPLACE']">{{ a }}</option>
                </select></label
              >
              <label><input type="checkbox" v-model="f.nullable" />允许空值</label>
              <button
                v-if="draft.kind === '建表' && draft.fields.length > 1"
                @click="draft.fields.splice(i, 1)"
              >
                移除
              </button>
            </div>
            <button v-if="draft.kind === '建表'" @click="draft.fields.push(column())">＋ 添加字段</button>
          </template>
          <label v-if="draft.kind === '重命名字段'">新字段名<input v-model="draft.name" /></label>
          <div class="bar" v-if="draft.kind === '新增分区'">
            <label>分区名<input v-model="draft.name" /></label
            ><label>起始日<input type="date" v-model="draft.start" /></label
            ><label>结束日（不含）<input type="date" v-model="draft.end" /></label>
          </div>
          <div class="bar" v-if="draft.kind === '修改属性'">
            <select v-model="draft.property" @change="draft.value = ''">
              <option v-for="n in properties" :value="n">{{ propertyLabels[n] }} · {{ n }}</option></select
            ><select v-if="draft.property === 'dynamic_partition.enable'" v-model="draft.value">
              <option value="true">启用</option>
              <option value="false">关闭</option>
            </select>
            <select v-else-if="draft.property === 'dynamic_partition.time_unit'" v-model="draft.value">
              <option v-for="unit in ['HOUR', 'DAY', 'WEEK', 'MONTH', 'YEAR']">{{ unit }}</option>
            </select>
            <input v-else v-model="draft.value" placeholder="属性值" />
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
            <textarea
              v-model="draft.raw"
              rows="7"
              :placeholder="
                change.action === 'CREATE'
                  ? '(dt DATE) DUPLICATE KEY(dt) DISTRIBUTED BY HASH(dt) BUCKETS 1 PROPERTIES (&quot;replication_num&quot;=&quot;1&quot;)'
                  : 'ADD COLUMN papers BIGINT NULL'
              "
            ></textarea>
          </template>
          <pre v-if="draft.kind !== '编辑表结构'"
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
                  <td>{{ c.kind }}</td>
                  <td>{{ c.before || '—' }}</td>
                  <td>{{ c.after || '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <pre>{{ preview.sql }}</pre>
          <p>目标 Job、数据集及直接引用指标 · {{ preview.dependencies.join('、') || '无' }}</p>
          <p v-if="preview.blocked" class="red">请先处理关联 Job 或数据集。</p>
          <label v-if="destructive" class="red"
            >删除可能导致数据丢失，输入 {{ change.target }} 确认<input v-model="confirmation"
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
dialog::backdrop {
  background: #15284166;
}
.field {
  background: #f5f7fa;
  padding: 12px;
  border-radius: 8px;
}
.field input:not([type='checkbox']) {
  width: 135px;
}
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
.tm button.link:hover { text-decoration:underline }
</style>
