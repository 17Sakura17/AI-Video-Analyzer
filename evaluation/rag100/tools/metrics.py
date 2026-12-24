"""Recompute macro metrics, missed-evidence diagnostics and paired resampling from recorded rankings."""
import csv, hashlib, json, random, statistics as st
from pathlib import Path
from collections import Counter, defaultdict
if not __debug__:
    raise SystemExit('Run without -O to enable the data checks.')
R = Path(__file__).resolve().parents[1]
D = R/'data'
O = R/'results'
def read(f):return json.loads(f.read_text(encoding='utf8'))
def save(f,x):f.write_text(json.dumps(x,ensure_ascii=False,indent=1)+'\n',encoding='utf8')
def to_csv(name,rows):
    with (O/name).open('w',newline='',encoding='utf-8-sig') as f:
        w=csv.DictWriter(f,fieldnames=list(rows[0]))
        w.writeheader()
        w.writerows(rows)
for fname in ['protocol.sha256','runner.sha256']:
    for line in (R/fname).read_text().splitlines():
        h,name=line.split()
        assert hashlib.sha256((R/name).read_bytes()).hexdigest()==h,name
h, name = next(line.split() for line in (R/'reference.sha256').read_text().splitlines() if line.endswith('results/run.json'))
if hashlib.sha256((R/name).read_bytes()).hexdigest()!=h:
    raise ValueError('Recorded ranking data changed')
Q={q['id']:q for q in read(D/'questions.json')}
videos=read(D/'videos.json')
S={v['id']:dict(T=v['title'],D=v['description'],**{f'C{i+1}':c for i,c in enumerate(v['comments'])},**{k+str(s['minute']):s[c] for s in v['segments'] for k,c in [('O','ocr'),('A','asr')]}) for v in videos}
assert len(Q)==100 and len(S)==20 and all(len(x)==70 for x in S.values())
for q in Q.values(): assert [S[q['video']][k] for k in q['gold']]==q['evidence']
groups=['A','B','C','B2','C2','V']
cats=list(dict.fromkeys(q['category'] for q in Q.values()))
src={'A':'ASR','O':'OCR','T':'TITLE','D':'DESCRIPTION','C':'COMMENT'}
rows=[]; trials={}; miss=Counter()
for t in read(O/'run.json'):
    k=t['id'],t['group']; assert k not in trials
    q=Q[t['id']]; gold=q['gold']; got=t['order']
    assert len(set(got))==len(got)<=5 and t['video']==q['video']
    assert all(ident in S[q['video']] for ident in got)
    assert all(src[ident[0]] in t['sources'] for ident in got)
    ranks=[i+1 for i,doc in enumerate(got) if doc in gold]
    temporal=[item for item in gold if item[0] in 'AO']
    ranges=[tuple(map(int,r.split('-'))) for r in t['chunks']]
    def contains(item): return any(a<=int(item[1:])<b for a,b in ranges)
    def why(item):
        if src[item[0]] not in t['sources']:return '来源未选中'
        if item in temporal and t['group']!='V' and not contains(item):return '未进前三块'
        return '未进前五条'
    lost={item:why(item) for item in gold if item not in got}
    if t['group']=='C2':miss.update(lost.values())
    row=dict(id=t['id'],video=q['video'],group=t['group'],category=q['category'],
             question=q['text'],answer=q['answer'],gold=' '.join(gold),
             top5=' '.join(got),recall=len(ranks)/len(gold),mrr=1/ranks[0] if ranks else 0,
             hit=int(bool(ranks)),complete=int(not lost),
             timed_coverage=sum(contains(item) for item in temporal)/len(temporal) if temporal and t['group']!='V' else None,
             first=ranks[0] if ranks else '',missing=' '.join(item+' '+reason for item,reason in lost.items()),
             evidence=' | '.join(q['evidence']),retrieved=' | '.join(S[q['video']][item] for item in got))
    rows.append(row);trials[k]=row
assert set(trials)=={(qid,g) for qid in Q for g in groups}
metrics=['recall','mrr','hit','complete','timed_coverage']
def summarize(rows):
    result=dict(n=len(rows),timed_n=sum(x['timed_coverage'] is not None for x in rows))
    for m in metrics:
        values=[x[m] for x in rows if x[m] is not None]
        result[m]=st.mean(values) if values else None
    return result
def summary_for(cat):
    return {g:summarize([t for t in rows if t['group']==g and (not cat or t['category']==cat)]) for g in groups}
totals=summary_for(None)
by_cat={c:summary_for(c) for c in cats}
pairs=[]
for a,b in [('C2','A'),('C2','B2'),('C2','C'),('C2','V'),('B2','B')]:
    for m in ['recall','mrr']:
        per=defaultdict(list)
        for qid,q in Q.items():per[q['video']].append(trials[qid,a][m]-trials[qid,b][m])
        every=[x for block in per.values() for x in block]
        scores=[st.mean(block) for block in per.values()]
        rng=random.Random(20261223)
        ci=sorted(sum(rng.choices(scores,k=20))/20 for _ in range(10000))
        pairs.append(dict(pair=a+' - '+b,metric=m,delta=st.mean(scores),lower=ci[249],upper=ci[9749],
                          wins=sum(x>0 for x in every),ties=sum(x==0 for x in every),losses=sum(x<0 for x in every)))
save(O/'metrics.json',dict(totals=totals,by_category=by_cat,paired=pairs,missed_C2_evidence=miss))
to_csv('trials.csv',rows)
to_csv('summary.csv',[dict(category=c,group=g,**d[g]) for c,d in [('全部',totals),*by_cat.items()] for g in groups])
to_csv('paired.csv',pairs)
to_csv('questions.csv',[dict(id=q['id'],video=q['video'],title=videos[q['video']-1]['title'],category=q['category'],
 question=q['text'],answer=q['answer'],gold=' '.join(q['gold']),evidence=' | '.join(q['evidence']),
 **{g:' '.join(trials[q['id'],g]['top5'].split()) for g in groups},C2_recall=trials[q['id'],'C2']['recall'],
 C2_mrr=trials[q['id'],'C2']['mrr'],C2_missed=trials[q['id'],'C2']['missing']) for q in Q.values()])
for g in groups:print(g,totals[g])
for c,d in by_cat.items():print(c,d['C2'])
print('miss',miss)
for p in pairs: print(p)
