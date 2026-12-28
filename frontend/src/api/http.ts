import axios from 'axios'
import { parse, stringify, isLosslessNumber, LosslessNumber } from 'lossless-json'

function decode(raw: unknown) {
  if (typeof raw !== 'string') return raw
  return parse(raw, (key, value) => {
    if (!isLosslessNumber(value)) return value
    if (/^(?:id|jobId|resourceId|executionId|outboxId|messageId|version|.*Cursor)$/.test(key)) return value.toString()
    return Number(value)
  })
}

function encode(body: object) {
  return stringify(body, (key, value) =>
    key === 'version' && typeof value === 'string' && /^(0|[1-9]\d*)$/.test(value)
      ? new LosslessNumber(value) : value)
}

export class ApiError extends Error {
  constructor(message: string, readonly status: number, readonly uncertain = false) {
    super(message)
  }
}

const messages: Record<number, string> = {
  0: '网络中断或请求超时', 400: '提交的参数不正确', 403: '操作被拒绝',
  404: '目标不存在或明细已清理', 409: '状态或版本冲突，请刷新确认',
  413: '请求内容超过大小上限',
  501: '当前版本暂不支持', 503: '服务未就绪'
}

export function errorText(error: unknown): string {
  return error instanceof Error ? error.message : '请求失败，请稍后重试'
}

function failure(status: number, write: boolean, raw?: unknown) {
  const uncertain = write && [0, 408, 502, 504].includes(status)
  let message = messages[status] ?? '请求失败'
  try {
    const detail = decode(raw) as { detail?: string, message?: string, uncertain?: boolean }
    message = detail?.detail || detail?.message || message
    if (detail?.uncertain) return new ApiError('结果待核对，请先刷新确认。' + message, status, true)
  } catch {
    // A gateway can return an empty or HTML error response.
  }
  return new ApiError(uncertain ? '结果待核对，请先刷新确认。' + message : message, status, uncertain)
}

async function request<T>(method: string, url: string, params?: object, signal?: AbortSignal, body?: object): Promise<T> {
  const writing = method !== 'GET'
  const file = body instanceof File
  const { data, status } = await axios.request({
    method, url, params, signal, data: body, timeout: file ? 190000 : writing ? 30000 : 12000,
    headers: body ? { 'Content-Type': file ? 'application/octet-stream' : 'application/json' } : {},
    paramsSerializer: { indexes: null },
    transformRequest: data => data == null || file ? data : encode(data),
    transformResponse: raw => raw,
    validateStatus: () => true
  }).catch(error => {
    if (axios.isCancel(error)) throw error
    throw failure(error.response?.status ?? 0, writing, error.response?.data)
  })
  if (status < 200 || status >= 300) throw failure(status, writing, data)
  if (status === 204) return undefined as T
  try {
    return decode(data) as T
  } catch {
    throw new ApiError(writing ? '结果待核对，请先刷新确认' : '服务返回的数据格式异常', status, writing)
  }
}

export function get<T>(path: string, params?: object, signal?: AbortSignal): Promise<T> {
  return request<T>('GET', path, params, signal)
}

export function write<T>(method: 'POST' | 'PUT' | 'DELETE', path: string, body?: object): Promise<T> {
  return request<T>(method, path, undefined, undefined, body)
}

export function upload<T>(path: string, file: File, requestId: string): Promise<T> {
  return request<T>('POST', path, { fileName: file.name, requestId }, undefined, file)
}
