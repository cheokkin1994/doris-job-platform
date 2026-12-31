<script setup>
import { ref, reactive, computed, onMounted, onUnmounted, watch } from 'vue'
import PageControls from '../shared/PageControls.vue'
import { api } from '../api'
import { platformTime } from '../time'
const emit = defineEmits(['runs', 'backfill'])
/** 取得上海时区的本日日期，避免浏览器本地时区差异。 */
const today = () => new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' })
const date = ref(today()), selected = ref(''), busy = ref(false), error = ref('')
const filters = reactive({ search: '', status: '', data: '' })
/** 当前业务日的最新统计及分页明细。 */
const snapshot = ref(null), detailRows=ref([]), detailPage=ref(1), detailTotal=ref(0)
/** 读取当前快照的汇总数据，无快照时返回空对象。 */
const totals = computed(() => snapshot.value?.totals || {})
/** 计算占比；分母为空时显示缺省符号。 */
const percent = (n, total) => total ? `${(100 * Number(n || 0) / total).toFixed(1)}%` : '—'
/** 把概览运行状态转换为中文说明。 */
const status = v => ({ SUCCESS: '成功', SUCCEEDED: '成功', FAILED: '失败', RUNNING: '运行中', PENDING: '等待执行（PENDING）', QUEUED: '排队中（QUEUED）', STOPPED: '已停止', CANCELLED: '已取消', CANCELED: '已取消', NOT_RUN: '本日无记录', UNKNOWN: '未能确认' })[v] || v
/** 区分分区有数据、无数据与无法确认，避免把查询失败当作无数据。 */
const dataText = value => value === true ? '有数据' : value === false ? '无数据' : '未能确认'
/** 按任务、最新运行状态及分区数据筛选快照明细。 */
const rows = computed(() => detailRows.value)
async function loadRows(page=1){if(!selected.value)return;const result=await api(`/browse/overview/${selected.value}/jobs?`+new URLSearchParams({page,search:filters.search,status:filters.status,data:filters.data}));detailRows.value=result.items;detailPage.value=page;detailTotal.value=result.total}
async function loadSnapshot(){if(!selected.value){snapshot.value=null;detailRows.value=[];return}snapshot.value=await api('/browse/overview/'+selected.value);await loadRows()}
onUnmounted(()=>clearTimeout(filterTimer))
let filterTimer
watch(()=>JSON.stringify(filters),()=>{clearTimeout(filterTimer);filterTimer=setTimeout(()=>loadRows().catch(e=>error.value=e.message),300)})

/** 每个业务日只有一份统计，直接读取最新结果。 */
async function load() { const result=await api('/browse/overview?'+new URLSearchParams({date:date.value}));selected.value=result.items[0]?.id?String(result.items[0].id):'';await loadSnapshot() }
/** 切换业务日并维护加载与错误状态。 */
async function changeDate() { busy.value = true; error.value = ''; try { await load() } catch (e) { error.value = e.message } finally { busy.value = false } }
/** 主动重新采集并更新本日统计。 */
async function capture() { busy.value = true; error.value = ''; try { const saved = await api('/overview/refresh', { method: 'POST' }); date.value = saved.date; await load(); selected.value = saved.id } catch (e) { error.value = e.message } finally { busy.value = false } }
/** 组件挂载后加载初始数据，并按需要建立进度跟踪。 */
onMounted(async () => { await changeDate(); if (!error.value && !snapshot.value && date.value === today()) await capture() })
</script>
<template>
  <div class="hero"><div><h1>本日概览</h1><p>Job 成功与目标表分区数据独立统计 · UTC+8</p></div><div class="actions"><button :disabled="busy" @click="capture">{{ busy ? '采集中…' : '更新本日统计' }}</button><button class="primary" @click="emit('backfill')">批量回填本日任务</button></div></div>
  <p v-if="error" role="alert" class="error">{{ $zh(error) }}</p>
  <div class="panel pad fields"><label>业务日期<input v-model="date" type="date" :max="today()" :disabled="busy" @change="changeDate"></label></div>
  <p v-if="busy" class="muted">正在读取 Job 执行记录和目标表分区，查询失败会单独标为未能确认。</p>
  <template v-if="snapshot">
    <div class="overview-cards">
      <article class="panel pad"><p>Job 总数</p><strong>{{ totals.totalJobs }}</strong><small>已发布 {{ totals.publishedJobs }} · 草稿 {{ totals.draftJobs }}</small></article>
      <article class="panel pad"><p>本日成功 Job</p><strong>{{ totals.successJobs }} <span>{{ percent(totals.successJobs, totals.publishedJobs) }}</span></strong><small>占已发布 Job {{ totals.publishedJobs }} 个</small></article>
      <article class="panel pad"><p>目标表总数</p><strong>{{ totals.targetTables }}</strong><small>已发布 Job 当前正式目标表，排除测试库及 _test 表，按表名去重</small></article>
      <article class="panel pad"><p>今日分区有数据的表</p><strong>{{ totals.tablesWithTodayData }} <span>{{ percent(totals.tablesWithTodayData, totals.targetTables) }}</span></strong><small>占目标表 {{ totals.targetTables }} 张 · 未能确认 {{ totals.unknownTables }} 张</small></article>
    </div>
    <p class="muted">采集于 {{ platformTime(snapshot.capturedAt) }}。每小时自动更新，当日只保留最新统计；可按日期查看各日最后一次结果。成功按 Job 去重，统计定时运行、立即执行、Job 重跑及正式回填，以 UTC+8 的完成日期为准，测试回填不计入；有数按目标表去重，实际查询今日独立日分区是否至少有一行，空分区、测试库及 _test 表不计入。表内数据可能来自其他写入，不能仅凭有数据判断某次 Job 成功。</p>
    <p v-for="warning in snapshot.warnings" :key="warning" class="error">{{ $zh(warning) }}</p>
    <div class="panel pad fields"><label>搜索 Job / 目标表<input v-model="filters.search" type="search"></label><label>本日运行状态<select v-model="filters.status"><option value="">全部</option><option v-for="value in ['SUCCESS','FAILED','RUNNING','PENDING','QUEUED','STOPPED','CANCELLED','NOT_RUN','UNKNOWN']" :key="value" :value="value">{{ $zh(status(value)) }}</option></select></label><label>今日分区数据<select v-model="filters.data"><option value="">全部</option><option value="true">有数据</option><option value="false">无数据</option><option value="unknown">未能确认</option><option value="excluded">测试表（不参与统计）</option></select></label></div>
    <div class="panel table-scroll spaced"><table><thead><tr><th>Job / 版本</th><th>本日运行状态</th><th>最近运行时间</th><th>目标表</th><th>最新分区</th><th>今日分区数据</th><th>操作</th></tr></thead><tbody><tr v-for="row in rows" :key="row.jobId"><td>{{ row.name }} · v{{ row.version }}</td><td><span class="badge" :class="['SUCCESS', 'SUCCEEDED'].includes(row.latestStatus) ? 'green' : row.latestStatus === 'FAILED' ? 'status-failed' : row.latestStatus === 'RUNNING' ? 'status-running' : 'neutral'">{{ $zh(status(row.latestStatus)) }}</span></td><td>{{ platformTime(row.lastRunAt) }}</td><td>{{ row.target }}</td><td>{{ row.latestPartition || '—' }}</td><td>{{ row.dataExcluded ? '测试表，不参与统计' : dataText(row.hasTodayData) }}<p v-if="row.error" class="error">{{ row.error }}</p></td><td><button @click="emit('runs', row.jobId)">运行记录</button></td></tr></tbody></table><p v-if="!rows.length" class="empty">没有符合条件的已发布 Job。</p></div>
    <PageControls :page="detailPage" :total="detailTotal" :busy="busy" @change="loadRows" />
  </template>
  <p v-else-if="!busy" class="empty">该日期尚无统计结果。</p>
</template>
<style scoped>
.overview-cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:14px;margin:18px 0}.overview-cards article p{margin:0 0 13px;color:#747a92;font-size:12px}.overview-cards strong{font-size:30px;display:block;color:#383260}.overview-cards strong span{font-size:16px;color:#6655b3;margin-left:7px}.overview-cards small{display:block;color:#81869b;line-height:1.7;margin-top:9px}
</style>
