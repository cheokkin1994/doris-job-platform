<script setup>
import { ref,watch,onUnmounted } from 'vue'
import { api } from '../api'
import PageControls from './PageControls.vue'
const props=defineProps({modelValue:String})
const emit=defineEmits(['update:modelValue'])
const query=ref(''),choices=ref([]),page=ref(1),total=ref(0),open=ref(false),error=ref('')
let timer,generation=0
onUnmounted(()=>clearTimeout(timer))
async function search(number=1){const current=++generation;try{const result=await api('/browse/jobs?'+new URLSearchParams({page:number,size:20,search:query.value,status:'ALL'}));if(current!==generation)return;choices.value=result.items;page.value=number;total.value=result.total;error.value=''}catch(e){error.value=e.message}}
function input(){emit('update:modelValue','');open.value=true;clearTimeout(timer);timer=setTimeout(()=>search(),250)}
function choose(job){emit('update:modelValue',String(job.id));query.value=job.name;open.value=false}
watch(()=>props.modelValue,value=>{if(!value && !open.value)query.value='';else if(value && !query.value)query.value='Job '+value},{immediate:true})
</script>
<template><div><label>任务<input v-model="query" placeholder="搜索任务名称或目标表" @input="input" @focus="open=true;search()"></label><div v-if="open" class="panel pad spaced"><button @click="emit('update:modelValue','');query='';open=false">全部任务</button><button v-for="job in choices" :key="job.id" class="spaced" @click="choose(job)">{{ job.name }} · {{ job.target }}</button><p v-if="error" class="error">{{ error }}</p><PageControls :page="page" :total="total" @change="search" /><button class="spaced" @click="open=false">收起</button></div></div></template>
