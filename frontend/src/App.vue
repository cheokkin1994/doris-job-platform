<script setup>
import { ref, reactive, computed, watch, nextTick, onMounted, onUnmounted } from 'vue'
import { api, loadSession, requestKey } from './api'
import MetricDraftManager from './metrics/MetricDraftManager.vue'
import TableManager from './tables/TableManager.vue'
import DatasetManager from './metrics/DatasetManager.vue'
import DomainManager from './metrics/DomainManager.vue'
import MetricCenter from './metrics/MetricCenter.vue'
import PlatformShell from './layouts/PlatformShell.vue'
import RemoteJobSelect from './job/RemoteJobSelect.vue'
import PageControls from './shared/PageControls.vue'
import ConfirmDialog from './shared/ConfirmDialog.vue'
import ResultTable from './shared/ResultTable.vue'
import SqlWorkspace from './sql/SqlWorkspace.vue'
import DailyOverview from './overview/DailyOverview.vue'
import BackfillWorkspace from './backfill/BackfillWorkspace.vue'
import { platformTime, matchesRange, newestFirst } from './time'

// Explicit API acceptance mode uses the isolated demo database, never browser samples.
const metadataApi = new URLSearchParams(globalThis.location?.search).get('metadata') === 'api'
const metricViews = ['catalog', 'metrics', 'domains', 'datasets']
const planned = {
  custom: '自定义任务', schedule: '任务调度', catalog: '指标目录', metrics: '指标管理', domains: '主题域管理',
  assets: '数据目录', datasets: '数据集管理', lineage: '数据血缘',
}
const titles = { ...planned, overview: '本日概览', jobs: 'Job 管理', tables: '表管理', editor: '编辑 Job', query: 'SQL 查询', backfill: '历史回填', releases: '发布记录', runs: '运行记录', backfillRuns: '回填记录', audit: '操作记录', tags: '标签管理', history: '版本历史' }
const view = ref('jobs'), session = ref(null), loading = ref(true), busy = ref(false), error = ref(''), notice = ref('')
const paging = reactive({ page: 1, total: 0, size: 20 }), historyItems = ref([])
let browseGeneration = 0, browseTimer
const jobs = ref([]), tags = ref([]), tables = ref([]), databases = ref([]), operations = ref([]), tasks = ref([])
let metadataLoaded = false
const metadataBusy = ref(false), metadataError = ref('')
const f = reactive({ search: '', target: '', tag: '', status: '', date: '', order: 'desc' })
const recordDay = platformTime(new Date().toISOString()).slice(0,10)
const rf = reactive({ search: '', tag: '', status: '', start: recordDay+'T00:00', end: recordDay+'T23:59', job: '', type: '' })
function recentStart() {
  return platformTime(new Date(Date.now() - 6 * 86400000).toISOString()).slice(0,10) + 'T00:00'
}
const releaseFilter = reactive({ search: '', tag: '', start: recentStart(), end: '', status: '' })
const tagScopes = { COMMON: '通用', METRIC: '指标专属', JOB: 'Job 专属' }
const scopeEdits = reactive({}), newScope = ref('COMMON'), scopeFilter = ref('')
const jobTagAvailable = tag => tag.enabled && tag.scope !== 'METRIC'
const tagSearch = ref(''), newTag = ref(''), tagEdits = reactive({}), tagPick = ref('')
const confirmDialog = ref(null)
const jobActions = reactive({})
const jobActionNames = { PAUSE: '暂停', RESUME: '恢复', DELETE: '删除' }
const jobActionState = job => jobActions[job.id] || job.pendingAction
const jobActionRunning = status => ['QUEUED', 'RUNNING'].includes(status)
const runDialog = ref(null), manualPreview = ref(null), manualConfirmed = ref(false), manualRunError = ref(''), manualRequestKey = ref('')
const refsPage=ref(1), refsTotal=ref(0), refsTag=ref('')
const refsDialog = ref(null), tagRefs = ref([]), refSearch = ref(''), referenceName = ref('')
const historyJob = ref(null), validation = ref(null), trial = ref(null), confirmed = ref(false), editorMessage = ref('')
const querySql = ref(''), query = ref(null), queryBusy = ref(false), queryError = ref('')
const detailFilters = reactive({}), retrySelections = reactive({})
/** 创建新 Job 的表单初值，默认业务日期字段为 dt。 */
const defaults = () => ({ jobId: null, baseVersion: 0, name: '', description: '', target: '', dateColumn: 'dt', mode: 'TEMPLATE', computeSql: session.value?.sampleSql || '', nativeSql: '', schedule: { type: 'EVERY', interval: 1, unit: 'DAY', at: '', starts: '', ends: '' }, tagIds: [], publishNote: '', rollbackFrom: null })
const draft = reactive(defaults())
const backfillLaunch = ref({ jobIds: [], selectAll: false, useToday: false })
let timer, pollInProgress = false, disposed = false

/** 按忽略大小写的包含关系匹配搜索文字。 */
const textMatch = (value, search) => String(value || '').toLowerCase().includes(search.trim().toLowerCase())
/** 检查任一已关联标签是否匹配搜索文字。 */
const tagMatch = (items, search) => !search.trim() || (items || []).some(t => textMatch(t.name, search))
const statusNames = { DRAFT: '草稿', RUNNING: '运行中', PAUSED: '已暂停', FINISHED: '已完成', DELETED: '已删除', MISSING: '远端不存在', QUEUED: '未执行', SUCCEEDED: '成功', SUCCESS: '成功', FAILED: '失败', PARTIAL_FAILURE: '失败', STOPPED: '已停止', PENDING_CONFIRMATION: '待确认', CANCELLED: '已取消', CANCELED: '已取消' }
/** 将接口状态码转换为页面中文文案。 */
const statusText = value => statusNames[value] || value
/** 为成功、失败、运行中及其他状态分配一致的颜色。 */
const statusColor = value => ['SUCCEEDED', 'SUCCESS'].includes(value) ? 'green' : ['FAILED', 'PARTIAL_FAILURE', 'CANCELLED', 'CANCELED'].includes(value) ? 'status-failed' : ['RUNNING', 'PENDING_CONFIRMATION'].includes(value) ? 'status-running' : 'neutral' 
const time = platformTime
/** 优先定位生效版本；未发布任务回退展示最近草稿。 */
const currentVersion = job => job.versions.find(v => v.number === job.version) || job.versions[0]
/** 过滤出已成功发布的版本，避免草稿出现在回滚列表。 */
const publishedVersions = job => historyItems.value
/** 把一次或周期调度转换为页面说明。 */
const scheduleText = schedule => !schedule ? '未设置' : schedule.type === 'AT' ? `一次执行 ${time(schedule.at)}` : `每 ${schedule.interval} ${({ WEEK: '周', DAY: '天', HOUR: '小时', MINUTE: '分钟' })[schedule.unit]}`
/** 按任务名称、表、标签、状态和创建日期筛选，并按用户选择排序。 */
const filteredJobs = computed(() => jobs.value)
/** 只取得编辑表单当前勾选的标签。 */
const selectedTags = computed(() => tags.value.filter(t => draft.tagIds.includes(t.id)))
/** 按输入搜索可新增关联的启用标签，排除已选项。 */
const tagChoices = computed(() => tagPick.value.trim() ? tags.value.filter(t => jobTagAvailable(t) && !draft.tagIds.includes(t.id) && textMatch(t.name, tagPick.value)) : [])
/** 按名称筛选标签管理列表。 */
const filteredTags = ref([]), waitingForTags = ref(false)
let tagOptionsLoaded = false

/** 按 Job 名称和表名筛选标签引用弹窗。 */
const refMatches = computed(() => tagRefs.value.filter(j => textMatch(j.name + ' ' + j.target, refSearch.value)))
/** 仅展示发布和回滚记录，应用搜索条件并按时间倒序排列。 */
const releases = computed(() => operations.value)
/** 根据记录页选择允许展示的操作类型。 */
const recordTypes = computed(() => view.value === 'runs' ? { TASK: 'Job 运行', MANUAL_RUN: '立即执行', TASK_RETRY: 'Job 重跑' } : view.value === 'backfillRuns' ? { BACKFILL: '历史回填' } : { PAUSE: '暂停调度', RESUME: '恢复调度', DELETE: '删除 Job', TAG_UPDATE: '修改任务标签', DESCRIPTION_UPDATE: '修改任务备注' })
/** 提供当前记录页的范围说明与时区提示。 */
const recordDescription = computed(() => view.value === 'runs' ? 'Job 运行、立即执行与失败重跑 · UTC+8' : view.value === 'backfillRuns' ? '回填进度、日期明细与失败重试 · UTC+8' : '暂停、恢复、删除调度及标签、备注修改 · UTC+8')
/** 关联原生 Task 与平台版本，合并运行记录并应用类型、任务及时间筛选。 */
const runRows = computed(() => operations.value)
/** 校验记录查询的分钟时间范围，提示起止顺序错误。 */
const rangeError = computed(() => {
  const filter = view.value === 'releases' ? releaseFilter : rf
  return filter.start && filter.end && filter.start > filter.end ? '开始时间不能晚于结束时间。' : ''
})
/** 比较当前选择与已保存标签，决定是否允许单独保存。 */
const jobTagChanged = computed(() => {
  const job = jobs.value.find(j => j.id === draft.jobId)
  return !!job && JSON.stringify([...draft.tagIds].sort()) !== JSON.stringify(job.tags.map(t => t.id).sort())
})
/** 只提交任务标签更新，刷新展示，不触发 SQL 或调度发布。 */
async function saveJobTags() { await act(async () => {
  await api(`/jobs/${draft.jobId}/tags`, { method: 'PUT', body: { baseVersion: draft.baseVersion, tagIds: [...draft.tagIds], requestKey: requestKey() } })
  await refresh(); notice.value = '任务标签已保存，无需验证或发布，Doris 调度未变更。'
}) }

const savedDescription = ref('')
async function saveJobDescription() { await act(async () => {
  await api(`/jobs/${draft.jobId}/description`, { method: 'PUT', body: { baseVersion: draft.baseVersion, description: draft.description, requestKey: requestKey() } })
  savedDescription.value = draft.description
  await refresh(); notice.value = '任务备注已保存，无需发布。'
}) }

/** 优先使用请求汇总状态，将部分失败统一展示为失败。 */
function displayStatus(op) { const status = op.payload?.summaryStatus || op.status; return status === 'PARTIAL_FAILURE' ? 'FAILED' : status }
/** 为回填请求初始化日期明细的独立筛选条件。 */
function details(op) { return detailFilters[op.id] ||= { status: '', date: '', page: 1, total: 0 } }
/** 按执行状态和日期文字过滤某个回填请求的步骤。 */
function matchingSteps(op) { const filters = details(op); return (op.payload.steps || []).filter(s => (!filters.status || s.status === filters.status) && textMatch(s.date, filters.date)) }
/** 为每个回填请求维护独立的失败日期勾选状态。 */
function retrySelection(op) { return retrySelections[op.id] ||= { dates: [] } }
/** 选中当前明细筛选范围内的失败日期。 */
function selectFailedDates(op) { retrySelection(op).dates = [...new Set([...retrySelection(op).dates,...matchingSteps(op).filter(step => step.status === 'FAILED').map(step => step.date)])] }
/** 记录更新后移除已不再失败的日期，防止误重试。 */
function pruneRetrySelections() { for (const op of operations.value) if (retrySelections[op.id]) { const failed = new Set((op.payload.steps || []).filter(step => step.status === 'FAILED').map(step => step.date)); retrySelections[op.id].dates = retrySelections[op.id].dates.filter(date => failed.has(date)) } }
/** 提交指定失败日期的重试，并刷新原请求记录。 */
async function retryBackfillDates(op, dates) { await act(async () => { await api(`/operations/${op.id}/retry`, { method: 'POST', body: { dates: [...dates] } }); retrySelection(op).dates = []; await refresh() }) }
/** 汇总各日期状态的数量，生成明细摘要。 */
function countSteps(op) { const all = op.payload.steps || []; return ['SUCCEEDED', 'FAILED', 'RUNNING', 'QUEUED', 'STOPPED'].map(status => `${statusText(status)} ${details(op).counts?.[status] ?? all.filter(s => s.status === status).length}`).join(' · ') }
/** 切换功能页并清理提示；记录页进入时同步运行数据。 */
const trialMetricId = ref('')
const selectingTable = ref(false)
function navigate(next, metricId = '') { selectingTable.value = next === 'tables' && view.value === 'editor'; trialMetricId.value = metricId; view.value = next; error.value = ''; notice.value = ''; paging.page=1; if (['jobs','releases','runs','backfillRuns','audit','history','tags'].includes(next)) refresh().catch(e=>error.value=e.message) }
/** 统一串行处理页面操作、忙碌状态和错误提示。 */
async function act(work) { if (busy.value) return; busy.value = true; error.value = ''; try { return await work() } catch (e) { error.value = e.message } finally { busy.value = false } }
/** 并行读取 Job、标签及运行记录，保留远端查询失败的提示。 */
async function refresh(reload = false) {
  const generation=++browseGeneration
  if (view.value === 'tags') {
    tagOptionsLoaded = false
    const data = await api('/tags/page?' + new URLSearchParams({page:paging.page, search:tagSearch.value, scope:scopeFilter.value}))
    if (generation !== browseGeneration || disposed) return
    if (!data.items.length && paging.page > 1) {
      paging.page = Math.max(1, Math.ceil(data.total / 20))
      return refresh()
    }
    waitingForTags.value = false
    filteredTags.value = data.items
    paging.total = data.total
    for (const tag of data.items) {
      tagEdits[tag.id] ??= tag.name
      scopeEdits[tag.id] ??= tag.scope
    }
    return
  }
  if (!tagOptionsLoaded || reload) {
    const options = await api('/tags/options')
    if (generation !== browseGeneration || disposed) return
    tags.value = options
    tagOptionsLoaded = true
  }
  const params=new URLSearchParams({page:paging.page,size:paging.size})
  let result
  if(view.value==='jobs') {
    for(const [key,value] of Object.entries(f))params.set(key,value)
    result=await api('/browse/jobs?'+params)
    if(reload){await api('/browse/reload-jobs',{method:'POST',body:result.items.map(j=>String(j.id))});result=await api('/browse/jobs?'+params)}
    if(generation!==browseGeneration||disposed)return
    const lastPage=Math.max(1,Math.ceil(result.total/paging.size))
    if(paging.page>lastPage){paging.page=lastPage;return refresh()}
    jobs.value=result.items
    for(const job of jobs.value){
      if(!jobActions[job.id] && jobActionRunning(job.pendingAction?.status)) jobActions[job.id]=job.pendingAction
    }
  } else if(view.value==='editor'&&draft.jobId) {
    const job=await api('/browse/job-config/'+draft.jobId);if(generation!==browseGeneration||disposed)return;const index=jobs.value.findIndex(j=>j.id===job.id);if(index<0)jobs.value.push(job);else jobs.value[index]=job
  } else if(view.value==='history'&&historyJob.value) {
    result=await api('/browse/versions/'+historyJob.value+'?'+params)
    if(generation!==browseGeneration||disposed)return
    historyItems.value=result.items
  } else if(['releases','runs','backfillRuns','audit'].includes(view.value)) {
    const filters=view.value==='releases'?releaseFilter:rf
    for(const [key,value] of Object.entries(filters))params.set(key,value)
    params.set('section',view.value)
    result=await api('/browse/records?'+params)
    if(reload && view.value==='runs'){
      let ids=[...new Set(result.items.map(o=>o.job_id).filter(Boolean))]
      if(rf.job)ids=[rf.job]
      if(!ids.length){const available=await api('/browse/jobs?page=1&size=20&eligible=true');ids=available.items.map(j=>String(j.id))}
      await api('/browse/reload-tasks',{method:'POST',body:ids});result=await api('/browse/records?'+params)
    }
    if(generation!==browseGeneration||disposed)return
    const previous=new Map(operations.value.map(o=>[o.id,o]));operations.value=result.items.map(o=>({id:String(o.id),type:o.type,jobId:o.job_id,name:o.name,target:o.target,version:o.version,status:o.status,createdAt:o.created_at,error:o.error,tags:typeof o.tags==='string'?JSON.parse(o.tags||'[]'):o.tags||[],payload:{publishNote:o.note},loaded:false})).map(o=>{
      // Keep in-flight detail requests attached to the row across list refreshes.
      const row = previous.get(o.id)
      return row?.loaded || row?.loading ? Object.assign(row, { status: o.status, error: o.error }) : o
    })
    tasks.value=[]
  }
  if(result)paging.total=result.total
}
function changePage(page){paging.page=page;refresh().catch(e=>error.value=e.message)}
watch(() => JSON.stringify([f, rf, releaseFilter, tagSearch.value, scopeFilter.value]), () => {
  clearTimeout(browseTimer)
  if (view.value === 'tags') {
    browseGeneration++
    waitingForTags.value = true
    filteredTags.value = []
    paging.total = 0
  }
  browseTimer = setTimeout(() => {
    paging.page = 1
    refresh().catch(e => { waitingForTags.value = false; error.value = e.message })
  }, 300)
})
async function loadDates(op, page = 1) {
  // 示例的完整明细随操作返回，由 matchingSteps 在本地筛选。
  if (op.payload.example || op.payload.demoRetryExample) return
  const filter = details(op)
  const params = new URLSearchParams({ page, status: filter.status, date: filter.date })
  const result = await api(`/browse/backfill/${op.id}/dates?` + params)
  op.payload.steps = result.items
  filter.page = page
  filter.total = result.total
  filter.counts = result.counts
}
async function openRecord(event,op){
  if(event.currentTarget.open&&!op.loaded)await loadRecord(op)
}
async function loadRecord(op){
  if(op.loading)return
  op.loading=true;op.detailError=''
  try{
    if(op.type==='TASK'){
      const active=['RUNNING','PENDING','QUEUED'].includes(op.status)
      const fields=await api((active?'/browse/refresh-task/':'/browse/task/')+op.id,active?{method:'POST'}:{})
      op.payload.nativeFields=fields;op.status=fields.Status==='SUCCESS'?'SUCCEEDED':fields.Status||op.status
    }else{
      if(['RUNNING','QUEUED','PENDING_CONFIRMATION'].includes(op.status))await api(`/operations/${op.id}/refresh`,{method:'POST'})
      Object.assign(op,await api('/browse/operation/'+op.id))
      if(op.payload.example||op.payload.demoRetryExample)Object.assign(op,(await api(`/operations/${op.id}`)).operation)
      else if(op.type==='BACKFILL')await loadDates(op,details(op).page)
    }
    op.loaded=true
  }catch(e){op.detailError=e.message;error.value=e.message}
  finally{op.loading=false}
}

async function rollbackVersion(entry){const version=await api('/browse/version/'+entry.id);openEditor(history.value,version)}
/** 重载库表元数据并维护独立加载状态，避免重复请求。 */
async function loadTables() {
  if (metadataBusy.value) return
  metadataBusy.value = true; metadataError.value = ''
  try { const [tableList, databaseList] = await Promise.all([api('/tables'), api('/databases')]); tables.value = tableList; databases.value = databaseList; metadataLoaded = true }
  catch (e) { metadataError.value = e.message; throw e }
  finally { metadataBusy.value = false }
}
async function startTableJob(target) {
  if (selectingTable.value) navigate('editor')
  else await openEditor()
  draft.target = target
  await loadTables().catch(() => {})
}
/** 从当前或回滚版本填充表单，保留版本基线并重置验证结果。 */
async function openEditor(job = null, source = null) {
  if(job && !source){try{job=await api('/browse/job-config/'+job.id);const index=jobs.value.findIndex(j=>j.id===job.id);if(index>=0)jobs.value[index]=job}catch(e){error.value=e.message;return}}
  const version = source || (job && currentVersion(job))
  const value = version ? JSON.parse(JSON.stringify(version.definition)) : defaults()
  value.description = job?.description || ''; savedDescription.value = value.description
  value.jobId = job?.id || null; value.baseVersion = job?.version || 0; value.name = source ? value.name : (job?.name || value.name)
  value.tagIds = source ? (source.tags || []).filter(t => tags.value.some(current => current.id === t.id && (jobTagAvailable(current) || job.tags.some(old => old.id === t.id)))).map(t => t.id) : (job?.tags || []).map(t => t.id)
  value.rollbackFrom = source ? source.number : null; value.publishNote = ''; value.schedule = { at: '', starts: '', ends: '', ...value.schedule }
  for (const key of ['at', 'starts', 'ends']) value.schedule[key] = value.schedule[key]?.replace(' ', 'T') || ''
  if (!source && value.schedule.type === 'EVERY' && value.schedule.starts && new Date(value.schedule.starts + '+08:00').getTime() <= Date.now()) value.schedule.starts = ''
  Object.assign(draft, value); tagPick.value = ''; validation.value = null; trial.value = null; confirmed.value = false; editorMessage.value = ''; navigate('editor')
}
/** 依赖配置变化时使旧预览或验证失效，避免提交与当前输入不符的结果。 */
watch(() => JSON.stringify({ ...draft, tagIds: undefined, publishNote: undefined }), () => { validation.value = null; trial.value = null; confirmed.value = false; editorMessage.value = '' })
/** 从编辑表单移除已选标签，尚不写入后端。 */
function removeTag(id) { draft.tagIds = draft.tagIds.filter(value => value !== id) }
/** 提交当前配置生成验证草稿，采用后端规范化配置并刷新任务。 */
async function validate() { await act(async () => { const response = await api('/jobs/validate', { method: 'POST', body: structuredClone({ ...draft, schedule: { ...draft.schedule }, tagIds: [...draft.tagIds] }) }); Object.assign(draft, response.definition); await nextTick(); validation.value = response; savedDescription.value = draft.description || ''; editorMessage.value = '验证通过，请试跑并确认结果。未指定开始时间时，已自动预留切换时间，请核对 SQL 预览。'; await refresh() }) }
/** 轮询查询到终态；页面销毁后停止等待。 */
async function waitQuery(id) { for (;;) { if (disposed) return null; const q = await api(`/queries/${id}`); if (q.status !== 'RUNNING') return q; await new Promise(resolve => setTimeout(resolve, 400)) } }
/** 只执行验证版本的计算查询，成功后供用户确认发布。 */
async function trialRun() { await act(async () => { trial.value = null; confirmed.value = false; const q = await api('/queries', { method: 'POST', body: { versionId: validation.value.versionId, token: validation.value.token } }); const result = await waitQuery(q.id); if (!result) return; trial.value = result; if (result.status !== 'SUCCEEDED') throw new Error(result.error || '试跑失败') }) }
/** 提交当前验证和试跑的确认信息，转到发布记录跟踪异步结果。 */
async function publish() { await act(async () => { const op = await api('/jobs/publish', { method: 'POST', body: { versionId: validation.value.versionId, token: validation.value.token, queryId: trial.value.id, confirmed: confirmed.value, publishNote: draft.publishNote, tagIds: [...draft.tagIds], requestKey: requestKey() } }); await refresh(); navigate('releases'); notice.value = `发布请求 ${op.id} 已提交，可在发布记录查看进度。` }) }
/** 读取服务端生成的立即执行 SQL，重置确认后打开弹窗。 */
async function previewManualRun(job) { await act(async () => {
  manualPreview.value = await api(`/jobs/${job.id}/run-preview`, { method: 'POST' })
  manualConfirmed.value = false; manualRunError.value = ''; manualRequestKey.value = requestKey()
  await nextTick(); runDialog.value.showModal()
}) }
/** 提交已确认预览，成功后转到该 Job 的运行记录。 */
async function submitManualRun() { await act(async () => {
  manualRunError.value = ''
  try {
    const op = await api(`/jobs/${manualPreview.value.jobId}/run`, { method: 'POST', body: { token: manualPreview.value.token, confirmed: manualConfirmed.value, requestKey: manualRequestKey.value } })
    runDialog.value.close(); await refresh()
    rf.search = ''; rf.job = op.jobId; rf.tag = ''; rf.status = ''; rf.start = recentStart(); rf.end = ''; navigate('runs')
    notice.value = `立即执行请求 ${op.id} 已提交，可在运行记录查看结果。`
  } catch (e) { manualRunError.value = e.message }
}) }
/** 展示管理操作确认窗；删除须匹配完整名称，确认后才调用接口。 */
async function jobAction(job, action) {
  if (busy.value || jobActionState(job)) return
  const deleting = action === 'DELETE'
  const accepted = await confirmDialog.value.ask({
    title: deleting ? (job.version ? '删除 Job' : '删除草稿') : (action === 'PAUSE' ? '暂停调度' : '恢复调度'),
    name: job.name,
    description: deleting ? (job.version ? '将删除 Doris 中的任务调度，业务表、数据、版本及历史记录均保留。' : '将删除尚未发布的平台草稿，历史配置保留，不调用 Doris。') : (action === 'PAUSE' ? '暂停可能中断正在执行的任务，请确认后继续。' : '恢复后将按原有时间安排执行任务。'),
    match: deleting ? job.name : null, danger: deleting, button: deleting ? '确认删除' : '确认'
  })
  if (!accepted || jobActionState(job)) return
  await act(async () => {
    notice.value = ''
    jobActions[job.id] = { type: action, status: 'SUBMITTING' }
    try {
      jobActions[job.id] = await api(`/jobs/${job.id}/actions`, { method: 'POST', body: { action, confirmName: deleting ? job.name : null, requestKey: requestKey() } })
    } catch (e) {
      delete jobActions[job.id]
      throw e
    }
  })
}
async function pollJobActions() {
  const entries = Object.entries(jobActions).filter(([, op]) => op.id)
  const finished = []
  await Promise.allSettled(entries.map(async ([jobId, op]) => {
    if (jobActionRunning(op.status)) op = await api(`/browse/operation/${op.id}`)
    if (!jobActionRunning(op.status)) {
      jobActions[jobId] = op
      finished.push([jobId, op])
    }
  }))
  if (!finished.length || disposed) return
  if (view.value === 'jobs' || view.value === 'audit') await refresh()
  for (const [jobId, op] of finished) {
    delete jobActions[jobId]
    if (view.value !== 'jobs') continue
    const name = op.name || jobs.value.find(job => job.id === jobId)?.name || `Job ${jobId}`
    const action = jobActionNames[op.type]
    if (op.status === 'SUCCEEDED') notice.value = `${name} 已${action}。`
    else if (op.status === 'PENDING_CONFIRMATION') error.value = `${name} 的${action}结果待确认，请在操作记录中确认远端结果。${op.error || ''}`
    else error.value = `${name} ${action}失败。${op.error || ''}`
  }
}
/** 打开指定 Job 的版本历史。 */
async function openHistory(job) { if(!job?.id)return;const detail=await api('/browse/job/'+job.id);const index=jobs.value.findIndex(j=>j.id===detail.id);if(index<0)jobs.value.push(detail);else jobs.value[index]=detail;historyJob.value=job.id;navigate('history') }
/** 定位版本历史页面当前查看的 Job。 */
const history = computed(() => jobs.value.find(j => j.id === historyJob.value))
/** 启动只读自助查询并等待结果，分别展示执行状态和错误。 */
async function executeQuery() { queryBusy.value = true; queryError.value = ''; query.value = null; try { const q = await api('/queries', { method: 'POST', body: { sql: querySql.value } }); query.value = q; const done = await waitQuery(q.id); if (done) query.value = done; if (done?.status === 'FAILED') queryError.value = done.error } catch (e) { queryError.value = e.message } finally { queryBusy.value = false } }
/** 请求取消当前只读查询。 */
async function cancelQuery() { if (query.value) await act(async () => { await api(`/queries/${query.value.id}`, { method: 'DELETE' }) }) }
/** 从单个 Job 打开历史回填，并预选该任务。 */
function selectBackfill(job) { backfillLaunch.value = { jobIds: [job.id], selectAll: false, useToday: false }; navigate('backfill') }
/** 打开回填页，预选所有可回填任务及本日业务日期。 */
function startBulkToday() { backfillLaunch.value = { jobIds: [], selectAll: true, useToday: true }; navigate('backfill') }
/** 清理旧筛选后定位指定 Job 的运行记录。 */
function showJobRuns(id) { rf.search = ''; rf.job = id; rf.tag = ''; rf.status = ''; rf.start = recentStart(); rf.end = ''; navigate('runs') }
/** 批量回填提交后刷新记录，并按单个或多个 Job 设置展示范围。 */
async function backfillsSubmitted(result) { await act(async () => {
  await refresh(); rf.search = ''; rf.job = result.length === 1 ? result[0].jobId : ''; rf.tag = ''; rf.status = ''; rf.start = recentStart(); rf.end = ''; navigate('backfillRuns')
  notice.value = `已提交 ${result.length} 个 Job 的回填，各 Job 独立记录结果。`
}) }
/** 新增标签或保存名称，完成后更新标签列表。 */
async function saveTag(tag) {
  await act(async () => {
    const saved = await api(tag ? `/tags/${tag.id}` : '/tags', {
      method: tag ? 'PUT' : 'POST',
      body: {
        name: tag ? tagEdits[tag.id] : newTag.value,
        scope: tag ? scopeEdits[tag.id] : newScope.value,
        enabled: tag ? tag.enabled : true,
      },
    })
    if (tag) tagEdits[tag.id] = saved.name
    else {
      newTag.value = ''
      newScope.value = 'COMMON'
    }
    await refresh()
  })
}
/** 切换标签启停状态，已有引用的处理由后端约束。 */
async function toggleTag(tag) { await act(async () => { await api(`/tags/${tag.id}`, { method: 'PUT', body: { name: tag.name, enabled: !tag.enabled } }); await refresh() }) }
/** 读取当前引用数量，展示确认后删除标签及当前关联。 */
async function deleteTag(tag) {
  const refs = await api('/browse/jobs?'+new URLSearchParams({page:1,size:1,tagId:tag.id})).catch(e => { error.value = e.message; return null })
  if (!refs || !await confirmDialog.value.ask({ title: '删除标签', name: tag.name, description: `将解除 ${refs.total} 个 Job 的当前关联，历史标签保留。`, danger: true, button: '确认删除' })) return
  await act(async () => { await api(`/tags/${tag.id}`, { method: 'DELETE' }); await refresh() })
}
/** 读取标签引用的 Job 并打开可搜索弹窗。 */
async function loadReferences(page=1){const result=await api('/browse/jobs?'+new URLSearchParams({page,size:20,tagId:refsTag.value,search:refSearch.value}));refsPage.value=page;refsTotal.value=result.total;tagRefs.value=result.items}
async function showReferences(tag) { await act(async () => { refsTag.value=tag.id;referenceName.value=tag.name;refSearch.value='';await loadReferences();refsDialog.value.showModal() }) }
watch(refSearch,()=>{clearTimeout(browseTimer);browseTimer=setTimeout(()=>loadReferences().catch(e=>error.value=e.message),300)})
/** 仅请求本地演示失败重试样例，并转到回填记录。 */
async function createRetryExample() { await act(async () => { const op = await api('/demo/backfill-retry-example', { method: 'POST' }); rf.search = ''; rf.job = ''; rf.tag = ''; navigate('backfillRuns'); rf.status = ''; rf.start = recentStart(); rf.end = ''; await refresh(); notice.value = `已创建本地失败重试演示，请求 ${op.id}，展开日期明细即可操作。` }) }
/** 核对单个操作结果并替换列表中的对应记录，不重新提交 SQL。 */
async function reloadOperation(op) { await loadRecord(op) }
/** 判断该操作是否仍允许停止后续下发。 */
function canStop(op) { return ['BACKFILL', 'TASK_RETRY'].includes(op.type) && !op.payload.example && !op.payload.stopRequested && ['RUNNING', 'QUEUED'].includes(op.status) }
/** 只有含失败日期的可重试回填请求才开放重试入口。 */
function canRetry(op) { return op.type === 'BACKFILL' && !op.payload.example && ['FAILED', 'STOPPED'].includes(op.status) && ((details(op).counts?.FAILED || 0)>0 || op.payload.steps?.some(step => step.status === 'FAILED')) }
/** 提交停止请求，实际停止范围由操作类型决定。 */
async function stopOperation(op) { await opAction(op, 'stop') }
/** 调用操作进度管理接口，再刷新页面记录。 */
async function opAction(op, action) { await act(async () => { await api(`/operations/${op.id}/${action}`, { method: 'POST' }); await refresh() }) }
/** 加载会话及初始业务数据；未登录时跳转平台登录页。 */
function openDemoView() {
  const page = location.hash === '#trial' ? 'catalog' : location.hash.slice(1)
  if (page === 'tables' && session.value) navigate(page)
  if (session.value?.mode === 'demo' && [...metricViews, 'custom', 'schedule'].includes(page)) navigate(page)
}
async function init() {
  loading.value = true
  error.value = ''
  try {
    session.value = await loadSession()
    querySql.value = session.value.sampleSql
    await refresh()
    openDemoView()
  } catch (e) {
    if (e.status === 401) { window.location.assign('/login.html'); return }
    error.value = e.message
  } finally { loading.value = false }
}

/** 回填记录每 10 秒加载进度，其他页面保留原有刷新频率。 */
function startProgressPolling() {
  clearInterval(timer)
  let lastListRefresh = Date.now()
  timer = setInterval(async () => {
    if (pollInProgress) return
    const section = view.value
    const recordPage = ['releases', 'runs', 'backfillRuns', 'audit'].includes(section)
    const active = recordPage ? operations.value.filter(o =>
      ['RUNNING','QUEUED','PENDING','PENDING_CONFIRMATION'].includes(o.status)) : []
    const trackRecords = active.length > 0
    if (!Object.keys(jobActions).length && !trackRecords) return
    pollInProgress = true
    try {
      await pollJobActions()
      if (trackRecords) {
        const before = active.map(row => row.status)
        await Promise.all(active.map(loadRecord))
        // Keep row progress live without recounting an unchanged history every 1.5 seconds.
        const changed = active.some((row, i) => before[i] !== row.status)
        if (section === view.value && (changed || Date.now() - lastListRefresh >= 15000)) {
          lastListRefresh = Date.now()
          await refresh()
        }
      }
    } catch (e) { error.value = e.message }
    finally { pollInProgress = false }
  }, view.value === 'backfillRuns' ? 10000 : 1500)
}
watch(view, next => {
  if (timer) startProgressPolling()
  if (!metadataLoaded && ['editor', 'query'].includes(next)) {
    loadTables().catch(e => { if (view.value === 'editor') error.value = e.message })
  }
})
/** 组件挂载后加载初始数据，并按需要建立进度跟踪。 */
onMounted(async () => { window.addEventListener('hashchange', openDemoView); await init(); if (!disposed) startProgressPolling() })
/** 组件销毁时清理轮询或待确认回调，避免遗留异步工作。 */
onUnmounted(() => { window.removeEventListener('hashchange', openDemoView); disposed = true; clearInterval(timer); clearTimeout(browseTimer) })
</script>

<template>
  <div>
    <PlatformShell :view="view" :titles="titles" :mode="session?.mode" @navigate="navigate">
      <main>
        <div v-if="error" class="alert error" role="alert">{{ $zh(error) }}<button @click="error = ''" aria-label="关闭错误">×</button></div>
        <div v-if="notice" class="alert" role="status">{{ $zh(notice) }}</div>
        <p v-if="loading" class="empty">正在连接平台服务…</p>
        <section v-else-if="!session" class="panel pad"><h1>后端尚未连接</h1><p>请确认后端服务已经启动。</p><button @click="init">重新连接</button></section>
        <template v-else>
          <TableManager v-if="view === 'tables'" :selecting="selectingTable" @back="navigate('editor')" :demo="session.mode === 'demo'" @job="startTableJob" />
          <DatasetManager v-else-if="view === 'datasets' && (session.mode === 'prod' || metadataApi)" :demo="session.mode === 'demo'" />
          <MetricDraftManager v-else-if="['metrics','catalog'].includes(view) && (session.mode === 'prod' || metadataApi)" :key="view" :directory="view==='catalog'"
            :trial-id="trialMetricId" @draft-trial="id => navigate('metrics', id)" />
          <DomainManager v-else-if="view === 'domains' && (session.mode === 'prod' || metadataApi)" />
          <MetricCenter v-else-if="session.mode === 'demo' && metricViews.includes(view)"
            :key="view" :view="view" :tags="tags" :title="titles[view]" @navigate="navigate" />
          <section v-else-if="planned[view] && !['custom', 'schedule'].includes(view)" class="panel placeholder">
            <h1>{{ $zh(titles[view]) }}</h1>
            <p>功能暂未开放</p>
          </section>
          <section v-if="view === 'overview'"><DailyOverview @runs="showJobRuns" @backfill="startBulkToday" /></section>
          <section v-if="view === 'jobs'">
            <div class="hero"><div><h1>Job 管理</h1><p>管理任务、调度与版本</p></div><div class="actions"><button :disabled="busy" @click="act(() => refresh(true))">重载</button><button class="primary" @click="openEditor()">新增 Job</button></div></div>
            <div class="panel pad filters job-filters"><label>搜索 Job<input v-model="f.search" type="search" placeholder="名称、Doris ID 或目标表"></label><label>目标表<input v-model="f.target" placeholder="库名或表名"></label><label>标签<input v-model="f.tag" list="tag-options" placeholder="输入标签"></label><label>状态<select v-model="f.status"><option value="">未删除 Job</option><option value="ALL">全部（含已删除）</option><option v-for="status in ['DRAFT','RUNNING','PAUSED','FINISHED','MISSING','DELETED']" :key="status" :value="status">{{ $zh(statusText(status)) }}</option></select></label><label>创建日期<input v-model="f.date" type="date"></label><label>排序<select v-model="f.order"><option value="desc">由新到旧</option><option value="asc">由旧到新</option></select></label></div>
            <div class="stack"><article v-for="job in filteredJobs" :key="job.id" class="panel pad"><div class="section-head"><h2>{{ job.name }}</h2><span v-if="jobActionState(job)" class="badge status-running" role="status">{{ $zh(jobActionNames[jobActionState(job).type]) }}{{ jobActionState(job).status === 'PENDING_CONFIRMATION' ? '待确认' : '处理中' }}</span><span v-else class="badge" :class="job.status === 'RUNNING' ? 'green' : 'neutral'">{{ $zh(statusText(job.status)) }}</span></div><div class="tags"><span v-for="tag in job.tags" :key="tag.id" class="badge violet">{{ tag.name }}</span></div><p v-if="job.description" class="job-description">{{ job.description }}</p><dl class="facts"><div><dt>{{ job.status === 'DELETED' ? '任务状态' : job.version ? '生效版本' : '发布状态' }}</dt><dd>{{ job.status === 'DELETED' ? '已删除' : job.version ? 'v' + job.version : '未发布（草稿）' }}</dd></div><div><dt>调度</dt><dd>{{ $zh(scheduleText(currentVersion(job)?.definition.schedule)) }}</dd></div><div><dt>目标表</dt><dd><code>{{ job.target }}</code></dd></div><div><dt>创建时间</dt><dd>{{ time(job.createdAt) }}</dd></div></dl><div class="actions"><button :disabled="!!jobActionState(job) || job.status === 'DELETED'" @click="openEditor(job)">编辑</button><button :disabled="busy || !!jobActionState(job) || !job.version || job.status === 'DELETED'" @click="previewManualRun(job)">立即执行</button><button :disabled="!!jobActionState(job) || !job.version || job.status === 'DELETED'" @click="selectBackfill(job)">回填</button><button @click="openHistory(job)">版本历史</button><button @click="rf.job = job.id; navigate('runs')">运行记录</button><button v-if="job.status === 'RUNNING'" :disabled="busy || !!jobActionState(job)" @click="jobAction(job, 'PAUSE')">暂停</button><button v-if="job.status === 'PAUSED'" :disabled="busy || !!jobActionState(job)" @click="jobAction(job, 'RESUME')">恢复</button><button v-if="job.status !== 'DELETED'" class="danger" :disabled="busy || !!jobActionState(job)" @click="jobAction(job, 'DELETE')">{{ job.version ? '删除' : '删除草稿' }}</button></div><details><summary>Doris 原生信息</summary><p>Name：{{ job.nativeName || '—' }} · ID：{{ job.nativeId || '—' }}</p><button v-if="!currentVersion(job)?.ddl" @click="api('/browse/job-config/'+job.id).then(j=>job.versions=j.versions)">加载原生 SQL</button><pre v-if="currentVersion(job)?.ddl">{{ currentVersion(job)?.ddl }}</pre></details></article><p v-if="!filteredJobs.length" class="panel empty">没有符合条件的 Job。</p></div>
          </section>

          <section v-if="view === 'editor'">
            <div class="hero"><div><h1>{{ draft.rollbackFrom ? '回滚历史版本' : draft.jobId ? '编辑 Job' : '新增 Job' }}</h1><p>填写配置 → 验证 → 试跑 → 确认 → 发布</p></div><button @click="navigate('jobs')">返回列表</button></div>
            <p v-if="draft.rollbackFrom" class="alert">从 v{{ draft.rollbackFrom }} 恢复配置，发布后创建新版本。已写入的业务数据不会撤销，请检查历史调度时间。</p>
            <div class="stack"><div class="panel pad"><div class="fields"><label><span class="required-mark">自定义 Job 名称</span><input aria-required="true" v-model="draft.name" maxlength="256" placeholder="例如：每日汇总任务"></label><label>编写方式<select v-model="draft.mode"><option value="TEMPLATE">使用模板</option><option value="FULL_SQL">完整 CREATE JOB SQL</option></select></label><label for="job-target"><span class="target-caption required-mark">目标表 <button aria-label="选表 / 建表" v-if="session.mode==='prod'" class="link" type="button" @click.prevent="navigate('tables')">选表 / 建表</button></span><input aria-required="true" id="job-target" v-model="draft.target" list="tables" placeholder="搜索 Doris 现有表"></label><label><span class="required-mark">业务日期字段</span><input aria-required="true" v-model="draft.dateColumn" list="columns"></label></div><datalist id="tables"><option v-for="table in tables" :key="table.name" :value="table.name" /></datalist><datalist id="columns"><option v-for="column in tables.find(t => t.name === draft.target)?.columns || []" :key="column" :value="column" /></datalist><button class="spaced" :disabled="busy" @click="act(loadTables)">重载表列表</button></div>
              <div class="panel pad"><label>任务备注（可选）<textarea v-model="draft.description" rows="3" maxlength="2000" placeholder="说明任务用途、数据口径或注意事项" /></label><div v-if="draft.jobId" class="actions spaced"><button :disabled="busy || draft.description === savedDescription" @click="saveJobDescription">保存任务备注</button><span class="muted">仅修改备注可直接保存，无需发布。</span></div><p v-else class="muted">备注随验证保存，可留空，最多 2000 字。</p></div>
              <div v-if="draft.mode === 'TEMPLATE'" class="panel pad"><h2>调度设置</h2><div class="fields spaced"><label>调度类型<select v-model="draft.schedule.type"><option value="EVERY">周期执行 EVERY</option><option value="AT">一次执行 AT</option></select></label><template v-if="draft.schedule.type === 'EVERY'"><label><span class="required-mark">间隔</span><input aria-required="true" v-model.number="draft.schedule.interval" type="number" min="1"></label><label>时间单位<select v-model="draft.schedule.unit"><option value="WEEK">周</option><option value="DAY">天</option><option value="HOUR">小时</option><option value="MINUTE">分钟</option></select></label><label>开始时间（可选）<input v-model="draft.schedule.starts" type="datetime-local" step="1"></label><label>结束时间（可选）<input v-model="draft.schedule.ends" type="datetime-local" step="1"></label></template><label v-else><span class="required-mark">执行时间</span><input aria-required="true" v-model="draft.schedule.at" type="datetime-local" step="1"></label></div><p class="muted">Asia/Shanghai；未指定开始时间时，验证会生成首次执行时间并展示在 SQL 预览中。</p><label><span class="required-mark">计算 SQL</span><textarea aria-required="true" v-model="draft.computeSql" rows="8" spellcheck="false" /></label></div>
              <div v-else class="panel pad"><label><span class="required-mark">完整 Job SQL</span><textarea aria-required="true" v-model="draft.nativeSql" rows="12" spellcheck="false" placeholder="CREATE JOB ... ON SCHEDULE ... DO INSERT INTO 库.表 SELECT ..." /></label><p class="muted">平台保留原始 SQL，并在验证后展示实际发布语句。暂不支持的语法会明确提示。</p></div>
              <div class="panel pad"><label>任务标签（可选，可多选）<input v-model="tagPick" type="search" placeholder="输入文字搜索并添加标签"></label><div v-if="tagChoices.length" class="tag-choices"><button v-for="tag in tagChoices" :key="tag.id" @click="draft.tagIds.push(tag.id); tagPick = ''">＋ {{ tag.name }}</button></div><div class="tags spaced"><button v-for="tag in selectedTags" :key="tag.id" class="tag" @click="removeTag(tag.id)">{{ tag.name }}{{ tag.enabled ? '' : '（已停用）' }} ×</button></div><div v-if="draft.jobId" class="actions spaced"><button :disabled="busy || !jobTagChanged" @click="saveJobTags">保存任务标签</button><span class="muted">仅修改标签可直接保存，无需发布。</span></div><label class="spaced">发布备注（可选）<textarea v-model="draft.publishNote" rows="2" maxlength="2000" placeholder="说明本次发布或回滚原因" /></label><div class="actions spaced"><button class="primary" :disabled="busy" @click="validate">{{ busy ? '处理中…' : '验证' }}</button><button :disabled="busy || !validation" @click="trialRun">试跑查询</button><button class="primary" :disabled="busy || !confirmed || !trial?.result || !validation" @click="publish">发布</button></div><p role="status" class="muted">{{ $zh(editorMessage) }}</p><pre v-if="validation">{{ validation.ddl }}</pre><div v-if="trial?.result"><h2>试跑结果</h2><p class="muted">只执行 SELECT，不创建 Job 或写入业务表。</p><ResultTable :result="trial.result" /><label class="check"><input v-model="confirmed" type="checkbox">我已核对查询结果，确认发布此版本</label></div></div>
            </div>
          </section>

          <section v-if="view === 'query'"><div class="hero"><div><h1>SQL 查询</h1><p>只读自助查询 · Asia/Shanghai</p></div></div><SqlWorkspace v-model="querySql" :databases="databases" :tables="tables" :busy="queryBusy" :query="query" :error="queryError" :metadata-busy="metadataBusy" :metadata-error="metadataError" @run="executeQuery" @cancel="cancelQuery" @reload="act(loadTables)" /></section>

          <section v-if="view === 'backfill'"><BackfillWorkspace :jobs="jobs" :mode="session.mode" :initial-job-ids="backfillLaunch.jobIds" :select-all="backfillLaunch.selectAll" :use-today="backfillLaunch.useToday" @submitted="backfillsSubmitted" /></section>

          <section v-if="view === 'history'"><div class="hero"><div><h1>{{ history?.name }} · 版本历史</h1><p>回滚恢复配置，历史数据需另行回填</p></div><button @click="navigate('jobs')">返回列表</button></div><div class="stack"><article v-for="version in historyItems" :key="version.id" class="panel pad"><div class="section-head"><h2>v{{ version.version }}{{ version.version === history.version ? ' · 当前生效' : '' }}</h2><button v-if="version.version !== history.version && history.status !== 'DELETED'" @click="rollbackVersion(version)">回滚至此配置</button></div><p class="muted">{{ time(version.created_at) }} · {{ version.note || '无备注' }}</p><div class="tags"><span v-for="tag in (version.tags || [])" :key="tag.id" class="badge violet">{{ tag.name }}</span></div><button @click="api('/browse/version/'+version.id).then(v=>version.ddl=v.ddl)">查看版本 SQL</button><pre v-if="version.ddl">{{ version.ddl }}</pre></article><p v-if="!publishedVersions(history).length" class="panel empty">暂无已发布版本。</p></div></section>

          <section v-if="view === 'releases'"><div class="hero"><div><h1>发布记录</h1><p>查询版本发布和历史回滚结果 · UTC+8 · 时间倒序</p></div></div><div class="panel pad filters"><label>搜索发布信息<input v-model="releaseFilter.search" type="search" placeholder="Job、目标表、版本或备注"></label><label>标签<input v-model="releaseFilter.tag" list="tag-options"></label><label>开始时间（UTC+8）<input v-model="releaseFilter.start" type="datetime-local" step="60"></label><label>结束时间（包含该分钟）<input v-model="releaseFilter.end" type="datetime-local" step="60"></label><label>状态<select v-model="releaseFilter.status"><option value="">全部状态</option><option v-for="s in ['SUCCEEDED','FAILED','PENDING_CONFIRMATION','RUNNING','QUEUED']" :key="s" :value="s">{{ $zh(statusText(s)) }}</option></select></label></div><p v-if="rangeError" role="alert" class="error">{{ $zh(rangeError) }}</p><div class="stack"><article v-for="op in releases" :key="op.id" class="panel pad"><div class="section-head"><h2>{{ op.name }} · {{ op.version ? 'v' + op.version : '未生成正式版本' }}</h2><span class="badge" :class="op.status === 'SUCCEEDED' ? 'green' : 'neutral'">{{ $zh(statusText(op.status)) }}</span></div><p class="muted">{{ op.target }} · {{ time(op.createdAt) }} · 请求 {{ op.id }}</p><p v-if="op.payload.rollbackFrom">回滚来源：v{{ op.payload.rollbackFrom }}</p><div class="tags"><span v-for="tag in op.tags" :key="tag.id" class="badge violet">{{ tag.name }}</span></div><p v-if="op.payload.publishNote">发布备注：{{ op.payload.publishNote }}</p><p v-if="op.error" class="error">{{ op.error }}</p><details @toggle="openRecord($event, op)"><summary>版本 SQL</summary><p v-if="op.loading" class="muted" role="status">正在加载详情…</p><p v-if="op.detailError" class="error" role="alert">{{ op.detailError }} <button :disabled="op.loading" @click="loadRecord(op)">重试加载</button></p><template v-if="op.loaded"><pre>{{ op.payload.ddl }}</pre></template></details><div class="actions spaced"><button @click="openHistory({id:op.jobId})">版本历史</button><button v-if="op.status === 'PENDING_CONFIRMATION'" :disabled="busy" @click="opAction(op, 'reconcile')">确认远端结果</button></div></article><p v-if="!releases.length" class="panel empty">没有符合条件的发布记录。</p></div></section>

          <section v-if="['runs', 'backfillRuns', 'audit'].includes(view)"><div class="hero"><div><h1>{{ $zh(titles[view]) }}</h1><p>{{ $zh(recordDescription) }} · 时间倒序</p></div><div class="actions"><button v-if="view === 'backfillRuns'" :disabled="busy" @click="startBulkToday">批量回填本日任务</button><button v-if="session.mode === 'demo' && view === 'backfillRuns'" :disabled="busy" @click="createRetryExample">创建失败重试演示</button><button :disabled="busy" @click="act(() => refresh(true))">加载</button></div></div><div class="panel pad filters record-filters"><label>搜索<input v-model="rf.search" type="search" placeholder="Job 名称或目标表"></label><RemoteJobSelect v-model="rf.job" /><label>标签<input v-model="rf.tag" list="tag-options"></label><label>类型<select v-model="rf.type"><option value="">全部类型</option><option v-for="(label, type) in recordTypes" :key="type" :value="type">{{ $zh(label) }}</option></select></label><label>执行结果<select v-model="rf.status"><option value="">全部结果</option><option v-for="s in ['SUCCEEDED','FAILED','PENDING_CONFIRMATION','RUNNING','QUEUED','STOPPED']" :key="s" :value="s">{{ $zh(statusText(s)) }}</option></select></label><label>开始时间（UTC+8）<input v-model="rf.start" type="datetime-local" step="60"></label><label>结束时间（包含该分钟）<input v-model="rf.end" type="datetime-local" step="60"></label></div><p v-if="rangeError" role="alert" class="error">{{ $zh(rangeError) }}</p><div class="stack"><article v-for="op in runRows" :key="op.id" class="panel pad"><div class="section-head"><h2>{{ op.name }} · {{ op.type === 'DELETE' && op.payload.draftOnly ? '删除草稿' : recordTypes[op.type] }}</h2><span class="badge" :class="statusColor(displayStatus(op))">{{ $zh(statusText(displayStatus(op))) }}</span></div><p class="muted">{{ op.target }} · {{ time(op.createdAt) }} · {{ op.version ? 'v' + op.version + ' · ' : '' }}请求 {{ op.id }}</p><p v-if="op.type === 'DELETE'" class="muted">{{ op.payload.draftOnly ? '删除的是尚未发布的平台草稿，未调用 Doris；历史配置保留。' : '删除的是 Doris Job 调度，不删除业务表、数据或平台历史版本。' }}</p><p v-if="op.type === 'TAG_UPDATE'" class="muted">仅更新平台标签，未修改 Doris 调度。</p><p v-if="op.payload.example" class="muted">示例数据，非真实 Doris 执行记录</p><p v-if="op.payload.demoRetryExample" class="muted">可操作的本地演示：已准备两个失败日期，重试仅写入本地示例库，不连接 Doris。展开下方日期明细即可单独或批量重试。</p><div class="tags"><span v-for="tag in op.tags" :key="tag.id" class="badge violet">{{ tag.name }}</span></div><p v-if="op.error" class="error">{{ op.error }}</p><details v-if="op.type === 'BACKFILL'" @toggle="openRecord($event, op)"><summary>日期明细与完整执行日志</summary><p v-if="op.loading" class="muted" role="status">正在加载详情…</p><p v-if="op.detailError" class="error" role="alert">{{ op.detailError }} <button :disabled="op.loading" @click="loadRecord(op)">重试加载</button></p><template v-if="op.loaded"><div class="actions spaced"><button :disabled="busy" @click="reloadOperation(op)">重载</button></div><details v-if="op.payload.tableCreates?.length"><summary>测试表准备 SQL</summary><pre>{{ op.payload.tableCreates.join('\n') }}</pre></details><p v-if="op.payload.groupId" class="muted">多 Job 回填批次：{{ op.payload.groupId }}</p><p v-if="op.payload.backfill" class="muted">{{ op.payload.backfill.mode === 'BATCH' ? `每批 ${op.payload.backfill.batchSize || 10} 天` : '按日顺序执行' }}<span v-if="op.payload.stopRequested"> · 已停止后续下发，已下发日期按 Doris 结果更新</span></p><p v-if="op.payload.refreshError" class="error">{{ op.payload.refreshError }}</p><p v-if="op.payload.resumeError" class="error">调度恢复失败：{{ op.payload.resumeError }}</p><p class="muted">{{ countSteps(op) }}</p><div v-if="canRetry(op)" class="actions spaced"><button :disabled="busy" @click="selectFailedDates(op)">选择本页失败日期</button><button class="primary" :disabled="busy || !retrySelection(op).dates.length" @click="retryBackfillDates(op, retrySelection(op).dates)">批量重试（{{ retrySelection(op).dates.length }}）</button><button :disabled="busy || !retrySelection(op).dates.length" @click="retrySelection(op).dates = []">清空选择</button></div><div class="fields"><label>执行状态<select v-model="details(op).status" @change="loadDates(op)"><option value="">全部状态</option><option v-for="s in ['SUCCEEDED','FAILED','RUNNING','QUEUED','STOPPED']" :key="s" :value="s">{{ $zh(statusText(s)) }}</option></select></label><label>搜索调度／业务日期<input v-model="details(op).date" @change="loadDates(op)" type="search" placeholder="例如 2026-11、11-18"></label></div><div class="stack"><div v-for="step in matchingSteps(op)" :key="step.date" class="step panel pad"><div class="section-head"><h3>{{ step.date }}</h3><span class="badge" :class="statusColor(step.status)">{{ $zh(statusText(step.status)) }}</span></div><div v-if="step.status === 'FAILED' && !op.payload.example" class="actions spaced"><label class="check"><input v-model="retrySelection(op).dates" type="checkbox" :value="step.date" :disabled="busy || !canRetry(op)" :aria-label="`选择重试 ${step.date}`">选择此日期</label><button :disabled="busy || !canRetry(op)" @click="retryBackfillDates(op, [step.date])">重试这一天</button></div><p class="muted">分区 {{ step.partition }} · Label {{ step.label }} · 尝试 {{ step.attempt }}</p><details :open="step.status === 'FAILED'"><summary>{{ step.error ? '完整失败日志与 SQL' : '实际提交 SQL' }}</summary><pre v-if="step.error">{{ step.error }}
错误码：{{ step.errorCode ?? '未提供' }}
SQLState：{{ step.sqlState || '未提供' }}
完成时间：{{ time(step.finishedAt) }}
请求 ID：{{ op.id }} · Job：{{ op.name }} · 来源版本：v{{ op.version }}</pre><pre>{{ step.sql }}</pre></details></div><p v-if="!matchingSteps(op).length" class="empty">没有匹配的业务日期。</p><PageControls v-if="!op.payload.example && !op.payload.demoRetryExample" :page="details(op).page" :total="details(op).total" :busy="busy" @change="page=>loadDates(op,page)" /></div></template></details><details v-if="op.type === 'MANUAL_RUN'" @toggle="openRecord($event, op)"><summary>立即执行 SQL 与返回信息</summary><p v-if="op.loading" class="muted" role="status">正在加载详情…</p><p v-if="op.detailError" class="error" role="alert">{{ op.detailError }} <button :disabled="op.loading" @click="loadRecord(op)">重试加载</button></p><template v-if="op.loaded"><p class="muted">Label：{{ op.payload.label }}</p><p v-if="op.payload.errorCode != null || op.payload.sqlState" class="error">错误码：{{ op.payload.errorCode ?? '未提供' }} · SQLState：{{ op.payload.sqlState || '未提供' }}</p><p v-if="op.payload.nextStatusCheckAt" class="muted">下次核对重跑状态：{{ time(op.payload.nextStatusCheckAt) }}（每 5 分钟）</p><p v-if="op.payload.refreshError" class="error">状态更新失败：{{ op.payload.refreshError }}</p><p v-if="op.payload.resumeError" class="error">原调度恢复失败：{{ op.payload.resumeError }}</p><pre>{{ op.payload.sql }}</pre><button :disabled="busy" @click="reloadOperation(op)">加载执行结果</button></template></details><details v-if="op.type === 'TASK_RETRY'" @toggle="openRecord($event, op)"><summary>自动重跑明细</summary><p v-if="op.loading" class="muted" role="status">正在加载详情…</p><p v-if="op.detailError" class="error" role="alert">{{ op.detailError }} <button :disabled="op.loading" @click="loadRecord(op)">重试加载</button></p><template v-if="op.loaded"><p class="muted">原 Job ID：{{ op.payload.sourceNativeId }} · 原 Task ID：{{ op.payload.sourceTaskId }} · 最多重跑 {{ op.payload.maxAttempts }} 次 · 间隔 {{ op.payload.delaySeconds }} 秒</p><p v-if="op.status === 'QUEUED'" class="muted">下次重跑：{{ time(op.payload.nextRetryAt) }}</p><p v-if="op.payload.stopRequested" class="muted">已停止后续自动重跑，已提交的重跑按 Doris 结果更新。</p><p v-if="op.payload.nextStatusCheckAt" class="muted">下次核对重跑状态：{{ time(op.payload.nextStatusCheckAt) }}（每 5 分钟）</p><p v-if="op.payload.refreshError" class="error">状态更新失败：{{ op.payload.refreshError }}</p><p v-if="op.payload.resumeError" class="error">原调度恢复失败：{{ op.payload.resumeError }}</p><button :disabled="busy" @click="reloadOperation(op)">重载</button><div v-for="attempt in op.payload.attempts" :key="attempt.number" class="step panel pad spaced"><div class="section-head"><h3>第 {{ attempt.number }} 次重跑</h3><span class="badge neutral">{{ $zh(statusText(attempt.status)) }}</span></div><p class="muted">Doris Job：{{ attempt.name }} · ID：{{ attempt.nativeId || '获取中' }}</p><p v-if="attempt.error" class="error">{{ attempt.error }}</p><pre>{{ attempt.ddl }}</pre><details><summary>Doris 原始执行结果</summary><pre>{{ JSON.stringify(attempt.nativeFields, null, 2) }}</pre></details></div></template></details><details v-if="op.type === 'TASK' || op.payload.nativeFields" @toggle="openRecord($event, op)"><summary>Doris 原始记录</summary><p v-if="op.loading" class="muted" role="status">正在加载详情…</p><p v-if="op.detailError" class="error" role="alert">{{ op.detailError }} <button :disabled="op.loading" @click="loadRecord(op)">重试加载</button></p><template v-if="op.loaded"><pre>{{ JSON.stringify(op.payload.nativeFields, null, 2) }}</pre></template></details><details v-if="['PAUSE','RESUME','DELETE','TAG_UPDATE','DESCRIPTION_UPDATE'].includes(op.type)" @toggle="openRecord($event, op)"><summary>操作详情</summary><p v-if="op.loading" class="muted" role="status">正在加载详情…</p><p v-if="op.detailError" class="error" role="alert">{{ op.detailError }} <button :disabled="op.loading" @click="loadRecord(op)">重试加载</button></p><pre v-if="op.loaded">{{ JSON.stringify(op.payload, null, 2) }}</pre></details><div class="actions spaced"><button v-if="canStop(op)" class="danger" :disabled="busy" @click="stopOperation(op)">{{ op.type === 'TASK_RETRY' ? '停止自动重跑' : '停止后续下发' }}</button><button v-if="canRetry(op)" :disabled="busy" @click="opAction(op, 'retry')">重试全部失败日期</button><button v-if="op.status === 'PENDING_CONFIRMATION' && op.type !== 'BACKFILL'" :disabled="busy" @click="opAction(op, 'reconcile')">确认远端结果</button></div></article><p v-if="!runRows.length" class="panel empty">没有符合条件的执行记录。</p></div></section>

          <section v-if="view === 'tags'">
            <div class="hero"><div><h1>标签管理</h1>
              <p>通用标签可用于 Job 和指标。停用或缩小范围后，已有引用仍保留。</p>
            </div></div>
            <div class="panel pad">
              <form class="tag-create" @submit.prevent="saveTag(null)">
                <label><span class="required-mark">标签名称</span><input aria-required="true" v-model="newTag" maxlength="40" placeholder="输入新的文字标签"></label>
                <label>适用范围<select v-model="newScope" aria-label="新增标签适用范围">
                  <option v-for="(label, value) in tagScopes" :value="value">{{ $zh(label) }}</option>
                </select></label>
                <button class="primary" :disabled="busy || !newTag.trim()">新增标签</button>
              </form>
              <div class="fields spaced">
                <label>搜索标签<input v-model="tagSearch" type="search" placeholder="输入标签名称"></label>
                <label>筛选范围<select v-model="scopeFilter"><option value="">全部范围</option>
                  <option v-for="(label, value) in tagScopes" :value="value">{{ $zh(label) }}</option>
                </select></label>
              </div>
              <div class="stack spaced">
                <article v-for="tag in filteredTags" :key="tag.id" class="panel pad">
                  <div class="tag-row">
                    <label><span class="required-mark">标签名称</span><input aria-required="true" v-model="tagEdits[tag.id]" maxlength="40"></label>
                    <label>适用范围<select v-model="scopeEdits[tag.id]">
                      <option v-for="(label, value) in tagScopes" :value="value">{{ $zh(label) }}</option>
                    </select></label>
                    <span class="badge neutral">{{ tag.enabled ? '使用中' : '已停用' }}</span>
                  </div>
                  <div class="actions spaced">
                    <button :disabled="busy" @click="saveTag(tag)">保存修改</button>
                    <button :disabled="busy" @click="toggleTag(tag)">{{ tag.enabled ? '停用' : '启用' }}</button>
                    <button class="danger" :disabled="busy || tag.metricCount > 0" @click="deleteTag(tag)">删除</button>
                    <button :disabled="busy" @click="showReferences(tag)">查看引用 Job</button>
                    <span class="muted">{{ tag.jobCount }} 个 Job · {{ tag.metricCount }} 个指标</span>
                    <span v-if="tag.metricCount" class="muted">删除前请先解除指标引用</span>
                  </div>
                </article>
                <p v-if="waitingForTags" class="muted">正在读取…</p>
                <p v-else-if="!filteredTags.length" class="empty">没有符合条件的标签。</p>
              </div>
            </div>
          </section>
          <PageControls v-if="['jobs','releases','runs','backfillRuns','audit','history','tags'].includes(view)" :page="paging.page" :total="paging.total" :size="paging.size" :busy="busy" @change="changePage" />
        </template>
      </main>
    </PlatformShell>
    <ConfirmDialog ref="confirmDialog" />
    <datalist id="tag-options"><option v-for="tag in tags.filter(jobTagAvailable)" :key="tag.id" :value="tag.name" /></datalist>
    <dialog ref="runDialog" aria-labelledby="manual-run-title" @cancel="busy && $event.preventDefault()">
      <template v-if="manualPreview"><div class="section-head"><h2 id="manual-run-title">立即执行 · 核对 SQL</h2><button :disabled="busy" @click="runDialog.close()">取消</button></div>
      <p>{{ manualPreview.name }} · v{{ manualPreview.version }} · <code>{{ manualPreview.target }}</code></p>
      <p class="muted">确认后直接向 Doris 提交以下 INSERT SQL，会写入目标表。原调度运行时会临时暂停并在本次执行结果确认后恢复；已有 Task 运行时拒绝提交。此次执行不增加版本。</p>
      <pre>{{ manualPreview.sql }}</pre><p class="muted">时间按 UTC+8；CURRENT_DATE、NOW 等按实际执行时计算。预览有效至 {{ time(manualPreview.expiresAt) }}。</p>
      <label class="check"><input v-model="manualConfirmed" type="checkbox" :disabled="busy">我已核对 SQL，确认立即写入目标表</label>
      <p v-if="manualRunError" role="alert" class="error">{{ $zh(manualRunError) }}</p>
      <div class="actions spaced"><button :disabled="busy" @click="runDialog.close()">返回</button><button class="primary" :disabled="busy || !manualConfirmed" @click="submitManualRun">{{ busy ? '提交中…' : '确认执行' }}</button></div></template>
    </dialog>
    <dialog ref="refsDialog" aria-labelledby="ref-title"><div class="section-head"><h2 id="ref-title">{{ referenceName }} · 引用 Job</h2><button @click="refsDialog.close()">关闭</button></div><label>搜索引用 Job<input v-model="refSearch" type="search" placeholder="Job 名称或目标表"></label><div class="stack"><article v-for="job in refMatches" :key="job.id" class="panel pad"><h3>{{ job.name }}</h3><p class="muted">{{ job.target }} · v{{ job.version }} · {{ $zh(statusText(job.status)) }}</p><div class="actions"><button @click="refsDialog.close(); openEditor(job)">编辑 Job</button><button @click="refsDialog.close(); rf.job = job.id; navigate('runs')">查看运行记录</button></div></article><p v-if="!refMatches.length" class="empty">暂无匹配的引用 Job。</p></div><PageControls :page="refsPage" :total="refsTotal" :busy="busy" @change="loadReferences" /></dialog>
  </div>
</template>
