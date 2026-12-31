<script setup>
import { usePage } from '../usePage'
import PageControls from '../shared/PageControls.vue'
import { computed, nextTick, onMounted, ref } from 'vue'
import { api } from '../api'
import DatasetDelete from './DatasetDelete.vue'
import SourcePicker from './SourcePicker.vue'
import SelectionActions from './SelectionActions.vue'

defineProps({ demo: Boolean })
const uses = { calc: '可计算', group: '可分组', filter: '可筛选' }
const emptyPartition = () => ({ column: null, mode: 'ALL', start: null, end: null })
const sources = ref([]),
  draft = ref(null),
  original = ref(null),
  columns = ref([])
const busy = ref(false),
  error = ref(''),
  notice = ref(''),
  search = ref(''),
  fieldSearch = ref('')
const verified = ref(null),
  previewSearch = ref(''),
  previewFields = ref([]),
  preview = ref(null),
  review = ref(null)
const dialog = ref(null),
  details = ref([]),
  detailTitle = ref('')
const { items: filtered, page, total, loading, load } = usePage('/datasets/page', () => ({ search: search.value }), error)
const dates = computed(() => columns.value.filter((c) => c.date))
const bound = ref(null)
const visibleFields = computed(() =>
  draft.value.fields.filter((f) =>
    (f.name + ' ' + f.label).toLowerCase().includes(fieldSearch.value.toLowerCase())
  )
)
const previewOptions = computed(() => {
  const term = previewSearch.value.trim().toLowerCase()
  return draft.value.fields.filter(f => (f.name + ' ' + f.label).toLowerCase().includes(term))
})
const previewLimit = 50
function selectPreview() {
  previewFields.value = [...new Set([...previewFields.value, ...previewOptions.value.map(f => f.name)])]
    .slice(0, previewLimit)
  preview.value = null
}
function clearPreview() {
  previewFields.value = []
  preview.value = null
}
const columnInfo = computed(() => new Map(columns.value.map((c) => [c.name, c])))
const at = (value) => new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
const focusError = ref(null)

async function act(fn) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    await fn()
  } catch (e) {
    error.value = e.message
    await nextTick()
    focusError.value?.scrollIntoView({ block: 'nearest' })
  } finally {
    busy.value = false
  }
}
const deletion = ref(null)
const blockers = row => api('/datasets/' + row.id + '/blockers')
async function removeDataset(row) {
  await api('/datasets/' + row.id + '?revision=' + row.revision, { method: 'DELETE' })
  await load()
  error.value = ''
  notice.value = '已删除数据集 · ' + row.name
}
onMounted(() => act(load))
function clearChecks() {
  preview.value = verified.value = review.value = null
  error.value = notice.value = ''
}
function back() {
  draft.value = null
  original.value = null
  clearChecks()
}
function changeSource() {
  clearChecks()
  draft.value.fields = []
  draft.value.partition = emptyPartition()
  draft.value.hash = ''
  columns.value = []
  previewSearch.value = ''
  previewFields.value = []
  fieldSearch.value = ''
  bound.value = null
  act(async () => {
    const source = draft.value.source
    const result = await api('/datasets/page?' + new URLSearchParams({ page: 1, source }))
    if (draft.value?.source !== source) return
    bound.value = result.items.find(d => d.id !== original.value?.id) || null
    if (!bound.value) await inspect('sync')
  })
}
async function open(row, sync = false) {
  const [items, saved] = await Promise.all([
    api('/datasets/sources'),
    row ? api('/datasets/' + row.id) : null,
  ])
  sources.value = items
  bound.value = null
  original.value = saved
  draft.value = saved
    ? structuredClone(saved.config)
    : {
        name: '',
        code: '',
        owner: '',
        grain: '',
        frequency: '每日',
        description: '',
        source: '',
        partition: emptyPartition(),
        fields: [],
      }
  if (saved) draft.value.partition = { ...emptyPartition(), column: saved.config.partition.column }
  columns.value = saved?.columns || []
  previewSearch.value = ''
  previewFields.value = []
  fieldSearch.value = ''
  clearChecks()
  if (sync) await inspect('sync')
}
async function info(row, kind) {
  const data = await api('/datasets/' + row.id + '/' + kind)
  detailTitle.value = row.name + ' · ' + (kind === 'history' ? '变更记录' : '引用指标')
  details.value = data
  dialog.value.showModal()
}
function request() {
  const d = draft.value
  if (!d.source) throw Error('请选择关联表')
  if (bound.value) throw Error('该来源已绑定 ' + bound.value.name)
  return {
    source: d.source,
    partition: d.partition,
    previewFields: previewFields.value,
  }
}
function apply() {
  const d = draft.value
  const next = review.value.inspection
  const old = new Map(d.fields.map((f) => [f.name, f]))
  const initial = !d.hash
  columns.value = next.columns
  d.fields = next.columns.map(
    (c) =>
      old.get(c.name) || {
        name: c.name,
        label: c.comment?.trim().slice(0, 256) || c.name,
        calc: false,
        group: false,
        filter: false,
      }
  )
  d.hash = next.hash
  previewFields.value = previewFields.value.filter((id) => d.fields.some((f) => f.name === id))
  fieldSearch.value = ''
  review.value = null
  preview.value = null
  if (initial) {
    const dt = dates.value.find((c) => c.name.toLowerCase() === 'dt')
    if (dt) d.partition = { ...emptyPartition(), column: dt.name }
    verified.value = null
  }
  if (d.partition.column && !dates.value.some(c => c.name === d.partition.column)) {
    d.partition = emptyPartition()
    notice.value = '原分区字段已移除或类型已变，请重新选择分区字段或确认无分区。'
  } else {
    notice.value = '已载入字段。请核对分区和字段用途，保存后生效。'
  }
}
async function inspect(action) {
  const d = draft.value
  clearChecks()
  const req = action === 'sync' ? { source: d.source, partition: emptyPartition() } : request()
  if (!req.source || bound.value) throw Error('请选择未绑定的来源表')
  const diff = action === 'sync' && original.value
  const path = diff
    ? '/datasets/' + original.value.id + '/diff'
    : '/datasets/' + (action === 'preview' ? 'preview' : 'inspect')
  const data = await api(path, { method: 'POST', body: req })
  const now = diff ? data.inspection : data
  verified.value = action === 'sync' ? null : now
  if (action === 'sync') {
    review.value = diff ? data : { inspection: now, changes: [], affected: [] }
    if (!diff || !data.changes.length) apply()
    return
  }
  if (now.hash !== d.hash) {
    if (!d.hash && !original.value) {
      review.value = { inspection: now }
      apply()
      return
    }
    throw Error('来源结构有变更，请先同步表结构')
  }
  if (action === 'preview') preview.value = now
  notice.value = '来源验证通过，表结构一致。'
}
const requiredFields = [
  ['name', '数据集名称', 128],
  ['code', '编码', 64],
  ['grain', '数据粒度', 256],
  ['owner', '技术负责人', 128],
]
async function save() {
  const d = draft.value
  const missing = requiredFields.filter(([key]) => !d[key]?.trim()).map(([, label]) => label)
  if (missing.length) throw Error('请填写' + missing.join('、'))
  const blank = d.fields.find(f => !f.label.trim())
  if (blank) {
    fieldSearch.value = ''
    throw Error('请填写字段 ' + blank.name + ' 的显示名称')
  }
  const req = request()
  if (!d.hash) throw Error('请先同步表结构')
  const existing = original.value?.id
  const saved = await api('/datasets' + (existing ? '/' + existing : ''), {
    method: existing ? 'PUT' : 'POST',
    body: { ...d, partition: req.partition },
  })
  back()
  search.value = ''
  notice.value = saved.config.name + ' 已保存 · 修订 ' + saved.config.revision
  await load(1)
}
</script>
<template>
  <section class="mc datasets">
    <div class="hero">
      <div>
        <h1>
          {{ draft ? (original ? '配置数据集' : '登记数据集') : '数据集管理' }}
          <small v-if="demo">H2 接口验收</small>
        </h1>
        <p>
          {{ draft ? '核对来源表、分区和可用字段。' : '管理指标使用的来源表与视图，每个来源只能登记一次。' }}
        </p>
      </div>
      <div v-if="!draft" class="actions">
        <button :disabled="busy" @click="act(load)">刷新</button
        ><button class="primary" :disabled="busy" @click="act(() => open())">＋ 登记数据集</button>
      </div>
      <button v-else :disabled="busy" @click="back">‹ 返回数据集管理</button>
    </div>
    <div ref="focusError">
      <p v-if="error" class="alert error" role="alert">{{ $zh(error) }}</p>
      <p v-if="notice" class="alert" role="status">{{ $zh(notice) }}</p>
    </div>
    <div v-if="!draft" class="panel gridcard">
      <div class="tools">
        <input type="search" placeholder="搜索名称、编码、来源或负责人" v-model="search" /><span class="hint"
          >共 {{ total }} 个数据集</span
        >
      </div>
      <div class="scroll">
        <table>
          <thead>
            <tr>
              <th>数据集 / 编码</th>
              <th>关联表</th>
              <th>字段数</th>
              <th>分区字段</th>
              <th>最近保存验证</th>
              <th>字段引用</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="d in filtered" :key="d.id">
              <td>
                <b>{{ d.name }}</b
                ><code>{{ d.code }}</code>
              </td>
              <td>{{ d.source }}</td>
              <td>{{ d.fields }}</td>
              <td>{{ d.partitionColumn || '无分区' }}</td>
              <td>{{ at(d.verifiedAt) }}</td>
              <td>
                <button class="link" @click="act(() => info(d, 'references'))">
                  {{ d.references }} 个指标
                </button>
              </td>
              <td>
                <div class="actions">
                  <button class="link" @click="act(() => open(d))">配置</button
                  ><button class="link" @click="act(() => open(d, true))">同步</button
                  ><button class="link" @click="act(() => info(d, 'history'))">记录</button>
                  <button class="link" :disabled="busy" @click="deletion.open(d)">删除</button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <PageControls v-if="total > 20" :page="page" :total="total" :busy="loading || busy" @change="load" />
      <p class="empty" v-if="busy">正在读取…</p>
      <p class="empty" v-else-if="!filtered.length && !error">
        {{ search ? '没有匹配的数据集' : '暂无数据集，请先登记来源表' }}
      </p>
    </div>
    <form v-else novalidate @submit.prevent="act(save)">
      <fieldset :disabled="busy">
        <div class="panel pad fields">
          <label
            v-for="[id, label, max] in requiredFields"
            :key="id"
            ><span class="required-mark">{{ $zh(label) }}</span>
            <input
              v-model.trim="draft[id]"
              :aria-label="label"
              :maxlength="max"
              required
          /></label>
          <label>更新频率<input maxlength="64" v-model.trim="draft.frequency" /></label>
          <label>描述<input maxlength="1000" v-model.trim="draft.description" /></label>
        </div>
        <div class="panel pad spaced">
          <div class="bar">
            <h2>来源与分区</h2>
            <div class="actions">
              <button type="button" @click="act(() => inspect('verify'))">验证来源</button>
              <button type="button" @click="act(() => inspect('sync'))">同步表结构</button>
            </div>
          </div>
          <div class="fields spaced">
            <SourcePicker v-model="draft.source" :sources="sources" @change="changeSource" />
            <label
              >分区字段<select class="source-control" aria-label="分区字段" v-model="draft.partition.column" :disabled="!dates.length" @change="clearChecks">
                <option :value="null">无分区</option>
                <option v-for="c in dates" :value="c.name">{{ c.name }}</option>
              </select></label
            >
          </div>
          <p v-if="bound" class="error">
            已绑定 {{ bound.name }}（{{ bound.code }}）
            <button type="button" class="link" @click="act(() => open(bound))">查看已有配置</button>
          </p>
          <p v-else-if="!draft.hash" class="hint">
            选表后自动检查字段。更换来源会重置字段配置，保存后才释放原绑定。
          </p>
          <p v-else class="hint">
            {{ dates.length ? '仅列出 DATE 和 DATEV2 字段，请确认是否用作分区。' : '未发现可用的日期字段。' }}
            预览不按分区筛选，读取范围在指标中设置。
          </p>
          <p v-if="verified" class="hint">来源可读 · {{ verified.columns.length }} 个字段{{ verified.hasData ? '' : ' · 暂无数据' }}</p>
        </div>
        <div v-if="review" class="panel pad spaced">
          <h2>表结构变更确认</h2>
          <div class="scroll">
            <table>
              <thead>
                <tr>
                  <th>变更</th>
                  <th>字段</th>
                  <th>原值</th>
                  <th>来源值</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="c in review.changes">
                  <td>{{ $zh(c.kind) }}</td>
                  <td>{{ c.column }}</td>
                  <td>{{ c.before ?? '—' }}</td>
                  <td>{{ c.after ?? '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-for="u in review.affected">
            {{ u.name }} · {{ u.version }} · {{ u.column }} · {{ u.live ? '需先停用' : '草稿需修正' }}
          </p>
          <div class="actions spaced">
            <button type="button" @click="review = null">取消</button
            ><button
              type="button"
              class="primary"
              @click="apply"
              :disabled="review.affected.some((u) => u.live)"
            >
              确认同步
            </button>
          </div>
        </div>
        <div v-if="draft.fields.length" class="panel gridcard spaced">
          <div class="tools">
            <h2>字段配置</h2>
            <input type="search" v-model="fieldSearch" placeholder="搜索字段或显示名称" /><span class="hint"
              >全选作用于当前显示的字段。</span
            >
          </div>
          <div class="scroll">
            <table>
              <thead>
                <tr>
                  <th>字段名 / 来源注释</th>
                  <th>类型</th>
                  <th class="required-mark">显示名称</th>
                  <th v-for="(label, key) in uses">
                    {{ label
                    }}<SelectionActions
                      :label="label"
                      :count="visibleFields.filter((f) => f[key]).length"
                      :total="visibleFields.length"
                      @select="visibleFields.forEach((f) => (f[key] = $event))"
                    />
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="f in visibleFields" :key="f.name">
                  <td>
                    {{ f.name }}<code>{{ columnInfo.get(f.name)?.comment }}</code>
                  </td>
                  <td>{{ columnInfo.get(f.name)?.type }}</td>
                  <td>
                    <input
                      required
                      :maxlength="256"
                      v-model.trim="f.label"
                      :aria-label="f.name + '显示名称'"
                    />
                  </td>
                  <td v-for="(label, key) in uses">
                    <input type="checkbox" v-model="f[key]" :aria-label="f.name + label" />
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <section v-if="draft.fields.length" class="panel gridcard spaced" aria-label="数据预览">
          <div class="tools">
            <h2>数据预览</h2>
            <span class="hint">最多 50 列、20 行，选项不随数据集保存。</span>
            <button type="button" class="source-control preview-trigger" popovertarget="preview-columns"
              aria-label="选择预览字段">{{ previewFields.length ? '已选 ' + previewFields.length + ' 个字段' : '选择预览字段' }}</button>
            <button class="primary" type="button" @click="act(() => inspect('preview'))"
              :disabled="!previewFields.length">查看数据</button>
          </div>
          <div id="preview-columns" popover="auto" @beforetoggle="previewSearch = ''">
            <div class="tools preview-tools">
              <input type="search" autofocus v-model="previewSearch" aria-label="搜索预览字段" placeholder="搜索预览字段或显示名称" @keydown.enter.prevent />
              <button type="button" class="link" :disabled="!previewOptions.length || previewFields.length >= previewLimit"
                @click="selectPreview">{{ previewOptions.filter(f => !previewFields.includes(f.name)).length + previewFields.length > previewLimit ? '选至 50 列' : '全选当前字段' }}</button>
              <button type="button" class="link" :disabled="!previewFields.length" @click="clearPreview">清空选择</button>
            </div>
            <div class="preview-options">
              <label v-for="f in previewOptions" :key="f.name">
                <input type="checkbox" v-model="previewFields" :value="f.name" :aria-label="f.name + '预览'"
                  :disabled="previewFields.length >= previewLimit && !previewFields.includes(f.name)"
                  @change="preview = null" />
                <span>{{ f.name }} <small v-if="f.label && f.label !== f.name">{{ f.label }}</small></span>
              </label>
              <span v-if="!previewOptions.length" class="hint">没有匹配的字段</span>
            </div>
            <div class="tools">
              <span>已选 {{ previewFields.length }} / {{ previewLimit }} 列</span>
              <button type="button" class="primary" popovertarget="preview-columns" popovertargetaction="hide">完成</button>
            </div>
          </div>
          <div class="scroll" v-if="preview">
            <table>
              <thead>
                <tr>
                  <th v-for="name in preview.selected">{{ name }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in preview.rows">
                  <td v-for="v in r">{{ v ?? 'NULL' }}</td>
                </tr>
              </tbody>
            </table>
            <p class="empty" v-if="!preview.rows.length">当前范围无数据</p>
          </div>
        </section>
        <div class="foot spaced">
          <span class="hint">{{ busy ? '正在处理…' : '保存时重新校验来源与字段结构' }}</span>
          <button class="primary" :disabled="!!bound || !!review || !draft.hash">保存数据集</button>
        </div>
      </fieldset>
    </form>
    <dialog ref="dialog" class="pad">
      <div class="bar">
        <h2>{{ $zh(detailTitle) }}</h2>
        <button @click="dialog.close()">关闭</button>
      </div>
      <p v-if="!details.length" class="empty">暂无记录</p>
      <div v-for="r in details" class="source">
        <template v-if="r.revision"
          ><strong>修订 {{ r.revision }}</strong
          >{{ r.actor }} · {{ at(r.at)
          }}<span>{{
            JSON.parse(r.diff)
              .map((c) => c.column + ' ' + c.kind)
              .join('、') || '更新配置'
          }}</span></template
        >
        <template v-else
          >{{ r.name }} · {{ r.code }} · {{ r.version }} · {{ r.live ? '已发布' : '草稿' }} · {{ r.column }} ·
          {{ $zh(r.kind) }}</template
        >
      </div>
    </dialog>
    <DatasetDelete ref="deletion" :check="blockers" :remove="removeDataset" />
  </section>
</template>
<style scoped>
fieldset {
  border: none;
  margin: 0;
  padding: 0;
  min-width: 0;
}
label b {
  color: #b42318;
}
dialog {
  width: min(740px, 92vw);
}
.spaced {
  margin-top: 18px;
}
.preview-trigger { anchor-name: --preview-trigger; min-width: 166px; text-align: left; }
#preview-columns {
  width: min(400px, 94vw);
  max-height: 85vh;
  overflow: auto;
  padding: 0;
  border: 1px solid #d4dce8;
  border-radius: 10px;
  color: #1d2939;
  box-shadow: 0 8px 28px #17365d24;
}
@supports (position-area: bottom) {
  #preview-columns {
    position-anchor: --preview-trigger;
    position-area: bottom span-left;
    position-try-fallbacks: flip-block, flip-inline, flip-block flip-inline;
    inset: auto;
    margin: 6px 0;
    justify-self: end;
  }
}
#preview-columns .tools { padding: 12px 16px; }
#preview-columns input[type=search] { width: 100%; max-width: none; }
#preview-columns .tools:last-child { border-top: 1px solid #e2e8f0; font-size: 13px; }
.preview-options {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(210px, 100%), 1fr));
  gap: 12px 16px;
  max-height: min(240px, 35vh);
  overflow: auto;
  padding: 4px 18px 18px;
}
.preview-options label {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  overflow-wrap: anywhere;
}
.preview-options small { color: #667085; }
.preview-options input { flex: none; width: 16px; height: 16px; min-height: 0; }
</style>
