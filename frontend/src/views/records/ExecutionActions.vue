<script setup lang="ts">
import type { Execution } from './records'
defineProps<{ row: Execution; disabled: boolean }>()
defineEmits<{ confirm: [row: Execution, action: '立即重试' | '取消重试' | '取消本次执行'] }>()
</script>

<template>
  <el-button v-if="row.status === 'RETRY_WAIT' && row.nextRetryTime && row.currentAttempt < (row.maxAttempts ?? 3)"
    link type="primary" :disabled="disabled" @click="$emit('confirm', row, '立即重试')">立即重试</el-button>
  <el-button v-if="row.status === 'RETRY_WAIT'"
    link type="danger" :disabled="disabled" @click="$emit('confirm', row, '取消重试')">取消重试</el-button>
  <el-button v-if="row.status === 'WAITING'"
    link type="danger" :disabled="disabled" @click="$emit('confirm', row, '取消本次执行')">取消本次执行</el-button>
</template>
