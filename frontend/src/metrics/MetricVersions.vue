<script setup>
import { computed, ref, onMounted } from 'vue'
import PageControls from '../shared/PageControls.vue'
import { usePage } from '../usePage'
import { api, requestKey } from '../api'
import { partitionModes } from './dates'

const props = defineProps({
  row: Object,
  action: String,
  versions: Array,
  impact: Object,
  catalog: Array,
  domains: Array,
  sets: Array,
  tags: Array,
})
defineEmits(['submit', 'restore', 'close', 'trial'])
const note = ref(''),
  verified = ref(false),
  confirmed = ref(false)
const key = requestKey()
const history = props.action === 'versions'
const path = '/metrics/' + props.row.id
const error = ref('')
const selected = ref(props.versions[0]), baseline = ref(props.versions[1])
const live = ref(props.catalog)
const switching = ref(false)
const { items: summaries, page, total, load } = usePage(path + '/versions/page', () => ({}), error)
const { items: events, page: eventPage, total: eventTotal, load: loadEvents } = usePage(path + '/events/page', () => ({}), error)
onMounted(() => {
  if (history) { load(); loadEvents() }
})
const options = computed(() => {
  const rows = new Map(summaries.value.map(v => [v.version, v]))
  for (const data of [selected.value, baseline.value]) {
    if (!data) continue
    const version = data.snapshot.publishedVersion
    rows.set(version, { version, actor: data.actor })
  }
  return [...rows.values()].sort((a,b) => b.version - a.version)
})
async function switchVersion(event, compare) {
  const slot = compare ? baseline : selected
  const number = Number(event.target.value)
  event.target.value = slot.value?.snapshot.publishedVersion || 0
  switching.value = true
  error.value = ''
  try {
    const data = number ? await api(path + '/versions/' + number) : null
    if (!compare) {
      const ids = Object.keys(data.context?.upstream || {})
      live.value = ids.length ? await api('/metrics/catalog/dependencies', { method: 'POST', body: { ids, codes: [] } }) : []
    }
    slot.value = data
  } catch (e) {
    error.value = e.message
  } finally {
    switching.value = false
  }
}
const publishing = props.action === 'publish'
const disabling = props.action === 'disable'
const current = computed(() =>
  history ? selected.value.snapshot : props.impact?.candidate || props.row
)
const previous = computed(() =>
  history ? baseline.value?.snapshot : publishing && props.versions[0]?.snapshot
)
const blocked = computed(() => disabling && props.impact.affected.some((a) => !a.draft))
const context = computed(() => (history ? selected.value.context : null))
const upstreamRows = computed(() => {
  const direct = new Map(Object.entries(current.value.config.bindings || {}).map(([code,id]) => [id,code]))
  const snapshots = context.value?.upstream || {}
  const currentById = new Map(live.value.map(d => [d.id, d]))
  return [...new Set([...direct.keys(), ...Object.keys(snapshots)])].map(id => ({
    id,
    direct: direct.has(id),
    code: snapshots[id]?.code || direct.get(id),
    name: snapshots[id]?.name || currentById.get(id)?.name || '—',
    version: snapshots[id]?.version,
    live: currentById.get(id),
  }))
})
const impacts = computed(() => {
  const groups = new Map()
  for (const item of props.impact?.affected || []) {
    const id = item.code + '/' + item.draft
    if (!groups.has(id)) groups.set(id, { ...item, paths: [] })
    groups.get(id).paths.push(item.path.join(' → '))
  }
  return [...groups.values()]
})
function details(row, meta) {
  if (!row) return {}
  const c = row.config,
    p = c.partition,
    a = c.calculation,
    f = c.fixedFilter
  const name = (list, id) => list.find((v) => v.id === id)?.name || id
  const formula = a.expression || (a.mode === 'DIRECT' ? a.field : a.function + '(' + a.field + ')')
  const filter = f?.manual
    ? f.sql
    : f?.rules?.map((r) => [r.id, r.op, r.preset || r.value, r.end].filter((v) => v != null).join(' '))
        .join(' ' + f.join + ' ')
  return {
    指标名称: row.name,
    指标编码: row.code,
    主题域: meta?.domain ?? name(props.domains, row.domainId),
    业务定义: c.definition,
    主责部门: c.department,
    业务负责人: c.owner,
    技术负责人: c.techOwner,
    标签: meta?.tags.join('、') ?? row.tagIds.map((id) => name(props.tags, id)).join('、'),
    单位: c.unit,
    小数位数: c.digits,
    数据来源: row.datasetId
      ? (meta?.dataset?.config.name || name(props.sets, row.datasetId)) + ' · 修订 ' + row.datasetRevision
      : '引用已发布指标',
    计算方式: { DIRECT: '直接取值', STANDARD: '标准聚合', CUSTOM: '自定义聚合', DERIVED: '衍生公式' }[a.mode],
    计算公式: formula,
    分区读取: p ? [p.column, partitionModes[p.mode], p.start, p.end].filter(Boolean).join(' ') : '沿用各上游',
    固定过滤: filter || (p ? '无' : '沿用各上游'),
    维度: c.dimensions.join('、'),
    验算筛选: c.trialFields?.join('、') ?? '沿用数据集',
  }
}
const before = computed(() => details(previous.value, (history ? baseline.value : selected.value)?.context))
const after = computed(() => details(current.value, context.value))
const title = { publish: '发布确认', disable: '停用确认', versions: '版本记录', detail: '指标详情' }
</script>
<template>
  <div class="panel pad versions">
    <div class="bar">
      <h2>
        {{ $zh(title[action]) }} · {{ current.name }} <span class="pill">V{{ current.publishedVersion }}</span>
      </h2>
      <button @click="$emit('close')">{{ impact ? '取消' : '返回列表' }}</button>
    </div>
    <p v-if="error" class="error">{{ $zh(error) }}</p>
    <PageControls v-if="total > 20" :page="page" :total="total" @change="load" />
    <div v-if="history" class="tools">
      <label
        >查看版本<select :disabled="switching" :value="selected.snapshot.publishedVersion" @change="switchVersion($event, false)">
          <option v-for="v in options" :key="v.version" :value="v.version">
            V{{ v.version }} · {{ v.actor }}
          </option>
        </select></label
      >
      <label
        >比较版本<select :disabled="switching" :value="baseline?.snapshot.publishedVersion || 0" @change="switchVersion($event, true)">
          <option :value="0">不比较</option>
          <option v-for="v in options" :key="v.version" :value="v.version">V{{ v.version }}</option>
        </select></label
      >
      <button @click="$emit('restore', current)">恢复为草稿</button>
    </div>
    <p v-if="history">
      {{ new Date(selected.at).toLocaleString('zh-CN') }} · {{ selected.actor }} ·
      {{ selected.note }}
    </p>
    <p v-if="context?.dataset">发布时来源表　{{ context.dataset.config.source }}</p>
    <p v-if="action === 'detail' && current.datasetId">
      来源表　{{ sets.find((s) => s.id === current.datasetId)?.source }}
    </p>
    <div v-if="!disabling" class="scroll">
      <table>
        <thead>
          <tr>
            <th>配置项</th>
            <th v-if="previous">V{{ previous.publishedVersion }}</th>
            <th>{{ publishing ? '待发布' : 'V' + current.publishedVersion }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(value, label) in after" :class="{ changed: previous && before[label] !== value }">
            <th>{{ $zh(label) }}</th>
            <td v-if="previous">{{ before[label] || (before[label] === 0 ? 0 : '—') }}</td>
            <td>{{ value || (value === 0 ? 0 : '—') }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <template v-if="!disabling && upstreamRows.length">
      <h3>上游指标</h3>
      <div class="scroll">
        <table class="upstream" aria-label="上游指标">
          <thead><tr>
            <th scope="col">指标名称</th>
            <th scope="col">指标编码</th>
            <th scope="col">引用关系</th>
            <th v-if="history" scope="col">发布时版本</th>
            <th scope="col">当前生效版本</th>
          </tr></thead>
          <tbody>
            <tr v-for="item in upstreamRows" :key="item.id">
              <td>{{ item.name }}<small v-if="item.live && item.name !== item.live.name">现名 · {{ item.live.name }}</small></td>
              <td>{{ item.code }}<small v-if="item.live && item.code !== item.live.code">现编码 · {{ item.live.code }}</small></td>
              <td>{{ item.direct ? '直接' : '间接' }}</td>
              <td v-if="history">{{ item.version ? 'V' + item.version : '—' }}</td>
              <td>
                <span v-if="!item.live" class="hint">未生效</span>
                <span v-else :class="{pill: item.version && item.version !== item.live.publishedVersion}">
                  V{{ item.live.publishedVersion }}{{ item.version && item.version !== item.live.publishedVersion ? ' · 已更新' : '' }}
                </span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
    <details v-if="context?.impact.length">
      <summary>发布时影响范围</summary>
      <p v-for="item in context.impact">
        {{ item.path.join(' → ') }} · {{ item.draft ? '草稿' : 'V' + item.version }}
      </p>
    </details>
    <p v-if="disabling" class="impact">{{ current.code }} · 停用后从目录移除，保留历史版本。</p>
    <template v-if="impact">
      <h3>影响范围 · {{ impacts.length }} 项</h3>
      <p v-if="!impacts.length">未发现下游指标</p>
      <div v-for="item in impacts" class="impact">
        <strong>{{ item.name }} · {{ item.draft ? '草稿' : 'V' + item.version }} · {{ item.owner }}</strong>
        <div v-for="path in item.paths">{{ path }}</div>
      </div>
      <p class="hint">
        仅统计平台已登记的引用，不含外部 BI 报表。{{
          publishing ? '发布后下游自动使用新口径。' : '草稿引用不阻止停用。'
        }}
      </p>
      <p v-if="blocked" class="alert error">仍有已发布的下游引用，请先调整或停用下游指标。</p>
      <template v-else>
        <label v-if="publishing"><span class="required-mark">发布说明</span><textarea aria-required="true" maxlength="500" v-model.trim="note" rows="2" /></label>
        <label class="confirm" v-if="publishing"
          ><input type="checkbox" v-model="verified" />我已完成验算并核对结果</label
        >
        <label class="confirm"
          ><input type="checkbox" v-model="confirmed" />我已确认本次{{
            publishing ? '发布' : '停用'
          }}的影响范围</label
        >
        <button
          class="primary approve"
          :disabled="!confirmed || (publishing && (!verified || !note))"
          @click="
            $emit('submit', {
              revision: row.revision,
              hash: impact.hash,
              confirmed,
              verified,
              note,
              requestKey: key,
            })
          "
        >
          {{ publishing ? '确认发布' : '确认停用' }}
        </button>
      </template>
    </template>
    <template v-if="history">
      <h3>操作记录</h3>
      <PageControls v-if="eventTotal > 20" :page="eventPage" :total="eventTotal" @change="loadEvents" />
      <p v-for="e in events">
        {{ new Date(e.at).toLocaleString('zh-CN') }}　{{ e.actor }}　{{ e.action }} V{{ e.version }}
      </p>
    </template>
    <button class="primary" v-if="action === 'detail'" @click="$emit('trial', row)">验算</button>
  </div>
</template>
<style scoped>
.versions {
  display: grid;
  gap: 16px;
  grid-template-columns: minmax(0, 1fr);
}
.versions td {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  width: 42%;
}
.versions .upstream td { width: auto; min-width: 92px; }
.upstream { min-width: 590px; }
.upstream small { display: block; color: #526784; margin-top: 4px; }
.versions tbody th {
  width: 150px;
  white-space: nowrap;
}
.versions .changed > * {
  background: #fff7df;
  color: #45370e;
}
.versions .confirm {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 8px;
}
.versions button {
  justify-self: start;
}
.versions .approve { justify-self: end; }
.impact {
  padding: 12px;
  border-left: 3px solid #2455a4;
  background: #f5f7fa;
  line-height: 1.8;
}
</style>
