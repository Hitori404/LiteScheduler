export const statuses = { PREPARING: '准备中', READY: '可用', FAILED: '准备失败' }

export interface ProgramResource {
  resourceId: string
  fileName: string
  entryPoint: string
  sizeBytes: number
  status: keyof typeof statuses
  failureReason: string | null
}

export interface ResourcePage {
  items: (ProgramResource & { createdAt: string })[]
  total: number
  page: number
  size: number
}

export function fileSize(bytes: number) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KiB'
  return (bytes / (1024 * 1024)).toFixed(1) + ' MiB'
}
