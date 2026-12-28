<script setup>
import { usePage } from '../usePage'
import PageControls from '../components/PageControls.vue'
import { codeError, codeHint } from './codeFormat'
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'

const props = defineProps({ samples: Array, count: Function })
const emit = defineEmits(['update'])

const search = ref('')
const state = ref('')
const draft = ref(null)
const original = ref('')
const busy = ref(false)
const error = ref('')
const message = ref('')
const errors = ref({})
const fields = [
  ['name', '主题域名称', 128],
  ['code', '编码', 64],
  ['dept', '主责部门', 128],
  ['owner', '负责人', 128],
]
const { items: records, page, total, loading, load } = usePage('/metric-domains/page',
  () => ({ search: search.value, enabled: state.value }), error, () => !props.samples)
const rows = computed(() => props.samples || records.value)
const filtered = computed(() =>
  !props.samples ? records.value : rows.value.filter(
    (t) =>
      (state.value === '' || t.enabled === state.value) &&
      [t.name, t.code, t.dept, t.owner].some((x) =>
        x.toLowerCase().includes(search.value.trim().toLowerCase())
      )
  )
)

onMounted(() => load())


function open(t) {
  error.value = message.value = ''
  errors.value = {}
  original.value = t?.code || ''
  draft.value = t
    ? { ...t }
    : { name: '', code: '', dept: '', owner: '', desc: '', enabled: true }
}
async function save() {
  if (busy.value) return
  const t = { ...draft.value }
  const problems = {}
  for (const [key, label, max] of fields) {
    t[key] = t[key].trim()
    if (!t[key]) problems[key] = '请填写' + label
    else if (t[key].length > max) problems[key] = label + '最多 ' + max + ' 字'
  }
  if (!problems.code && codeError(t.code)) problems.code = codeHint
  if (!problems.code) t.code = t.code.toUpperCase()
  if (props.samples) {
    for (const other of rows.value.filter((r) => r.code !== original.value)) {
      if (other.code === t.code) problems.code = '编码已使用'
      if (other.name === t.name) problems.name = '主题域名称已使用'
    }
  }
  errors.value = problems
  error.value = ''
  if (Object.keys(problems).length) return
  busy.value = true
  try {
    if (props.samples) {
      const updated = original.value
        ? props.samples.map(row => row.code === original.value ? t : row)
        : [...props.samples, t]
      emit('update', updated, original.value, t.code)
    } else {
      await api('/metric-domains' + (t.id ? '/' + t.id : ''), {
        method: t.id ? 'PUT' : 'POST',
        body: t,
      })
    }
    search.value = state.value = ''
    await load(1)
    draft.value = null
    message.value = '主题域已保存'
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <section class="mc domains">
    <div class="hero">
      <div>
        <h1>{{ draft ? '主题域配置' : '主题域管理' }} <small v-if="samples">本地演示</small></h1>
        <p>按统计内容组织指标，统一名称与责任归属。</p>
      </div>
      <div class="actions" v-if="!draft">
        <button v-if="!samples" @click="load()" :disabled="busy">刷新</button>
        <button class="primary" @click="open()" :disabled="busy">＋ 新增主题域</button>
      </div>
      <button
        v-else
        :disabled="busy"
        @click="
          draft = null;
          error = ''
        "
      >
        ‹ 返回主题域管理
      </button>
    </div>
    <p v-if="error" role="alert" class="alert error">{{ $zh(error) }}</p>
    <p v-if="message" role="status" class="alert">{{ $zh(message) }}</p>
    <form v-if="draft" class="panel pad" @submit.prevent="save" novalidate>
      <p id="domain-code-hint" class="hint">主题域编码须唯一，例如 RES。{{ $zh(codeHint) }}</p>
      <div class="fields code-fields">
        <label v-for="[key, label, max] in fields" :key="key">
          <span><b aria-hidden="true">*</b> {{ $zh(label) }}</span>
          <input
             :aria-label="label"
            :aria-describedby="key === 'code' ? 'domain-code-hint' : undefined"
            :placeholder="key === 'code' ? '例如 RES' : undefined"
            v-model="draft[key]"
            :disabled="busy"
            :maxlength="max"
            required
            :aria-invalid="!!errors[key]"
            @input="delete errors[key]"
          />
          <small v-if="errors[key]" role="alert">{{ $zh(errors[key]) }}</small>
        </label>
        <label
          >状态<select v-model="draft.enabled" :disabled="busy">
            <option :value="true">启用</option>
            <option :value="false">停用</option>
          </select></label
        >
      </div>
      <label class="spaced"
        >描述<textarea maxlength="1000" v-model.trim="draft.desc" :disabled="busy" />
      </label>
      <p v-if="!draft.enabled" class="hint">停用后不能在此主题域新增或发布指标，已有目录记录保留。</p>
      <button type="submit" class="primary spaced" :disabled="busy">
        {{ busy ? '保存中…' : '保存主题域' }}
      </button>
    </form>
    <div v-else class="panel gridcard">
      <div class="tools">
        <input
          type="search"
          aria-label="搜索主题域"
          placeholder="搜索名称、编码、部门或负责人"
          v-model="search"
        />
        <select aria-label="主题域状态" v-model="state">
          <option value="">全部状态</option>
          <option :value="true">启用</option>
          <option :value="false">停用</option>
        </select>
        <span class="hint">共 {{ samples ? filtered.length : total }} 个主题域</span>
      </div>
      <div class="scroll">
        <table>
          <thead>
            <tr>
              <th>主题域 / 编码</th>
              <th>主责部门</th>
              <th>负责人</th>
              <th v-if="samples">指标数</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in filtered" :key="t.code">
              <td>
                <strong>{{ t.name }}</strong
                ><code>{{ t.code }}</code>
              </td>
              <td>{{ t.dept }}</td>
              <td>{{ t.owner }}</td>
              <td v-if="samples">{{ count(t.code) }}</td>
              <td>
                <span class="dot" :class="{ live: t.enabled }">{{ t.enabled ? '启用' : '停用' }}</span>
              </td>
              <td><button class="link" @click="open(t)" :disabled="busy">编辑</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="busy" class="empty">正在加载…</p>
      <p v-else-if="!filtered.length && !error" class="empty">
        {{ rows.length || search || state !== '' ? '没有符合条件的主题域' : '暂无主题域，请先新增' }}
      </p>
      <PageControls v-if="total > 20" :page="page" :total="total" :busy="loading || busy" @change="load" />
    </div>
  </section>
</template>
<style scoped>
.domains b,
.domains small[role='alert'] {
  color: #b42318;
}
.domains input[aria-invalid='true'] {
  border-color: #b42318;
}
</style>
