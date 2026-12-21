export const cronFields = [
  { name: '秒', min: 0, max: 59 },
  { name: '分', min: 0, max: 59 },
  { name: '时', min: 0, max: 23 },
  { name: '日', min: 1, max: 31 },
  { name: '月', min: 1, max: 12 },
  { name: '星期', min: 0, max: 7 },
]

const weekdays = '日一二三四五六日'
const aliases = [
  'JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC'.split(' '),
  'SUN MON TUE WED THU FRI SAT'.split(' '),
]
const fallback = '暂无法生成中文说明，保存时由服务端校验'

function readable(field: string, index: number) {
  const unit = cronFields[index].name
  const label = (n: string) => index === 5 ? '周' + weekdays[Number(n)] : n + unit
  return field.split(',').map(item => {
    const [range, step] = item.split('/')
    const [start, end] = range.split('-')
    if (range === '*') return step ? '每 ' + step + ' ' + (index === 1 ? '分钟' : unit) : '每' + unit
    const span = label(start) + (end ? '至' + label(end) : '')
    return step ? span + '（步长 ' + step + '）' : span
  }).join('、')
}

function describe(fields: string[]) {
  const [s, m, h, day, month, week] = fields
  const calendar = [
    month === '*' ? '' : readable(month, 4),
    day === '*' ? '' : readable(day, 3),
    week === '*' ? '' : '每' + readable(week, 5),
  ].filter(Boolean).join(' · ')
  const date = calendar || '每天'
  if ([s, m, h].every(v => /^\d+$/.test(v))) {
    const clock = [h, m, ...(Number(s) ? [s] : [])].map(v => v.padStart(2, '0')).join(':')
    return date + ' ' + clock + ' 触发'
  }
  if (h === '*' && /^\d+$/.test(s) && /^\*(\/\d+)?$/.test(m)) {
    return (calendar ? calendar + ' ' : '') + (m === '*' ? '每分钟' : readable(m, 1))
      + '的第 ' + s + ' 秒触发' + (m === '*' ? '' : '一次')
  }
  if (h === '*' && m === '*' && /^\*(\/\d+)?$/.test(s)) {
    return (calendar ? calendar + ' ' : '') + readable(s, 0) + '触发'
  }
  return [date, readable(h, 2), readable(m, 1), readable(s, 0)].join(' · ') + ' 触发'
}

export function inspectCron(expression: string): { description: string, error?: string } {
  const invalid = (error: string) => ({ error, description: '' })
  if (!expression.trim()) return invalid('请输入 Cron 表达式')
  if ([...expression].length > 128) return invalid('Cron 表达式最多 128 个字符')
  const fields = expression.trim().toUpperCase().split(/\s+/)
  if (fields.length !== 6) return invalid('当前为 ' + fields.length + ' 段，请按秒、分、时、日、月、星期填写六段')
  let special = false
  for (const [index, { name, min, max }] of cronFields.entries()) {
    let field = fields[index]
    if (index >= 4) {
      field = field.replace(/[A-Z]{3}/g, alias => {
        const pos = aliases[index - 4].indexOf(alias)
        return pos < 0 ? alias : String(pos + min)
      })
    }
    if ((index === 3 || index === 5) && field === '?') field = '*'
    fields[index] = field
    for (const part of field.split(',')) {
      if ((index === 3 && /^(L(W|-\d+)?|\d+W)$/.test(part)) ||
          (index === 5 && /^\d+(L|#\d+)$/.test(part))) {
        special = true
        continue
      }
      const match = /^(\*|\d+)(?:-(\d+))?(?:\/(\d+))?$/.exec(part)
      if (!match || match[1] === '*' && match[2]) return invalid(name + '字段格式错误')
      const [, start, end, step] = match
      if ([start, end].some(v => Number(v) < min || Number(v) > max)) {
        return invalid(name + '字段范围为 ' + min + ' 至 ' + max)
      }
      if (step && Number(step) === 0) return invalid(name + '字段步长须为正整数')
      if (Number(start) > Number(end)) {
        if (index === 5) special = true
        else return invalid(name + '字段范围起点不能大于终点')
      }
    }
  }
  return { description: special ? fallback : describe(fields) }
}
