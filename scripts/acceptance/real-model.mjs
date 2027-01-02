// v4.0 步骤 11：用真实模型跑验收。会花模型费用。
//
//   node scripts/acceptance/real-model.mjs [--base http://localhost:8080] [--repeats 3] [--sets mall,device,policy]
//        [--replay-agent <挂着 208 知识库的智能体ID>] [--skip-perf]
//
// 后端要带 --app.features.deep-retrieval=true 启动。账号密码在终端里输入，不写进任何文件。
// 每次运行新建几个知识库和智能体（名字以「验收-」开头），跑完不自动删除。

import { mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { createInterface } from 'node:readline'

const args = process.argv.slice(2)
const opt = (name, fallback) => {
  const i = args.indexOf('--' + name)
  return i < 0 ? fallback : args[i + 1]
}
const BASE = opt('base', 'http://localhost:8080').replace(/\/$/, '')
const REPEATS = Number(opt('repeats', 3))
const SETS = opt('sets', 'mall,device,policy').split(',')
const DATA = join('src', 'test', 'resources', 'deep-retrieval')
const OUT = join('docs', 'v4-acceptance')
const stamp = new Date().toISOString().slice(0, 16).replace(/[-:T]/g, '')

const rl = createInterface({ input: process.stdin, output: process.stdout, terminal: true })
let hidden = false
const write = rl._writeToOutput.bind(rl)
rl._writeToOutput = (text) => write(hidden && !text.includes('密码') ? '' : text)
const ask = (question, secret = false) => new Promise((resolve) => {
  hidden = secret
  rl.question(question, (answer) => {
    if (secret) process.stdout.write('\n')
    hidden = false
    resolve(answer.trim())
  })
})

let cookie = ''
let csrf = ''
async function call(method, path, body, raw = false) {
  const headers = { Cookie: cookie }
  if (csrf && method !== 'GET') headers['X-CSRF-TOKEN'] = csrf
  let payload = body
  if (body && !(body instanceof FormData)) {
    headers['Content-Type'] = 'application/json'
    payload = JSON.stringify(body)
  }
  const res = await fetch(BASE + path, { method, headers, body: payload })
  const set = res.headers.getSetCookie?.() || []
  if (set.length) cookie = set.map((c) => c.split(';')[0]).join('; ')
  if (raw && res.ok) return res
  const json = await res.json().catch(() => ({}))
  if (!res.ok || json.success === false) throw new Error(`${method} ${path} 失败：${res.status} ${json.message || ''}`)
  return json.data
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const readSet = (set) => JSON.parse(readFileSync(join(DATA, set, 'questions.json'), 'utf8'))
const countQuestions = (set) => readSet(set).questions.length

async function createAgent(name, channel, knowledgeBaseIds) {
  return call('POST', '/api/agents', {
    name,
    category: '通用智能',
    systemPrompt: '只根据知识库资料回答。资料里没有就说不知道。',
    knowledgeBaseIds,
    primaryProviderId: channel.id,
    modelName: channel.defaultModel
  })
}

async function prepareSet(set, channel) {
  const kb = await call('POST', '/api/knowledge-bases', { name: `验收-${set}-${stamp}`, provider: 'SPRING_AI' })
  const dir = join(DATA, set, 'docs')
  const form = new FormData()
  for (const file of readdirSync(dir)) form.append('files', new Blob([readFileSync(join(dir, file))]), file)
  console.log(`  上传 ${set} 的资料…`)
  await call('POST', `/api/knowledge-bases/${kb.id}/documents/upload`, form)
  // 结构化条目在后台提取
  await sleep(15000)
  const agent = await createAgent(`验收-${set}-${stamp}`, channel, [kb.id])
  const cases = new FormData()
  cases.append('file', new Blob([readFileSync(join(DATA, set, 'questions.json'))]), 'questions.json')
  await call('POST', `/api/agents/${agent.id}/qa-eval/cases/import`, cases)
  return agent
}

async function runBaseline(agent, label) {
  const root = `/api/agents/${agent.id}/qa-eval/baselines`
  const started = await call('POST', root, { repeats: REPEATS })
  let report
  do {
    await sleep(15000)
    report = await call('GET', `${root}/${started.batchId}`)
    process.stdout.write(`\r  ${label}：${report.done} / ${report.total}   `)
  } while (!report.finished)
  process.stdout.write('\n')
  const csv = await call('GET', `${root}/${started.batchId}/export`, null, true)
  writeFileSync(join(OUT, `${stamp}-${label}.csv`), Buffer.from(await csv.arrayBuffer()))
  writeFileSync(join(OUT, `${stamp}-${label}.json`), JSON.stringify(report, null, 2))
  return report
}

/** 发一个问题，返回首字和总耗时 */
async function timed(agentId, message, mode) {
  const start = Date.now()
  const res = await call('POST', `/api/agents/${agentId}/messages/stream`, { message, knowledgeModeDraft: mode }, true)
  let first = null
  const decoder = new TextDecoder()
  for await (const chunk of res.body) {
    if (first === null && decoder.decode(chunk, { stream: true }).includes('event:message')) first = Date.now() - start
  }
  return { first, total: Date.now() - start }
}

const percentile = (values, p) => {
  const sorted = values.filter((v) => v != null).sort((a, b) => a - b)
  return sorted.length ? sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)] : null
}

async function performance(agent, set) {
  const questions = readSet(set).questions.slice(0, 10).map((q) => q.question)
  const rows = []
  for (const mode of ['PRE_RETRIEVE', 'VERIFIED']) {
    for (const parallel of [1, 5]) {
      const results = []
      for (let i = 0; i < questions.length; i += parallel) {
        results.push(...await Promise.all(questions.slice(i, i + parallel).map((q) => timed(agent.id, q, mode))))
      }
      const first = results.map((r) => r.first)
      const total = results.map((r) => r.total)
      rows.push(`| ${mode} | ${parallel} | ${percentile(first, 50)} | ${percentile(first, 95)} | ${percentile(total, 50)} | ${percentile(total, 95)} |`)
    }
  }
  return rows
}

/** 开发实施第 4 节：按题型把深度检索和另两种方式里最好的比 */
function judge(report) {
  const rows = []
  for (const [category, cells] of Object.entries(report.categories)) {
    const deep = cells.VERIFIED?.passRate
    const others = ['PRE_RETRIEVE', 'AGENTIC'].map((m) => cells[m]?.passRate).filter((v) => v != null)
    const best = others.length ? Math.max(...others) : null
    let verdict = '人工看'
    if (deep != null && best != null) {
      if (category === 'SIMPLE') verdict = deep >= best ? '达标' : '未达标'
      if (category === 'COMPOUND') {
        const need = best > 0.9 ? 1 - (1 - best) * 0.7 : Math.max(0.85, best + 0.1)
        verdict = deep >= need ? '达标' : '未达标'
      }
      if (['ENUM', 'MISSING', 'CONFLICT', 'ACCESS'].includes(category)) verdict = deep === 1 ? '达标' : '看逐题'
    }
    const pct = (v) => (v == null ? '—' : `${Math.round(v * 1000) / 10}%`)
    rows.push(`| ${category} | ${pct(cells.PRE_RETRIEVE?.passRate)} | ${pct(cells.AGENTIC?.passRate)} | ${pct(deep)} | ${verdict} |`)
  }
  return rows
}

async function main() {
  const username = await ask('管理员账号：')
  const password = await ask('密码：', true)
  const user = await call('POST', '/api/auth/login', { username, password })
  csrf = user.csrfToken

  const features = await call('GET', '/api/features')
  if (!features.deep_retrieval.enabled) throw new Error('深度检索开关没开，后端启动时加 --app.features.deep-retrieval=true')

  const overview = await call('GET', '/api/model-gateway')
  const channels = overview.providers.filter((p) => p.configured && p.enabled)
  channels.forEach((c, i) => console.log(`  ${i + 1}. ${c.name}（${c.defaultModel}）`))
  const channel = channels[Number(await ask('用哪个通道（序号）：')) - 1]
  if (!channel) throw new Error('没有这个通道')

  const questions = SETS.reduce((n, s) => n + countQuestions(s), 0)
  console.log(`\n共 ${questions} 道题 × 3 种方式 × ${REPEATS} 次 = ${questions * 3 * REPEATS} 次问答，每次可能调模型多次。按模型计费。`)
  if ((await ask('开始吗？输入 yes：')) !== 'yes') return

  mkdirSync(OUT, { recursive: true })
  const lines = [`# v4.0 真实模型验收 ${stamp}`, '', `通道：${channel.name}（${channel.defaultModel}），每题 ${REPEATS} 次。`, '']
  const table = (title, report) => lines.push(`## ${title}`, '', '| 题型 | 先检索 | 自主检索 | 深度检索 | 结论 |', '| --- | --- | --- | --- | --- |', ...judge(report), '')
  let first = null
  for (const set of SETS) {
    const agent = await prepareSet(set, channel)
    first ??= { agent, set }
    table(set, await runBaseline(agent, set))
  }
  const replay = opt('replay-agent')
  if (replay) {
    const cases = new FormData()
    cases.append('file', new Blob([readFileSync(join(DATA, 'replay208', 'questions.json'))]), 'questions.json')
    await call('POST', `/api/agents/${replay}/qa-eval/cases/import`, cases)
    table('208 回放', await runBaseline({ id: replay }, 'replay208'))
  } else {
    lines.push('## 208 回放', '', '没有跑（没给 --replay-agent）。', '')
  }
  if (!args.includes('--skip-perf') && first) {
    console.log('  性能测试…')
    lines.push('## 性能（毫秒）', '', '| 方式 | 并发 | 首字 P50 | 首字 P95 | 总耗时 P50 | 总耗时 P95 |', '| --- | --- | --- | --- | --- | --- |', ...await performance(first.agent, first.set), '')
  }
  const file = join(OUT, `${stamp}-report.md`)
  writeFileSync(file, lines.join('\n'))
  console.log(`\n报告：${file}`)
}

main().catch((e) => {
  console.error('\n' + e.message)
  process.exitCode = 1
}).finally(() => rl.close())
