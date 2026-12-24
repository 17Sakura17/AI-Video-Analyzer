"""Local dense BGE-M3. No network or generation service. Only writes inputs not already encoded."""
from pathlib import Path
import sys, time, os, json, hashlib
os.environ['TOKENIZERS_PARALLELISM']='false'
import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

root=Path(__file__).resolve().parents[1]
model=Path(sys.argv[1]).resolve()
def digest(s):
    return hashlib.sha256(s.encode('utf8')).hexdigest()
def load():
    opts=ort.SessionOptions()
    opts.intra_op_num_threads=int(os.environ.get("BGE_THREADS",6))
    opts.inter_op_num_threads=1
    opts.log_severity_level=3
    opts.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    opts.add_session_config_entry('session.intra_op.allow_spinning','0')
    session=ort.InferenceSession(str(model/'model.onnx'),sess_options=opts,providers=['CPUExecutionProvider'])
    print("ORT",ort.__version__,[(i.name,i.shape) for i in session.get_inputs()+session.get_outputs()],flush=True)
    tok=Tokenizer.from_file(str(model/"tokenizer.json"))
    tok.no_truncation()
    tok.no_padding()
    return session,tok
def compute(seq):
    ids=np.ones((len(seq), max(map(len,seq))),dtype=np.int64)
    mask=np.zeros_like(ids)
    for idx,ts in enumerate(seq):
        ids[idx,:len(ts)]=ts
        mask[idx,:len(ts)]=1
    feeds={'input_ids':ids,'attention_mask':mask,'token_type_ids':np.zeros_like(mask)}
    x=session.run(['sentence_embedding'],{k.name:feeds[k.name] for k in session.get_inputs()})[0]
    assert x.shape==(len(seq),1024) and np.isfinite(x).all()
    return x / np.linalg.norm(x,axis=1,keepdims=True)
t0=time.monotonic()
if sys.argv[2]=='probe':
    session,tok=load()
    print("load s",round(time.monotonic()-t0,3),flush=True)
    key=['如何查询图书馆的借阅记录？','图书馆的借书历史可以在个人中心查看。','阳台上的月季开花了。']
    seq=[tok.encode(s).ids for s in key]
    x=compute(seq)
    print("Cosines:",x@x.T,flush=True)
    for m in (2,6):
        seq=[tok.encode((key[i%3]*m)).ids for i in range(12)]
        t=time.monotonic()
        x=compute(seq)
        print('batch',len(seq),max(map(len,seq)),'seconds',round(time.monotonic()-t,3),flush=True)
    sys.exit(0)
folder=root/'data'/'vectors'
folder.mkdir(exist_ok=True)
def fp(text): return folder/(digest(text)+'.bin')
def texts():
    for name in sys.argv[2:]:
        yield from json.loads((root/'data'/(name+'.json')).read_text(encoding='utf8'))
inputs=list(dict.fromkeys(texts()))
assert all(isinstance(t,str) and t.strip() for t in inputs)
missing=[t for t in inputs if not fp(t).exists()]
if not missing:
    print('all cached',len(inputs))
    sys.exit(0)
session,tok=load()
work=sorted(((text,tok.encode(text).ids) for text in missing),key=lambda t:len(t[1]))
assert len(work[-1][1])<=8192
n=0
start=time.monotonic()
while n<len(work):
    batch=work[n:n+min(16,max(1,2048//len(work[n][1])))]
    vec=compute([e[1] for e in batch])
    for (text,_),v in zip(batch,vec):
        f=fp(text); tmp=f.with_suffix('.tmp')
        tmp.write_bytes(v.astype('<f4').tobytes())
        tmp.replace(f)
    n+=len(batch)
    if n%128==0 or n==len(work): print('Encoded',n,'/',len(work),'elapsed',round(time.monotonic()-start,3), flush=True)
with (root/'results'/'inference.jsonl').open('a',encoding='utf8') as out:
    out.write(json.dumps(dict(names=sys.argv[2:],inputs=len(inputs),new=len(work),model_input_ids=sum(len(t) for s,t in work),max_tokens=max(len(t) for s,t in work),inference_seconds=round(time.monotonic()-start,3),total_seconds=round(time.monotonic()-t0,3)))+'\n')
