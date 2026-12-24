import { getToken, removeToken } from '@/utils/auth'
import { saveAs } from 'file-saver'

const root = import.meta.env.VITE_APP_BASE_API + '/bid/v1/projects'
const wait = ms => new Promise(resolve => setTimeout(resolve, ms))

function headers() {
  return { Authorization: 'Bearer ' + getToken() }
}

export function query(params) {
  const args = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== '' && value != null) args.set(key, value)
  }
  return '?' + args
}

// 单次操作内复用同一幂等键。版本冲突必须由用户核对后重新提交。
export async function request(path = '', body, method = body == null ? 'GET' : 'POST') {
  const options = { method, headers: headers(), cache: 'no-store' }
  if (body != null) {
    if (!path.endsWith('/search')) {
      options.headers['Idempotency-Key'] = Array.from(crypto.getRandomValues(new Uint8Array(16)),
        byte => byte.toString(16).padStart(2, '0')).join('')
    }
    if (body instanceof FormData) options.body = body
    else {
      options.headers['Content-Type'] = 'application/json'
      options.body = JSON.stringify(body)
    }
  }
  for (let attempt = 0; ; attempt++) {
    let response
    try {
      response = await fetch(root + path, { ...options, signal: AbortSignal.timeout(60000) })
    } catch {
      if (!attempt && getToken() && options.headers.Authorization === headers().Authorization) {
        await wait(800)
        continue
      }
      throw new Error('连接中断，请先核对最新记录再操作。')
    }
    if (!attempt && [429, 503].includes(response.status)) {
      await wait(Math.min(10, Number(response.headers.get('Retry-After')) || 3) * 1000)
      continue
    }
    if (response.ok && path.endsWith('/file') && response.headers.get('Content-Disposition')?.includes('attachment')) {
      saveAs(await response.blob(), '技术应答-' + path.split('/').at(-2) + '.xlsx')
      return
    }
    const result = await response.json().catch(() => ({}))
    if (response.status === 401 || result.code === 401) {
      if (options.headers.Authorization === headers().Authorization) {
        removeToken()
        location.reload()
      }
      throw new Error('登录已过期，请重新登录。')
    }
    if (!response.ok || result.code !== 200) {
      const error = new Error(result.msg || '请求失败，请检查服务状态。')
      error.details = result.data
      throw error
    }
    return result.data
  }
}

// 原生 EventSource 不能设置 Authorization，使用 fetch 读取，断流后续传一次。
export async function events(path, signal, update) {
  let cursor = '0'
  for (let attempt = 0; attempt < 2 && !signal.aborted; attempt++) {
    try {
      const res = await fetch(root + path + '/events', {
        headers: { ...headers(), Accept: 'text/event-stream', 'Last-Event-ID': cursor },
        signal, cache: 'no-store'
      })
      if (!res.ok || !res.headers.get('content-type')?.includes('text/event-stream')) return
      const reader = res.body.pipeThrough(new TextDecoderStream()).getReader()
      let buffer = ''
      try {
        while (!signal.aborted) {
          const { value, done } = await reader.read()
          if (done) break
          const blocks = (buffer + value).replaceAll('\r\n', '\n').split('\n\n')
          buffer = blocks.pop()
          for (const block of blocks) {
            const payload = block.match(/^data:(.*)$/m)
            if (!payload) continue
            update(JSON.parse(payload[1]))
            cursor = block.match(/^id:\s*(\d+)/m)?.[1] || cursor
            if (/^event:\s*complete/m.test(block)) return
          }
        }
      } finally { await reader.cancel().catch(() => {}) }
    } catch {
      if (signal.aborted) return
    }
    await wait(500)
  }
}
