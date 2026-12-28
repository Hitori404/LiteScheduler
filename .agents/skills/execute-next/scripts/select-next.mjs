// Node.js 18+ · 只读。仅调用 git remote get-url 和 gh api graphql，不执行 Issue 中的内容。
import { spawnSync } from 'node:child_process';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

function check(value, reason) { if (!value) throw new Error(reason); }
const norm = s => s.toLowerCase();
const isNumber = n => Number.isInteger(n) && n > 0 && n <= 2147483647;
const flags = ['pending-approval', 'blocked', 'rejected', 'needs-info', 'wontfix', 'ready-for-human'];
const labels = i => connection(i.labels, '标签').map(l => norm(l.name));
function prs(i) {
  const links = connection(i.prs,'关联 PR');
  check(links.every(p=>isNumber(p.number) && ['OPEN','CLOSED','MERGED'].includes(p.state)), '无法核对关联 PR');
  return links;
}
const local = (i, repo) => norm(i.repository.nameWithOwner) === norm(repo);
function connection(c, what) {
  check(c?.pageInfo?.hasNextPage === false && Array.isArray(c.nodes) &&
    c.nodes.every(Boolean) && c.nodes.length === c.totalCount,
    what + '读取不完整、超出单页或权限不足，请人工核对');
  return c.nodes;
}
function sameRepoIssue(i, repo) {
  check(isNumber(i.number) && local(i, repo) && ['OPEN', 'CLOSED'].includes(i.state),
    '发现跨仓库或不可识别的 Issue，请人工检查');
}
const info = `
  number state stateReason repository { nameWithOwner }
  prs: closedByPullRequestsReferences(first: 50, includeClosedPrs: true) {
    totalCount pageInfo { hasNextPage }
    nodes { number state mergedAt baseRefName repository { nameWithOwner } }
  }`;
const summary = `
  ${info}
  labels(first: 100) { totalCount pageInfo { hasNextPage } nodes { name } }
  lastEditedAt subIssuesSummary { total }`;
const parentFields = `
  ${summary}
  subIssues(first: 100) { totalCount pageInfo { hasNextPage } nodes { ${summary} } }`;
const childFields = `
  ${summary} title body
  parent { number repository { nameWithOwner } }
  issueDependenciesSummary { totalBlockedBy }
  blockedBy(first: 100) { totalCount pageInfo { hasNextPage } nodes { ${info} } }
  timelineItems(last: 100, itemTypes: [LABELED_EVENT, UNLABELED_EVENT, RENAMED_TITLE_EVENT,
    REOPENED_EVENT, BLOCKED_BY_ADDED_EVENT, BLOCKED_BY_REMOVED_EVENT, PARENT_ISSUE_ADDED_EVENT]) {
    pageInfo { hasPreviousPage }
    nodes {
      __typename
      ... on LabeledEvent { id createdAt label { name } actor { __typename login } }
      ... on UnlabeledEvent { createdAt label { name } }
      ... on RenamedTitleEvent { createdAt }
      ... on ReopenedEvent { createdAt }
      ... on BlockedByAddedEvent { createdAt }
      ... on BlockedByRemovedEvent { createdAt }
      ... on ParentIssueAddedEvent { createdAt }
    }
  }`;

function command(bin, args, input) {
  const r = spawnSync(bin, args, { input, encoding: 'utf8', timeout: 45000,
    maxBuffer: 16 * 1024 * 1024, windowsHide: true, shell: false });
  if (r.error || r.status !== 0) {
    // Remote URLs and diagnostics may contain credentials. Do not echo them.
    throw new Error(bin === 'git' ? '无法读取 origin，请检查 Git 仓库及远端' :
      'GitHub 查询失败，请检查 gh auth status、网络、仓库权限与 GraphQL 字段支持');
  }
  return r.stdout.trim();
}
function origin(push) {
  const url = command('git', ['remote','get-url', ...(push ? ['--push'] : []),'--all','origin']);
  const m = /^(?:https:\/\/github\.com\/|git@github\.com:|ssh:\/\/git@github\.com\/)([\w.-]+\/[\w.-]+?)\/*$/i.exec(url);
  check(m, '需要单一且可识别的 github.com origin，禁止猜测目标仓库');
  return m[1].replace(/\.git$/i,'');
}
function fetchIssue(repo, number, fields) {
  const [owner, name] = repo.split('/');
  const query = `query ExecuteNext($owner:String!, $name:String!, $n:Int!) {
    viewer { login }
    repository(owner:$owner, name:$name) {
      nameWithOwner defaultBranchRef { name }
      issue(number:$n) { ${fields} }
    }
  }`;
  const r = JSON.parse(command('gh',['api','--hostname','github.com','graphql','--input','-'],
    JSON.stringify({ query, variables: { owner, name, n:number } })));
  const d = r.data, v = d?.repository;
  check(!r.errors?.length && d?.viewer?.login && v?.defaultBranchRef?.name &&
    norm(v.nameWithOwner) === norm(repo) && v.issue?.number === number,
    'GitHub 信息缺失、仓库不符或父编号并非 Issue');
  return { viewer:d.viewer.login, repo:v.nameWithOwner, base:v.defaultBranchRef.name, issue:v.issue };
}
function recentEvent(events, label) {
  return [...events].reverse().find(e => e.label && norm(e.label.name) === label);
}
function userAdded(e, allow) {
  return e?.__typename === 'LabeledEvent' && e.actor?.__typename === 'User' &&
    allow.some(a => norm(a) === norm(e.actor.login));
}
function mergedEvidence(b, repo, base) {
  const links = prs(b);
  const done = links.filter(p => p.state === 'MERGED' && p.mergedAt && p.baseRefName === base && local(p, repo));
  if (b.state !== 'CLOSED' || b.stateReason !== 'COMPLETED' ||
      links.some(p => p.state === 'OPEN') || done.length !== 1) return null;
  return done[0].number;
}
function inspect(c, ctx, verify) {
  const { repo, base, viewer, issue:parent } = ctx;
  sameRepoIssue(c,repo);
  check(c.subIssuesSummary?.total===0 && c.parent?.number === parent.number && local(c.parent,repo), '父子关系已变更');
  const ls = labels(c);
  if (c.state !== 'OPEN' || !ls.includes('approved') || flags.some(f=>ls.includes(f)) ||
      ls.includes('in-review') || ls.includes('in-progress') !== !!verify || prs(c).length)
    return '审批、执行状态或关联 PR 已变化';
  const events = c.timelineItems?.nodes;
  check(Array.isArray(events) && events.every(e=>e && Number.isFinite(Date.parse(e.createdAt))),
    '缺少审批事件或时间');
  const e = recentEvent(events,'approved');
  const allow = (process.env.EXECUTE_NEXT_APPROVERS ?? viewer).split(',').map(a=>a.trim()).filter(Boolean);
  if (!userAdded(e,allow) || !e.id) return '未核实 approved 的授权账号或缺少近期审批记录';
  if (verify && !userAdded(recentEvent(events,'in-progress'),[viewer])) return '无法确认领取人';
  const edits = [parent.lastEditedAt,c.lastEditedAt,
    ...events.filter(x=>!['LabeledEvent','UnlabeledEvent'].includes(x.__typename)).map(x=>x.createdAt)];
  if (edits.some(t=>t!==null && !(Date.parse(t)<Date.parse(e.createdAt))))
    return '审批时或审批后需求、父子关系或依赖变化，需人工重新审批';
  const deps = connection(c.blockedBy,'前置依赖');
  check(c.issueDependenciesSummary?.totalBlockedBy === deps.length, '依赖汇总与明细不一致');
  // Recognize common Matt Markdown fallback headings. Never treat a text-only edge as verified.
  const text = (c.body ?? '').replace(/[*_]/g,'');
  const section = /^(?:#{1,6}\s*)?(?:Blocked by|Depends on|前置依赖|依赖关系|阻塞依赖|依赖)[：: \t]*(.*(?:\n(?!#{1,6}\s).*)*)/gim;
  const numbers = [];
  for (const hit of text.matchAll(section)) {
    for (const ref of hit[1].matchAll(/(?:#|\/issues\/)([1-9]\d*)/g)) numbers.push(Number(ref[1]));
  }
  if (numbers.some(n=>!deps.some(b=>b.number===n))) return '正文有未登记的依赖，需核对 GitHub 阻塞关系';
  const evidence = [];
  for (const b of deps) {
    sameRepoIssue(b,repo);
    const pr = mergedEvidence(b, repo, base);
    if (!pr) return '#' + b.number + ' 未同时满足已完成和有明确的默认分支合并记录';
    evidence.push({issue:b.number,mergedPR:pr});
  }
  return { number:c.number, title:c.title, approver:e.actor.login, approvedAt:e.createdAt,
    approvalEvent:e.id, deps:evidence.sort((a,b)=>a.issue-b.issue), branch:'issue/'+c.number };
}
export function select(ctx, readChild, verify = null) {
  const { issue:p, repo, base, viewer } = ctx;
  sameRepoIssue(p,repo);
  const result = {status:'STOP',repo,base,viewer,parent:p.number,skipped:[]};
  const stop = reason => ({...result,reason});
  const ls = labels(p);
  if (p.state !== 'OPEN' || flags.some(f=>ls.includes(f))) return stop('父任务未开放或仍有待确认状态');
  if (prs(p).some(pr=>pr.state==='OPEN')) return stop('父任务已有未合并 PR');
  const all = connection(p.subIssues,'直接子任务').slice().sort((a,b)=>a.number-b.number);
  check(p.subIssuesSummary?.total===all.length && new Set(all.map(i=>i.number)).size===all.length,
    '子任务不完整或重复');
  if (!all.length) return stop('未找到 GitHub 原生子任务');
  for (const i of all) {
    sameRepoIssue(i,repo);
    const l = labels(i), open = prs(i).find(pr=>pr.state==='OPEN');
    if (open) return stop('#'+i.number+' 已有关联 PR #'+open.number+'，先审查该 PR');
    if (i.state==='OPEN' && (l.includes('in-review') || (l.includes('in-progress') && i.number!==verify)))
      return stop('#'+i.number+' 正在开发或等待审查');
  }
  for (const i of all) {
    if (verify && verify!==i.number) continue;
    const l = labels(i);
    let reason;
    if (i.state!=='OPEN') reason = '已关闭';
    else if (!l.includes('approved') || flags.some(f=>l.includes(f))) reason = '未获子任务审批或存在阻塞标签';
    else if (i.subIssuesSummary?.total!==0) reason = '包含更下级任务，请单独核对';
    else if (prs(i).length) reason = '已有关联 PR 历史，请人工确认';
    else {
      const detail = readChild(i.number);
      check(detail?.number===i.number,'子任务编号不匹配');
      const found = inspect(detail,ctx,verify);
      if (typeof found !== 'string') return {...result,status:verify?'VERIFIED':'READY',selected:found};
      reason = found;
    }
    result.skipped.push({number:i.number,reason});
  }
  return stop(verify?'原任务不再符合执行条件':'没有可执行的子任务');
}
export function run(argv) {
  check((argv.length===1 || (argv.length===3 && argv[1]==='--verify')) &&
    [argv[0],...(argv.length===3?[argv[2]]:[])].every(s=>/^[1-9]\d*$/.test(s) && isNumber(Number(s))),
    '用法：node select-next.mjs 父编号 [--verify 已领取的子编号]');
  const repo = origin(false);
  check(norm(repo)===norm(origin(true)),'origin 拉取和推送的目标不一致');
  const ctx = fetchIssue(repo,Number(argv[0]),parentFields);
  return select(ctx, n=>{
    const next = fetchIssue(repo,n,childFields);
    check(next.viewer===ctx.viewer && next.base===ctx.base,'账号或默认分支已改变');
    return next.issue;
  }, argv[2]?Number(argv[2]):null);
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try { console.log(JSON.stringify(run(process.argv.slice(2)),null,2)); }
  catch(e) { console.error(JSON.stringify({status:'ERROR',reason:e instanceof SyntaxError?'无法解析 GitHub 返回值':e.message})); process.exitCode=2; }
}
