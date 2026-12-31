<script setup>
import { computed, ref, watch, onMounted } from 'vue'
import { api } from '../api'
import { usePage } from '../usePage'
import PageControls from '../shared/PageControls.vue'
const props = defineProps({ id: String })
const formula = defineModel()
const dimensions = defineModel('dimensions')
const catalog = ref([])
const error = ref('')
watch(formula, (text, _, cleanup) => {
  const codes = [...new Set(Array.from((text || '').matchAll(/\$\{(\w+)\}/g), m => m[1].toUpperCase()))]
  catalog.value = []
  if (!codes.length) return
  let valid = true
  const timer = setTimeout(async () => {
    try {
      const result = await api('/metrics/catalog/dependencies', { method: 'POST', body: { codes, ids: [] } })
      if (valid) catalog.value = result
    } catch (e) {
      if (valid) error.value = e.message
    }
  }, 250)
  cleanup(() => { valid = false; clearTimeout(timer) })
}, { immediate: true })
const common = computed(() => {
  const datasets = new Set(),
    seen = new Set()
  let fields
  function visit(d) {
    if (!d || seen.has(d.id)) return
    seen.add(d.id)
    if (d.datasetId) datasets.add(d.datasetId)
    fields = fields ? fields.filter((f) => d.config.dimensions.includes(f)) : d.config.dimensions
    for (const id of Object.values(d.config.bindings || {})) visit(catalog.value.find((n) => n.id === id))
  }
  for (const [, code] of formula.value.matchAll(/\$\{(\w+)\}/g))
    visit(catalog.value.find((n) => n.code === code.toUpperCase()))
  return datasets.size === 1 ? fields : []
})
const search = ref('')
const { items, page, total, load } = usePage('/metrics/page', () => ({ live: true, search: search.value }), error)
onMounted(() => load())
const options = computed(() => items.value.filter(row => row.id !== props.id))
const editor = ref()
function insert(code) {
  const el = editor.value
  const token = '${' + code + '}'
  el.setRangeText(token, el.selectionStart, el.selectionEnd, 'end')
  formula.value = el.value
  el.focus()
}
</script>
<template>
  <div class="panel pad">
    <h2>衍生公式</h2>
    <p>选择已发布指标插入公式。引用自动跟随上游最新发布版，跨数据集仅验算总值。</p>
    <input type="search" v-model="search" placeholder="搜索已发布指标名称或编码" />
    <p v-if="error" class="error">{{ $zh(error) }}</p>
    <PageControls v-if="total > 20" :page="page" :total="total" @change="load" />
    <div class="refs">
      <button v-for="item in options" @click="insert(item.code)">
        {{ item.name }} · {{ item.code }} · V{{ item.publishedVersion }}
      </button>
      <p v-if="!options.length" class="hint">没有匹配的已发布指标</p>
    </div>
    <label
      ><span class="required-mark">计算公式</span><textarea aria-required="true"
        ref="editor"
        v-model="formula"
        rows="3"
        maxlength="2000"
        placeholder="${RES_FUNDS} / NULLIF(${HR_TEACHERS}, 0)"
      />
    </label>
    <span class="hint"
      >支持加减乘除、括号、ROUND、NULLIF、COALESCE、IFNULL、ABS、FLOOR、CEIL。除数为零时返回 NULL。</span
    >
    <div v-if="common.length || dimensions?.length">
      <h3>共同分组维度</h3>
      <p class="hint">例如按学院分别计算科研经费和教师人数，再求各学院的人均科研经费。不选维度时只计算总值。</p>
      <p v-if="error" class="error">{{ $zh(error) }}</p>
    <PageControls v-if="total > 20" :page="page" :total="total" @change="load" />
    <div class="refs">
        <button @click="dimensions = [...common]">全选</button>
        <button @click="dimensions = []">取消全选</button>
        <label v-for="f in common"
          ><input
            type="checkbox"
            :checked="(dimensions || common).includes(f)"
            @change="
              dimensions = $event.target.checked
                ? [...(dimensions || common), f]
                : (dimensions || common).filter((x) => x !== f)
            "
          />{{ f }}</label
        >
        <button
          v-for="f in (dimensions || []).filter((f) => !common.includes(f))"
          @click="dimensions = dimensions.filter((v) => v !== f)"
        >
          移除失效维度 {{ f }}
        </button>
      </div>
    </div>
  </div>
</template>
<style scoped>
.refs {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  max-height: 170px;
  overflow: auto;
  margin: 12px 0;
}
</style>
