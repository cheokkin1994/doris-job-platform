<script setup>
import { computed, nextTick, ref } from 'vue'
import ResultTable from '../shared/ResultTable.vue'

const props = defineProps({
  modelValue: { type: String, default: '' }, databases: { type: Array, default: () => [] },
  tables: { type: Array, default: () => [] }, busy: Boolean, query: Object, error: String,
  metadataBusy: Boolean, metadataError: String,
})
const emit = defineEmits(['update:modelValue', 'run', 'cancel', 'reload'])
const search = ref(''), expanded = ref(new Set()), selectedName = ref(''), editor = ref(null)
/** 根据当前表名定位其字段元数据。 */
const selected = computed(() => props.tables.find(t => t.name === selectedName.value))
/** 对展示 SQL 中的标识符加反引号并转义已有反引号。 */
const quote = value => '`' + value.replaceAll('`', '``') + '`'
/** 分别引用库名和表名以生成完整 SQL 标识符。 */
const qualified = name => name.split('.').map(quote).join('.')
/** 按库组织可搜索的表与字段，用于左侧结构浏览。 */
const groups = computed(() => {
  const grouped = new Map(props.databases.map(database => [database, []]))
  for (const table of props.tables) {
    const database = table.name.slice(0, table.name.indexOf('.'))
    if (!grouped.has(database)) grouped.set(database, [])
    grouped.get(database).push(table)
  }
  const keyword = search.value.trim().toLowerCase()
  return Array.from(grouped, ([name, tables]) => ({ name, total: tables.length,
    tables: tables.filter(t => !keyword || name.toLowerCase().includes(keyword)
      || t.name.toLowerCase().includes(keyword) || t.columns.some(c => c.toLowerCase().includes(keyword)))
      .sort((a, b) => a.name.localeCompare(b.name)),
  })).filter(group => !keyword || group.name.toLowerCase().includes(keyword) || group.tables.length)
    .sort((a, b) => a.name.localeCompare(b.name))
})
/** 展开或收起所选数据库的表列表。 */
function toggle(name) { if (expanded.value.has(name)) expanded.value.delete(name); else expanded.value.add(name) }
/** 在 SQL 编辑器光标位置插入文本，并恢复编辑焦点。 */
async function insert(text) {
  const start = editor.value?.selectionStart ?? props.modelValue.length
  const end = editor.value?.selectionEnd ?? start
  emit('update:modelValue', props.modelValue.slice(0, start) + text + props.modelValue.slice(end))
  await nextTick()
  editor.value.focus(); editor.value.setSelectionRange(start + text.length, start + text.length)
}
/** 根据当前表生成带行数限制的示例查询。 */
function generateSelect() {
  emit('update:modelValue', `SELECT *\nFROM ${qualified(selected.value.name)}\nLIMIT 100;`)
  nextTick(() => editor.value.focus())
}
/** 把查询状态转换为结果区显示的中文文案。 */
const status = computed(() => ({ RUNNING: '查询中', SUCCEEDED: '成功', FAILED: '失败', CANCELLED: '已取消' })[props.query?.status] || '')
</script>

<template>
  <div class="sql-layout">
    <aside class="sql-catalog panel pad" aria-label="库表浏览器">
      <div class="section-head"><h2>库表</h2><button :disabled="metadataBusy" @click="emit('reload')">{{ metadataBusy ? '刷新中…' : '刷新库表' }}</button></div>
      <label>搜索库表<input v-model="search" type="search" placeholder="搜索库、表或字段"></label>
      <p class="muted">{{ databases.length }} 个库 · {{ tables.length }} 张表</p>
      <p v-if="metadataError" class="error" role="alert">{{ $zh(metadataError) }}</p>
      <p v-if="metadataBusy" class="muted" role="status">正在读取可访问的库表…</p>
      <div v-for="group in groups" :key="group.name" class="sql-database">
        <button class="sql-db-toggle" :aria-label="`展开数据库 ${group.name}`" :aria-expanded="Boolean(search.trim()) || expanded.has(group.name)" @click="toggle(group.name)">
          <span aria-hidden="true">{{ search.trim() || expanded.has(group.name) ? '▾' : '▸' }}</span><span class="sql-db-name">{{ group.name }}</span><span class="muted">{{ group.total }}</span>
        </button>
        <div v-if="search.trim() || expanded.has(group.name)" class="sql-table-list">
          <button v-for="table in group.tables" :key="table.name" class="sql-table" :class="{ selected: selectedName === table.name }" :aria-label="`查看表 ${table.name}`" :title="table.name" @click="selectedName = table.name">
            <span aria-hidden="true">▤</span><span>{{ table.name.slice(group.name.length + 1) }}</span>
          </button>
          <p v-if="!group.tables.length" class="muted">暂无可访问的表</p>
        </div>
      </div>
      <p v-if="!groups.length && !metadataBusy" class="empty">{{ search ? '没有匹配的库表或字段。' : '暂无可访问的库表。' }}</p>
    </aside>
    <div class="sql-main">
      <section class="panel pad">
        <div class="section-head"><h2>查询编辑器</h2><span class="muted">只读 SELECT / WITH</span></div>
        <label><span class="required-mark">查询 SQL</span><textarea aria-required="true" ref="editor" :value="modelValue" rows="10" spellcheck="false" @input="emit('update:modelValue', $event.target.value)" /></label>
        <div class="actions spaced"><button class="primary" :disabled="busy || !modelValue.trim()" @click="emit('run')">{{ busy ? '查询中…' : '执行查询' }}</button><button v-if="busy && query" @click="emit('cancel')">取消查询</button></div>
        <p v-if="error" class="error" role="alert">{{ $zh(error) }}</p><p v-if="status" class="muted" role="status">{{ $zh(status) }}</p>
        <ResultTable :result="query?.result" />
      </section>
      <section v-if="selected" class="panel pad sql-schema" aria-label="所选表字段">
        <div class="section-head"><div><h2>表字段</h2><p class="muted"><code>{{ selected.name }}</code> · {{ selected.columns.length }} 个字段</p></div><div class="actions"><button :disabled="busy" @click="insert(qualified(selected.name))">插入表名</button><button :disabled="busy" @click="generateSelect">生成 SELECT</button></div></div>
        <p class="muted">点击字段插入编辑器。生成 SELECT 会替换编辑器内容，执行前请核对。</p>
        <ul class="sql-columns"><li v-for="column in selected.columns" :key="column"><code>{{ column }}</code><button :disabled="busy" :aria-label="`插入字段 ${column}`" @click="insert(quote(column))">插入</button></li></ul>
      </section>
      <div v-else class="panel pad sql-schema-hint"><p class="muted">从左侧选择一张表，查看字段、插入表名或生成查询。</p></div>
    </div>
  </div>
</template>

<style scoped>
.sql-layout{display:grid;grid-template-columns:minmax(220px,270px) minmax(0,1fr);gap:18px;align-items:start}.sql-catalog{padding:16px;max-height:calc(100vh - 190px);overflow:auto;position:sticky;top:18px}.sql-catalog .section-head{gap:8px}.sql-catalog .section-head button{padding:7px 10px;font-size:12px}.sql-main{display:grid;grid-template-columns:minmax(0,1fr);gap:18px;min-width:0}.sql-main>section{min-width:0}.sql-database{margin-top:5px}.sql-db-toggle{display:flex;align-items:center;gap:8px;width:100%;border:0;background:transparent;padding:9px 6px;text-align:left;min-width:0}.sql-db-name{flex:1;overflow-wrap:anywhere}.sql-table-list{padding-left:14px}.sql-table{display:flex;align-items:start;gap:8px;border:0;background:transparent;width:100%;text-align:left;padding:8px;font-size:12px;white-space:normal;min-height:32px;color:#68718b}.sql-table span:last-child{overflow-wrap:anywhere}.sql-table.selected{background:#eaf1fb;color:var(--blue)}.sql-columns{list-style:none;padding:0;margin:0;display:grid;grid-template-columns:repeat(auto-fit,minmax(190px,1fr));gap:8px;max-height:280px;overflow:auto}.sql-columns li{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:8px 10px;background:#f7f8fc;border-radius:7px;min-width:0}.sql-columns button{padding:3px 8px;min-height:26px;font-size:11px}.sql-schema .section-head{flex-wrap:wrap}.sql-schema-hint p{margin:0}@media(max-width:900px){.sql-layout{grid-template-columns:minmax(180px,220px) minmax(0,1fr)}}@media(max-width:700px){.sql-layout{grid-template-columns:minmax(0,1fr)}.sql-catalog{position:static;max-height:310px}.sql-columns{grid-template-columns:minmax(0,1fr)}}
</style>
