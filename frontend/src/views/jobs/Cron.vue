<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Copy, ArrowRight, CalendarClock } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { cronFields, inspectCron } from '@/utils/cron'
import CronField from './CronField.vue'

const props = defineProps<{ initial?: string }>()
const emit = defineEmits<{ apply: [string], cancel: [] }>()
const router = useRouter()
const expression = ref(props.initial ?? '0 * * * * *')
const fields = computed(() => expression.value.trim().split(/\s+/))
const invalid = computed(() => !!inspectCron(expression.value).error)
const examples = ['0 * * * * *', '0 */5 * * * *', '0 0 8 * * *', '0 30 9 * * MON-FRI']

async function copy() {
  try {
    await navigator.clipboard.writeText(expression.value.trim())
    ElMessage.success('已复制 Cron 表达式')
  } catch {
    ElMessage.warning('无法访问剪贴板，请在输入框中手动复制')
  }
}
</script>

<template>
  <div class="page" :class="{ embedded: initial !== undefined }">
    <section class="panel">
      <header class="panel-head"><CalendarClock :size="18" /> Cron 表达式 <small class="muted">Asia/Shanghai</small></header>
      <div class="workspace">
        <CronField v-model="expression" />
        <div class="fields">
          <div v-for="(field, index) in cronFields" :key="field.name">
            <small>{{ field.name }}</small>
            <code>{{ fields[index] || '—' }}</code>
            <small class="muted">{{ field.min }} – {{ field.max }}</small>
          </div>
        </div>
        <p class="muted">* 表示任意值，/ 指定步长，- 表示范围，逗号分隔多个值。星期的 0 和 7 均为周日。下次触发时间以保存结果为准。</p>
        <div class="toolbar">
          <el-button v-if="initial !== undefined" @click="emit('cancel')">取消</el-button>
          <el-button :icon="Copy" :disabled="invalid" @click="copy">复制</el-button>
          <el-button v-if="initial !== undefined" type="primary" :disabled="invalid" @click="emit('apply', expression)">应用</el-button>
          <el-button v-else type="primary" :disabled="invalid" @click="router.push({path:'/jobs',query:{cron:expression}})">带入新建任务</el-button>
        </div>
      </div>
    </section>
    <section class="panel">
      <header class="panel-head">常见示例 <small class="muted">点击填入</small></header>
      <button v-for="sample in examples" :key="sample" class="example" type="button" @click="expression = sample">
        <code>{{ sample }}</code>
        <span>{{ inspectCron(sample).description }}</span>
        <ArrowRight :size="16" />
      </button>
    </section>
  </div>
</template>

<style scoped>
.workspace { padding: 20px }
.panel-head { display: flex; align-items: center; gap: 10px }
.panel-head small { margin-left: auto; font-weight: normal }
.fields { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(115px,30%),1fr)); gap: 8px; margin-top: 20px }
.fields > div { display: grid; gap: 7px; text-align: center; padding: 12px 0; border: 1px solid var(--line); border-radius: 5px }
.fields code { font-size: 18px; overflow-wrap: anywhere }
code { color: var(--accent) }
p { margin: 14px 0 22px; font-size: 13px; line-height: 1.8 }
.example { width: 100%; padding: 17px 20px; display: flex; text-align: left; color: inherit; align-items: center; gap: 12px; flex-wrap: wrap; border: 0; border-top: 1px solid var(--line); background: transparent; font: inherit; cursor: pointer }
.example:hover { background: #7eabff0e }
.example code { width: 35%; min-width: 180px }
.example svg { margin-left: auto; color: var(--muted) }
.embedded .fields { grid-template-columns: repeat(3,1fr) }
.embedded .example { padding: 12px; gap: 6px }
</style>
