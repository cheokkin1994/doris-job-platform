<script setup>
import { ref, reactive, computed, watch, onMounted, onUnmounted } from 'vue'
import { api, requestKey } from '../api'
import PageControls from '../shared/PageControls.vue'
import { platformTime } from '../time'
const props = defineProps({ jobs: Array, mode: String, initialJobIds: Array, selectAll: Boolean, useToday: Boolean })
const emit = defineEmits(['submitted'])
const previewSearch = reactive({}), previewDate = reactive({})
/** 取得用户选中且符合日期搜索条件的预览步骤。 */
const previewStep = entry => entry.steps.find(s => s.date === previewDate[entry.definition.jobId] && s.date.includes(previewSearch[entry.definition.jobId] || ''))
/** 仅允许已发布且未删除的 Job 进入回填选择。 */
const jobPool = ref([]), pickPage = ref(1), pickTotal = ref(0), pickIds = ref([])
const eligible = computed(() => jobPool.value.filter(j => j.version > 0 && j.status !== 'DELETED'))
const search = reactive({ name: '', target: '', tag: '' })
/** 统一进行忽略大小写的文本搜索。 */
const matches = (value, text) => String(value || '').toLowerCase().includes(text.toLowerCase().trim())
/** 按名称、目标表和标签过滤可选 Job。 */
const filtered = computed(() => eligible.value.filter(j=>pickIds.value.includes(j.id)))
const templateRequests = new Map()
const progressText = ref('')
let disposed = false
onUnmounted(() => { disposed = true })
async function bounded(items, work) {
  let next = 0
  await Promise.all(Array.from({ length: Math.min(4, items.length) }, async () => {
    while (next < items.length && !disposed) await work(items[next++])
  }))
}
const chosen = ref([]), configs = reactive({}), busy = ref(false), error = ref(''), preview = ref(null), confirmed = ref(false), submitKey = ref('')
/** 按上海时区计算相对业务日期。 */
const day = offset => new Date(Date.now() + offset * 86400000).toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' })
const form = reactive({ environment: props.mode === 'demo' ? 'TEST' : 'PROD', mode: 'DAILY', batchSize: 10, start: day(props.useToday ? 0 : -1), end: day(props.useToday ? 0 : -1) })
/** 把勾选 ID 映射为仍可回填的 Job。 */
const selected = computed(() => eligible.value.filter(j => chosen.value.includes(j.id)))
const detailPageSize = 10
const configPage = ref(1), previewPage = ref(1)
const pagedSelected = computed(() => selected.value.slice((configPage.value-1)*detailPageSize,configPage.value*detailPageSize))
const pagedPreviews = computed(() => (preview.value?.jobs || []).slice((previewPage.value-1)*detailPageSize,previewPage.value*detailPageSize))
watch(() => chosen.value.join(','), () => { configPage.value = 1 })
/** 计算包含结束日的业务日期天数。 */
const days = computed(() => form.start && form.end ? Math.floor((Date.parse(form.end) - Date.parse(form.start)) / 86400000) + 1 : 0)
/** 计算任务数乘以日期数的覆盖 SQL 数量。 */
const units = computed(() => Math.max(0, days.value) * selected.value.length)
/** 把任务 ID 转成可读名称，找不到时保留 ID。 */
const jobName = id => jobPool.value.find(j => j.id === id)?.name || id
/** 配置发生变化后清除旧预览和确认，要求重新验证。 */
function clearPreview() { preview.value = null; confirmed.value = false; previewPage.value = 1 }
/** 依赖配置变化时使旧预览或验证失效，避免提交与当前输入不符的结果。 */
watch(() => JSON.stringify({ form, chosen: chosen.value, configs }), clearPreview)
/** 按来源版本读取日期模板，同一 Job 的并发请求复用正在加载的结果。 */
async function loadTemplate(job) {
  if (templateRequests.has(job.id)) return templateRequests.get(job.id)
  configs[job.id] ||= { version: job.version, sql: '', templateMode: 'SINGLE_DAY', loading: false, error: '' }
  const config = configs[job.id]
  config.loading = true; config.error = ''
  const request = (async () => {
  try { const template = await api(`/jobs/${job.id}/backfill-template?version=${config.version}`); config.sql = template.sql; config.templateMode = template.templateMode; if(!config.versionPage)await loadVersions(job) }
  catch (e) { config.error = e.message } finally { config.loading = false; templateRequests.delete(job.id) }
  })()
  templateRequests.set(job.id, request)
  return request
}
/** 等待所有已选任务模板加载完成，对缺失或失败项重新加载。 */
async function ensureTemplates() { await bounded(selected.value, j => templateRequests.get(j.id) || (!configs[j.id] || configs[j.id].error ? loadTemplate(j) : Promise.resolve())) }
/** 把当前筛选结果加入已有选择，并加载所需模板。 */
async function loadChoices(page=1) {
  const params=new URLSearchParams({page,size:20,eligible:true,search:search.name,target:search.target,tag:search.tag})
  const result=await api('/browse/jobs?'+params);pickPage.value=page;pickTotal.value=result.total
  const choices=result.items
  pickIds.value=choices.map(j=>j.id)
  for(const j of choices){const index=jobPool.value.findIndex(old=>old.id===j.id);if(index<0)jobPool.value.push(j);else jobPool.value[index]=j}
}
async function selectResults() {
  busy.value = true; error.value = ''
  try {
    const choices = []
    const query = {size:100,eligible:true,search:search.name,target:search.target,tag:search.tag}
    for(let page=1;;page++){
      const result=await api('/browse/jobs?'+new URLSearchParams({...query,page}))
      choices.push(...result.items)
      progressText.value = `正在选择任务：${choices.length} / ${result.total}`
      if(choices.length>=result.total||!result.items.length)break
      if(disposed)return
    }
    for(const j of choices)if(!jobPool.value.some(old=>old.id===j.id))jobPool.value.push(j)
    chosen.value=[...new Set([...chosen.value,...choices.map(j=>j.id)])]
    progressText.value = '正在加载任务模板…';await ensureTemplates()
  }catch(e){error.value=e.message}finally{busy.value=false;progressText.value=''}
}

let searchTimer
onUnmounted(()=>clearTimeout(searchTimer))
watch(()=>JSON.stringify(search),()=>{clearTimeout(searchTimer);searchTimer=setTimeout(()=>loadChoices().catch(e=>error.value=e.message),300)})

async function loadVersions(job,page=1){
  const result=await api(`/browse/versions/${job.id}?page=${page}&size=20`)
  for(const version of result.items)if(!job.versions.some(v=>v.id===String(version.id)))job.versions.push({id:String(version.id),number:version.version,publishedAt:'saved'})
  configs[job.id].versionPage=page;configs[job.id].moreVersions=page*20<result.total
}
async function toggle(job) { if (chosen.value.includes(job.id)) chosen.value = chosen.value.filter(id => id !== job.id); else { chosen.value.push(job.id); if (!configs[job.id]) await loadTemplate(job) } }
/** 等待模板后生成所有 Job 的只读回填预览，初始化日期选择及提交去重键。 */
async function validate() {
  busy.value = true; error.value = ''; clearPreview()
  try {
    await ensureTemplates()
    if (!selected.value.length) throw new Error('请至少选择一个 Job')
    if (days.value < 1) throw new Error('请选择正确的业务日期范围')
    if (units.value > 10000) throw new Error('单批最多预览 10000 个 Job 日期组合，请缩小日期范围或分批提交')
    const started = await api('/backfills/batch-preview/start', { method: 'POST', body: { jobs: selected.value.map(j => ({ jobId: j.id, version: configs[j.id].version, ...form, sql: configs[j.id].sql, templateMode: configs[j.id].templateMode })) } })
    let result
    while(!disposed){
      const state=await api(`/backfills/batch-preview/progress/${started.id}`)
      progressText.value=`正在验证：${state.completed} / ${state.total} 个 Job`
      if(state.status==='FAILED')throw new Error(state.error || '预览失败')
      if(state.status==='SUCCEEDED'){result=state.preview;break}
      await new Promise(resolve=>setTimeout(resolve,700))
    }
    if(disposed)return
    preview.value = result; for (const entry of result.jobs) { previewSearch[entry.definition.jobId] = ''; previewDate[entry.definition.jobId] = entry.steps[0]?.date || '' }; submitKey.value = requestKey()
  } catch (e) { error.value = e.message } finally { busy.value = false; progressText.value = '' }
}
/** 提交确认过的批量预览，成功后交给父页面展示各回填记录。 */
async function loadPreviewStep(entry){
  const jobId=entry.definition.jobId,date=previewDate[jobId];if(!date)return
  try{const result=await api(`/backfills/batch-preview/${preview.value.token}/step?`+new URLSearchParams({jobId,date}));const at=entry.steps.findIndex(s=>s.date===date);entry.steps[at]=result.step;if(result.createSql)entry.partitionCreates[date]=result.createSql}catch(e){error.value=e.message}
}
async function submit() {
  busy.value = true; error.value = ''
  try { const operations = await api('/backfills/batch', { method: 'POST', body: { token: preview.value.token, confirmed: confirmed.value, requestKey: submitKey.value } }); emit('submitted', operations) }
  catch (e) { error.value = e.message } finally { busy.value = false }
}
/** 组件挂载后加载初始数据，并按需要建立进度跟踪。 */
onMounted(async () => {try{await loadChoices();for(const id of props.initialJobIds||[]){if(!jobPool.value.some(j=>j.id===id))jobPool.value.push(await api('/browse/job/'+id))};chosen.value=props.initialJobIds||[];if(props.selectAll)await selectResults();else await ensureTemplates()}catch(e){error.value=e.message}})
</script>
<template>
  <div class="hero"><div><h1>历史回填</h1><p>多选 Job，按业务日期覆盖分区 · UTC+8</p></div><button :disabled="busy" @click="form.start = day(0); form.end = day(0)">日期设为今天</button></div>
  <p v-if="progressText" role="status" class="muted">{{ $zh(progressText) }}</p>
  <p v-if="error" role="alert" class="error">{{ $zh(error) }}</p>
  <div class="panel pad"><div class="fields"><label>搜索 Job<input v-model="search.name" type="search" :disabled="busy"></label><label>目标表<input v-model="search.target" type="search" :disabled="busy"></label><label>标签<input v-model="search.tag" type="search" :disabled="busy"></label></div><div class="actions spaced"><button :disabled="busy || !filtered.length" @click="selectResults">全选匹配任务（{{ pickTotal }}）</button><button :disabled="busy || !chosen.length" @click="chosen = []">清空选择</button><span class="muted">已选择 {{ selected.length }} / {{ pickTotal }} 个匹配 Job，筛选不会移除已选择的 Job。</span></div>
    <PageControls :page="pickPage" :total="pickTotal" :busy="busy" @change="page=>loadChoices(page).catch(e=>error=e.message)" /><div class="job-picks spaced"><label v-for="job in filtered" :key="job.id" class="check"><input type="checkbox" :checked="chosen.includes(job.id)" :disabled="busy" @change="toggle(job)"><span>{{ job.name }} · <code>{{ job.target }}</code> · v{{ job.version }}</span></label><p v-if="!filtered.length" class="muted">没有符合条件的已发布 Job。</p></div>
  </div>
  <div class="panel pad spaced"><div class="fields"><label>目标环境<select v-model="form.environment" :disabled="busy"><option value="PROD">正式环境</option><option value="TEST">测试环境</option></select></label><label>执行方式<select v-model="form.mode" :disabled="busy"><option value="DAILY">逐日回填</option><option value="BATCH">批次回填</option></select></label><label v-if="form.mode === 'BATCH'"><span class="required-mark">每批天数</span><input aria-required="true" v-model.number="form.batchSize" type="number" min="1" max="100" :disabled="busy"></label><label><span class="required-mark">开始业务日</span><input aria-required="true" v-model="form.start" type="date" :disabled="busy"></label><label><span class="required-mark">结束业务日（包含）</span><input aria-required="true" v-model="form.end" type="date" :disabled="busy"></label></div><p v-if="form.environment === 'TEST'" class="muted">写入对应测试库（默认原库名加 _test）。测试表不存在时，确认提交后按正式表结构自动创建空表；已有测试表直接复用。</p><p class="muted">{{ selected.length }} 个 Job × {{ Math.max(0, days) }} 天 = {{ units }} 条覆盖 SQL（单批最多 10,000 条）。各 Job 使用自己的目标表和日期字段。按 Job 顺序执行，各 Job、各日期独立记录结果，不保证整个选择范围原子性。</p></div>
  <PageControls v-if="selected.length" :page="configPage" :total="selected.length" :size="detailPageSize" :busy="busy" @change="configPage=$event" />
  <div class="stack"><article v-for="job in pagedSelected" :key="job.id" class="panel pad"><div class="section-head"><h2>{{ job.name }}</h2><code>{{ job.target }}</code></div><template v-if="configs[job.id]"><div class="fields"><label>来源版本<select v-model.number="configs[job.id].version" :disabled="busy" @change="loadTemplate(job)"><option v-for="v in job.versions.filter(v => v.publishedAt)" :key="v.id" :value="v.number">v{{ v.number }}{{ v.number === job.version ? '（生效）' : '' }}</option></select></label><button v-if="configs[job.id].moreVersions" :disabled="busy" @click="loadVersions(job,configs[job.id].versionPage+1)">加载更多历史版本</button><label>模板模式<select v-model="configs[job.id].templateMode" :disabled="busy"><option value="SINGLE_DAY">单日 ${dt}</option><option value="DATE_RANGE">范围 ${start_dt} / ${end_dt}</option></select></label></div><p v-if="configs[job.id].error" class="error">{{ configs[job.id].error }}</p><details class="spaced"><summary>检查或修改日期模板 SQL</summary><label class="spaced"><span class="required-mark">{{ job.name }} · 回填 SELECT</span><textarea aria-required="true" v-model="configs[job.id].sql" rows="7" :disabled="busy || configs[job.id].loading" spellcheck="false" /></label><p class="muted">仅自动替换识别到的日期字段等值条件。无法识别时，请自行将日期条件写成 ${dt}，或使用日期范围参数。预览后再确认提交。</p></details></template></article></div>
  <button class="primary spaced" :disabled="busy || !selected.length" @click="validate">{{ busy ? '处理中…' : '验证并预览' }}</button>
  <div v-if="preview" class="panel pad spaced"><h2>确认分区覆盖范围</h2><p>{{ selected.length }} 个 Job · {{ units }} 条日期覆盖 · 预览有效至 {{ platformTime(preview.expiresAt) }}</p><p v-for="issue in preview.issues" :key="issue.jobId" class="error">{{ jobName(issue.jobId) }}：{{ issue.error }}</p><p v-if="preview.issues.length" class="muted">请修正以上 Job 的模板或选择范围，全部验证通过后才能提交。</p>
    <p class="muted">每页显示 10 个 Job；确认提交覆盖全部 {{ preview.jobs.length }} 个 Job，不受当前页影响。</p>
    <PageControls :page="previewPage" :total="preview.jobs.length" :size="detailPageSize" :busy="busy" @change="previewPage=$event" />
    <details v-for="entry in pagedPreviews" :key="entry.definition.jobId" class="spaced"><summary>{{ jobName(entry.definition.jobId) }} · {{ entry.target }} · {{ entry.steps.length }} 天</summary><div v-if="entry.tableCreates?.length" class="spaced"><p class="muted">测试表不存在，确认提交后将执行以下建库、建表 SQL，不复制正式表数据。</p><pre>{{ entry.tableCreates.join('\n') }}</pre></div><p v-if="(entry.partitionCreateCount ?? Object.keys(entry.partitionCreates || {}).length)" class="muted">{{ (entry.partitionCreateCount ?? Object.keys(entry.partitionCreates).length) }} 个日分区将在确认提交后创建。</p><div class="fields spaced"><label>搜索预览日期<input v-model="previewSearch[entry.definition.jobId]" type="search" placeholder="例如 2026-11、11-01"></label><label>预览步骤<select v-model="previewDate[entry.definition.jobId]" @change="loadPreviewStep(entry)"><option v-for="step in entry.steps.filter(s => s.date.includes(previewSearch[entry.definition.jobId] || ''))" :key="step.date" :value="step.date">{{ step.date }} · {{ step.partition }}</option></select></label></div><pre v-if="previewStep(entry)">{{ entry.partitionCreates?.[previewStep(entry).date] ? entry.partitionCreates[previewStep(entry).date] + '\n\n' : '' }}{{ previewStep(entry).sql }}</pre><p v-else class="muted">请选择匹配的日期查看完整 SQL。</p></details>
    <PageControls :page="previewPage" :total="preview.jobs.length" :size="detailPageSize" :busy="busy" @change="previewPage=$event" />
    <label class="check"><input v-model="confirmed" type="checkbox" :disabled="busy || !!preview.issues.length">我已确认全部 Job、目标表、SQL 和日期覆盖范围</label><button class="primary spaced" :disabled="busy || !confirmed || !!preview.issues.length" @click="submit">确认提交回填（{{ selected.length }} 个 Job）</button>
  </div>
</template>
<style scoped>.job-picks{display:grid;gap:10px;max-height:300px;overflow:auto}.job-picks .check{margin:0;padding:9px;border:1px solid #ececf4;border-radius:7px}.job-picks span{overflow-wrap:anywhere}</style>
