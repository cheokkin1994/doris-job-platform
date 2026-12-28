import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile, writeFile, unlink } from 'node:fs/promises'
import { parse, compileScript } from '@vue/compiler-sfc'
import { effectScope } from 'vue'

// Execute the actual component state logic without a browser or backend writes.
test('screen state reads bounded pages and only loads operation details on request', async () => {
  const source=await readFile(new URL('../src/App.vue',import.meta.url),'utf8')
  const compiled=compileScript(parse(source).descriptor,{id:'pagination-test'}).content
    .replace(/^import (\w+) from ['"].*\.vue['"]$/gm,'const $1 = {}')
    .replace("from './api'","from './api.js'").replace("from './time'","from './time.js'")
  const temporary=new URL('../src/.pagination-state-probe.mjs',import.meta.url)
  const calls=[], original=globalThis.fetch
  globalThis.fetch=async (path, options={})=>{
    calls.push(path);const url=new URL(path,'http://test');const page=Number(url.searchParams.get('page')||1)
    let result
    if(url.pathname==='/api/session')result={mode:'demo',csrfHeader:'X-CSRF',csrfToken:'test'}
    else if(url.pathname==='/api/tags/options')result=[]
    else if(url.pathname==='/api/browse/jobs')result={total:25,items:Array.from({length:page===1?20:5},(_,i)=>({id:String((page-1)*20+i+1),name:'Job '+i,version:1,status:'RUNNING',tags:[],versions:[{id:'v'+((page-1)*20+i+1),number:1,publishedAt:'saved',definition:{schedule:{type:'EVERY',interval:1,unit:'DAY'}}}]}))}
    else if(url.pathname.startsWith('/api/browse/job/')){const id=url.pathname.split('/').at(-1);result={id,name:'Job '+id,version:1,status:'RUNNING',tags:[],versions:[{number:1,definition:{schedule:{type:'EVERY',interval:1,unit:'DAY'}}}]}}
    else if(url.pathname==='/api/browse/records')result={total:25,items:[{id:'1',job_id:'1',name:'Job 1',type:'PUBLISH',status:'SUCCEEDED',tags:'[]',created_at:'2026-11-30T00:00:00Z'}]}
    else if(url.pathname==='/api/browse/operation/1')result={id:'1',type:'PUBLISH',status:'SUCCEEDED',payload:{ddl:'CREATE JOB example'},tags:[]}
    else if(url.pathname.startsWith('/api/browse/versions/'))result={total:25,items:[{id:'9',version:1}]}
    else throw Error('Unexpected endpoint '+path)
    return {ok:true,json:async()=>result}
  }
  const scope=effectScope()
  try{
    await writeFile(temporary,compiled)
    const component=(await import(temporary.href+'?'+Date.now())).default
    const state=scope.run(()=>component.setup({}, {expose(){}}))
    await state.refresh();assert.equal(state.jobs.value.length,20);assert.equal(state.paging.total,25)
    state.paging.page=2;await state.refresh();assert.equal(state.jobs.value.length,5);assert.equal(state.jobs.value[0].id,'21')
    state.view.value='releases';await state.refresh();assert.equal(state.operations.value[0].loaded,false)
    assert(!calls.some(path=>path.includes('/browse/operation/')))
    const record=state.operations.value[0]
    await state.openRecord({currentTarget:{open:false}},record)
    assert(!calls.some(path=>path.includes('/browse/operation/')))
    await Promise.all([state.openRecord({currentTarget:{open:true}},record),state.openRecord({currentTarget:{open:true}},record)])
    assert.equal(record.payload.ddl,'CREATE JOB example');assert.equal(record.loading,false)
    await state.openRecord({currentTarget:{open:true}},record)
    assert.equal(calls.filter(path=>path.includes('/browse/operation/')).length,1)
    state.historyJob.value='1';state.view.value='history';await state.refresh();assert.equal(state.historyItems.value[0].id,'9')
    assert(!calls.some(path=>path.startsWith('/api/runs')||path.startsWith('/api/jobs?')))
  }finally{scope.stop();globalThis.fetch=original;await unlink(temporary).catch(()=>{})}
})

test('backfill select-all spans matching pages and preserves selection while paging', async()=>{
 const source=await readFile(new URL('../src/components/BackfillWorkspace.vue',import.meta.url),'utf8')
 const compiled=compileScript(parse(source).descriptor,{id:'backfill-test'}).content.replace(/^import (\w+) from ['"].*\.vue['"]$/gm,'const $1 = {}').replace("from '../api'","from '../api.js'").replace("from '../time'","from '../time.js'")
 const temporary=new URL('../src/components/.backfill-state-probe.mjs',import.meta.url), original=globalThis.fetch
 let count=25
 globalThis.fetch=async path=>{
  const url=new URL(path,'http://test');let result
  if(url.pathname==='/api/session')result={mode:'demo',csrfHeader:'X-CSRF',csrfToken:'test'}
  else if(url.pathname==='/api/browse/jobs'){const size=Number(url.searchParams.get('size')),page=Number(url.searchParams.get('page'));result={total:count,items:Array.from({length:Math.max(0,Math.min(size,count-(page-1)*size))},(_,i)=>({id:String((page-1)*size+i+1),name:'Job '+i,target:'dws.table'+i,version:1,status:'RUNNING',tags:[],versions:[{id:'v'+((page-1)*size+i+1),number:1,publishedAt:'saved'}]}))}}
  else if(url.pathname.startsWith('/api/browse/job/')){const id=url.pathname.split('/').at(-1);result={id,name:'Job '+id,target:'dws.table'+id,version:1,status:'RUNNING',tags:[],versions:[{id:'v'+id,number:1,publishedAt:'saved'}]}}
  else if(url.pathname.startsWith('/api/browse/versions/')){const id=url.pathname.split('/').at(-1);result={total:1,items:[{id:'v'+id,version:1}]}}
  else if(url.pathname.endsWith('/backfill-template'))result={sql:"SELECT CAST('${dt}' AS DATE)",templateMode:'SINGLE_DAY'}
  else throw Error('Unexpected endpoint '+path)
  return {ok:true,json:async()=>result}
 }
 const scope=effectScope()
 try{
  await writeFile(temporary,compiled);const component=(await import(temporary.href+'?'+Date.now())).default
  const state=scope.run(()=>component.setup({jobs:[],mode:'demo',initialJobIds:[],selectAll:false,useToday:false},{expose(){},emit(){}}))
  await state.loadChoices();assert.equal(state.filtered.value.length,20)
  await state.selectResults();assert.equal(state.chosen.value.length,25)
  await state.loadChoices(2);assert.equal(state.filtered.value.length,5);assert.equal(state.selected.value.length,25)
  count=201;await state.selectResults();assert.equal(state.error.value,'');assert.equal(state.chosen.value.length,201)
  assert.equal(state.configs['201'].loading,false);assert.ok(state.configs['201'].sql)
  assert.equal(state.pagedSelected.value.length,10)
  state.configPage.value=21;assert.equal(state.pagedSelected.value.length,1)
  assert.equal(state.selected.value.length,201)
  state.preview.value={jobs:state.selected.value.map(j=>({definition:{jobId:j.id},steps:[]}))}
  state.previewPage.value=21;assert.equal(state.pagedPreviews.value.length,1)
  assert.equal(state.preview.value.jobs.length,201)
  state.clearPreview();assert.equal(state.previewPage.value,1)
  state.form.start='2026-01-01';state.form.end='2026-12-31'
  await state.validate();assert.match(state.error.value,/10000/)
  assert.equal(state.busy.value,false)
 }finally{scope.stop();globalThis.fetch=original;await unlink(temporary).catch(()=>{})}
})
