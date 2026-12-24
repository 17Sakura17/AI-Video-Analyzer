import {load,read,metrics,mean,questions} from './metrics.mjs'
import {writeFileSync,existsSync} from 'node:fs'
import assert from 'node:assert/strict'
const lines=[]
const add=(...s)=>lines.push(...s,'')
function table(headers,rows) {
  const row=a=>'|'+a.join('|')+'|'
  add(row(headers),row(headers.map(()=>'---')),...rows.map(row))
}
const sum=a=>a.reduce((x,y)=>x+y,0)
const pct=x=>(100*x).toFixed(2)+'%'
const num=x=>x.toFixed(2)
function change(a,b){
  const fmt=x=>(x>0?'+':'')+num(x)
  return fmt(100*(b-a))+' / '+(a?fmt(100*(b/a-1))+'%':'—')
}
const calls=read('results/calls.jsonl').trim().split(/\r?\n/).map(x=>JSON.parse(x))
const starts=calls.filter(c=>c.event==='start'), ends=calls.filter(c=>c.event==='end')
const nChat=starts.filter(x=>x.kind==='chat').length
const sealed=load('complete')
assert.equal(nChat,sealed.chat)
assert.equal(starts.length-nChat,sealed.embedding)
assert.ok(nChat<=100)
assert.deepEqual(starts.map(c=>c.id).sort(),ends.map(c=>c.id).sort())
for(const c of ends) assert.ok(existsSync('results/cache/'+c.id+'.json.gz'))
const usage=(rows,k='total_tokens')=>sum(rows.map(c=>c.usage[k]??0))
const callsOf=(task,kind='chat')=>ends.filter(c=>c.kind===kind&&c.task===task)
const dev={...metrics('baseline'),...metrics('tune')}, test=metrics('test')
const frozen=JSON.parse(read('freeze.json'))
for(const g of frozen.ablation) assert.ok(dev[g]&&test[g])
for(const q of questions) assert.ok(frozen[q.id.startsWith('T')?'test':'dev'].includes(+q.video))
const labels=['Recall@3','MRR@3','Hit@3','Recall@5','MRR@5','Hit@5']
const nn=[1,2,3],videos=[1,2,3,4]
const avg=(o,g)=>o[g].avg
const data=questions.map(q=>{
  const source=load('sources-'+q.video)
  return {...q,evidence:q.gold.map(k=>source[k])}
})
writeFileSync('dataset.json',JSON.stringify(data,null,2)+'\n')
add('# 第六阶段评测报告 · 2026-12-15',
'基线 acb7881。使用项目的 BGE-M3 和 DeepSeek-V4.1-Flash，关闭思考。原始材料、命令、评分口径和限制见 [实验说明](README.md)。',
'## 检索结果',
'每行 20 题。D 为开发，T 为独立测试。按题宏平均，MRR 也显示为百分数。C 为原语义基线，B2、C2 使用冻结后的双字匹配。')
table(['集','组',...labels],[[dev,'D'],[test,'T']].flatMap(([o,set])=>Object.keys(o).map(g=>[set,g,...avg(o,g).map(pct)])))
add('下表各格为绝对百分点变化 / 相对变化。A 到 B 包括来源路由、配额、词法与融合排序的联合影响。B 到 C 包含边界改变引起的摘要、向量及块数变化。')
table(['集','变化',...labels],[[dev,'D'],[test,'T']].flatMap(([o,set])=>
  [['A','B'],['B','C'],['B','B2'],['C','C2'],['B2','C2']].map(([a,b])=>[set,a+' → '+b,...avg(o,a).map((v,i)=>change(v,avg(o,b)[i]))])))
add('开发集 C 的多个片段同分，中文问题整句几乎无法匹配原句。仅调一轮，用连续双字替换整句词项，不改切分参数、来源权重、模型或召回上限。两套数据上同策略配对的检索指标均改善，语义切分相对固定切分没有稳定优势。测试后不改参数。')
const csv=[['id','group','gold','order',...labels,'rankNs']]
for(const phase of ['baseline','tune','test']){
  const values=metrics(phase)
  for(const t of load(phase)){
    const r=values[t.group].rows.find(x=>x.id===t.id)
    csv.push([r.id,t.group,r.gold.join(' '),r.order.join(' '),...r.values,t.nanos])
  }
}
writeFileSync('retrieval.csv',csv.map(r=>r.join(',')).join('\n')+'\n')
add('详见 [逐题结果](retrieval.csv)。C2 未完整找回的测试题如下。')
table(['问题','标准','前五条','Recall@3','Recall@5'],test.C2.rows.filter(r=>r.values[0]<1).map(r=>[r.id,r.gold.join(' '),r.order.join(' '),pct(r.values[0]),pct(r.values[3])]))
add('## 知识库问答',
'测试集预选 10 题，Top 5，答案与引用见 results/T*-组名.json，评分理由见同名 -judge.json。通过需四项各 ≥4。请求耗时从本地排序至返回回答，剔除 Judge 和预先完成的向量化。相同输入复用响应，时延只取有真实生成请求的样本。')
const grade=n=>load(n+'-judge')
const scores=names=>[0,1,2,3].map(i=>mean(names.map(n=>grade(n).scores[i])))
const pass=n=>grade(n).scores.every(v=>v>=4)
const agent=questions.filter(q=>q.agent)
assert.equal(agent.length,10)
const groups=['C','C2'].map(g=>agent.map(q=>q.id+'-'+g))
table(['组','准确','相关','完整','忠实','均分','通过率','失败','真实生成数','均时 ms'],groups.map((names,i)=>{
  const paid=names.filter(n=>callsOf(n).length)
  return [i?'C2':'C',...scores(names).map(num),mean(scores(names)).toFixed(3),pct(names.filter(pass).length/names.length),
    names.filter(n=>!pass(n)).join('、'),paid.length,num(mean(paid.map(n=>load(n).responseMs)))]
}))
const quality=groups.map(g=>mean(scores(g))), passes=groups.map(g=>g.filter(pass).length/10)
add('均分变化 '+num(quality[1]-quality[0])+' 分，相对 '+pct(quality[1]/quality[0]-1)+'。通过率变化为 '+change(...passes)+'。')
const paired=agent.filter(q=>callsOf(q.id+'-C2').length)
table(['两组均实调的同题子集','题数','平均回答 ms','平均生成请求 Token','平均输出 Token'],['C','C2'].map(g=>{
  const ids=paired.map(q=>q.id+'-'+g)
  const rows=ids.flatMap(n=>callsOf(n))
  return [g,ids.length,num(mean(ids.map(n=>load(n).responseMs))),num(usage(rows)/ids.length),num(usage(rows,'completion_tokens')/ids.length)]
}))
add('重复响应不作为快速生成计入。每题均只需一次生成，匹配子集耗时与输出长度还受模型采样和服务波动影响。')
table(['题','原始四分','调优四分','复用相同生成'],agent.map(({id})=>[id,...['C','C2'].map(g=>grade(id+'-'+g).scores.join(' / ')),callsOf(id+'-C2').length?'否':'是']))
add('T01 原回答说中了滤网，却引日照与翻土。T09 原检索漏掉株距与支撑，T20 漏掉银幕调整。T18 两组都错引评论为简介，且“提前半小时”的参照时间有歧义，原标注按开场前半小时理解，保留该题。T14 裁判在无关字段返回引用列表，放宽该字段解析后从缓存继续，分数未改。')
add('## 三视频观点对照',
'两组固定相同 6 个 ASR 窗口。下表的核心覆盖、归属、共性与冲突采用 [逐项复核](review.json)，每道 3 个视频要点。归属看已表达的核心方向是否对应正确视频，遗漏不计入该分母。其他错误仍列于复核记录。耗时包括业务推理和校验，调用数不含外部评分。')
const review=JSON.parse(read('review.json'))
const strategies=['stuff','map'].map(g=>nn.map(i=>'M'+i+'-'+g))
assert.equal(Object.keys(review).length,6)
table(['策略','核心覆盖','归属准确','共同判断','分歧判断','发布','平均 ms','总推理次数'],strategies.map(names=>{
  const checks=names.map(n=>review[n]), outputs=names.map(load)
  return [names[0].split('-')[1],pct(mean(checks.flatMap(c=>c.covered))),pct(mean(checks.flatMap(c=>c.attribution))),
    pct(mean(checks.map(c=>+c.common))),pct(mean(checks.map(c=>+c.conflict))),outputs.filter(o=>o.answer).length+'/3',
    num(mean(outputs.map(o=>o.responseMs))),sum(outputs.map(o=>o.calls))]
}))
table(['案例','耗时 ms','调用','覆盖','归属正确/有表达','共性','分歧','Judge 四分','Judge 覆盖/归属/共性/分歧'],Object.keys(review).map(n=>{
  const o=load(n), r=review[n], j=o.answer?grade(n):null
  return [n,o.responseMs,o.calls,sum(r.covered)+'/3',sum(r.attribution)+'/'+r.attribution.length,
   +r.common,+r.conflict,j?j.scores.join(' '):'未发布',j?[sum(j.covered)+'/3',j.attributed+'/'+j.claims,+j.common,+j.conflict].join(' · '):'无']
}))
add('Judge 对 M1、M3 的 Stuff 成品误报无回答，M2 的 Stuff 前后矛盾也未判出。保留原判，不能用这些分数宣称策略胜负。M1 Map 仅发布 2/5 段，M2 两轮校验均拒绝发布，按失败计入覆盖及通过率。M3 Map 把“不划讨论角”读反。')
table(['策略','有评分样本','Judge 有评分均分','严格通过/全部'],strategies.map(names=>{
 const scored=names.filter(n=>load(n).answer)
 return [names[0].split('-')[1],scored.length,num(mean(scores(scored))),scored.filter(pass).length+'/3']
}))
add('## 工程实验',
'三道问题分别复用同一 Planner 的输出。并行三线程先跑，再独立串行实测。每行每种模式均真实请求三次，不做压力测试。')
const serial=nn.map(i=>load('M'+i+'-serial').ms), parallel=nn.map(i=>load('M'+i+'-map').parallelMs)
table(['题','串行 ms','并行 ms','减少 ms','降幅'],nn.map((i,j)=>['M'+i,serial[j],parallel[j],serial[j]-parallel[j],pct(1-parallel[j]/serial[j])]))
add('平均 '+num(mean(serial))+' → '+num(mean(parallel))+' ms，减少 '+num(mean(serial)-mean(parallel))+' ms（'+pct(1-mean(parallel)/mean(serial))+'）。服务波动、顺序、供应商前缀缓存均可能干扰。')
const indices=videos.flatMap(id=>['FIXED','SEMANTIC'].map(s=>{
  const name='index-'+id+'-'+s, o=load(name), r=load('reuse-'+id+'-'+s)
  return [id,s,o.report.endsMs.map(x=>x/60000).join(' '),o.chunks.length,o.report.elapsedMs,o.buildMs,
    o.summaryRequests,callsOf(name).length,callsOf(name,'embedding').length,num(r.ns/1e6),r.calls]
}))
table(['视频','策略','结束分钟','块数','切分 ms','建块 ms','逻辑摘要','真实摘要','真实 BGE','复用 ms','复用 LLM'],indices)
const byStrategy=i=>['FIXED','SEMANTIC'].map(s=>mean(indices.filter(r=>r[1]===s).map(r=>r[i])))
const [fix,sem]=byStrategy(4)
add('平均切分 '+num(fix)+' → '+num(sem)+' ms，增加 '+num(sem-fix)+' ms（'+pct(sem/fix-1)+'）。建块含切分、摘要与向量，排除解析和远端存储。视频 1、2 各复用一份相同摘要和块向量，不能把建块耗时差归于切分。复用实测为生产 resolveChunks 读取模拟检查点并从内存 JSON 反序列化，8 次均无模型请求，不含真实数据库时延。')
const dup=load('duplicates')
add('幂等模拟使用 LibraryAnalysisService.submit 和内存替身。'+dup.submitNs.length+' 次提交，入队 '+dup.enqueued+' 次，扣配额 '+dup.quota+' 次。首个 '+num(dup.submitNs[0]/1e6)+' ms，后续平均 '+num(mean(dup.submitNs.slice(1))/1e6)+' ms。无并发竞争，含首次类加载。历史真实降级、测试范围见实验说明。')
add('## 事实核查',
'真实低成本 Planner 与 Critic，模拟搜索及抓取，原文见 facts.txt。链接和连续摘录只对本地夹具验证，真实联网请求为零。')
table(['例','标准','结论','引用匹配','Search','Fetch','LLM','ms'],nn.map(i=>{
 const f=load('F'+i)
 return ['F'+i,f.expected,f.report.findings[0]?.status,+f.citation,f.search,f.fetch,f.calls,f.ms]
}))
add('## 成本账本',
'请求发送前预占，统计供应商响应 usage。累计 '+nChat+'/100 次真实 LLM，'+(starts.length-nChat)+' 次 Embedding。请求时长求和包含并行重叠。')
const phases=['baseline','test','agent','compare','fact','serial']
const judges=ends.filter(c=>c.task.endsWith('-judge'))
add('其中 Judge 实调 '+judges.length+' 次，合计 '+usage(judges)+' Token，已计入下表。用量来自 API，不等于扣费金额。')
function costRow(label,rows){
 return [label,rows.length,usage(rows,'prompt_tokens'),usage(rows,'completion_tokens'),usage(rows),usage(rows,'prompt_cache_hit_tokens'),sum(rows.map(c=>c.ms))]
}
table(['阶段','次数','输入','输出','Token 合计','前缀命中 Token','请求合计 ms'],[
 ...phases.flatMap(p=>['chat','embedding'].map(k=>costRow(p+' '+k,ends.filter(c=>c.phase===p&&c.kind===k))).filter(r=>r[1])),
 ...['chat','embedding'].map(k=>costRow(k+' 合计',ends.filter(c=>c.kind===k)))])
for(const kind of ['chat','embedding']){
 const times=ends.filter(c=>c.kind===kind).map(c=>c.ms).sort((a,b)=>a-b)
 const p=x=>times[Math.ceil(times.length*x)-1]
 add(kind+' 供应商请求 n='+times.length+'，P50 '+p(.5)+' ms，P95 '+p(.95)+' ms。混合任务的描述统计，不能当作业务 SLA。')
}
add('## 简历表述',
'搭建 40 题多源视频检索离线评测，按视频隔离 20 题测试集。在自制中文样本、同一 BGE-M3 和相同召回上限下，优化知识库查询分词，语义组 Recall@3 从 '+pct(test.C.avg[0])+' 提升至 '+pct(test.C2.avg[0])+'，MRR@3 从 '+num(test.C.avg[1])+' 提升至 '+num(test.C2.avg[1])+'，无额外模型调用。依据为上文 C 与 C2 配对结果和逐题 CSV。',
'在三道同源三视频实测中，三线程并行提取将 Map 阶段平均耗时从 '+num(mean(serial)/1000)+' 秒降至 '+num(mean(parallel)/1000)+' 秒，每题保持三次提取调用。仅指 Map 阶段，不代表整条链路或回答质量提升。')
writeFileSync('report.md',lines.join('\n'))
