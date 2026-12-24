"""Run project Java against the recorded BGE vectors in a temporary server copy."""
from pathlib import Path
import argparse, hashlib, json, os, shutil, subprocess, sys, tempfile
HERE=Path(__file__).resolve().parents[1]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def prepare_data(target, local):
    """Feed the existing Java adapter per-text vector files in temporary storage."""
    data = HERE / 'data'
    target.mkdir()
    for file in data.glob('*.json'):
        shutil.copyfile(file, target / file.name)
    vectors = target / 'vectors'
    vectors.mkdir()
    keys = []
    for name in ('sources', 'chunk_inputs', 'query_inputs'):
        texts = json.loads((data / (name + '.json')).read_text(encoding='utf8'))
        keys.extend(hashlib.sha256(t.encode('utf8')).hexdigest() for t in texts)
    if len(keys) != 1717 or len(set(keys)) != 1717:
        raise ValueError('Expected 1,717 distinct embedding inputs')
    packed = None if local else (data / 'bge-m3.f32').read_bytes()
    stride = 1024 * 4
    if packed is not None and len(packed) != len(keys) * stride:
        raise ValueError('Vector file size does not match the corpus')
    for i, key in enumerate(keys):
        filename = key + '.bin'
        if local:
            shutil.copyfile(data / 'vectors' / filename, vectors / filename)
        else:
            (vectors / filename).write_bytes(packed[i * stride:(i + 1) * stride])


if __name__=='__main__':
    if not __debug__:
        raise SystemExit('Run without -O to enable the replay checks.')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('repository', nargs='?', type=Path, default=HERE.parents[1])
    parser.add_argument('--local-vectors', action='store_true',
                        help='Use locally regenerated vectors instead of the bundled vectors')
    opts = parser.parse_args()
    repo = opts.repository.resolve()
    for line in (HERE/'source.sha256').read_text().splitlines():
        h,name=line.split()
        raw=(repo/name).read_bytes().replace(b'\r\n', b'\n')
        if hashlib.sha256(raw).hexdigest()!=h:raise SystemExit('Source revision mismatch: '+name)
    for listfile in ['protocol.sha256','runner.sha256','reference.sha256']:
        for line in (HERE/listfile).read_text().splitlines():
            h,name=line.split()
            if opts.local_vectors and name.endswith('.f32'):
                continue
            if sha(HERE/name)!=h:raise SystemExit('Changed input: '+name)
    mvn=os.environ.get('RAG100_MVN') or shutil.which('mvn')
    if not mvn: raise SystemExit('Set RAG100_MVN to the Maven executable (JDK 21, Maven 3.9).')
    with tempfile.TemporaryDirectory(prefix='rag100-') as tmp:
        work=Path(tmp)
        srv=work/'server'
        srv.mkdir()
        shutil.copyfile(repo/'server/pom.xml',srv/'pom.xml')
        shutil.copytree(repo/'server/src',srv/'src')
        shutil.copyfile(HERE/'tools/Rag100Test.java',srv/'src/test/java/com/example/server/service/Rag100Test.java')
        prepare_data(work/'data', opts.local_vectors)
        (work/'results').mkdir()
        env=dict(os.environ,RAG100_PHASE='score',RAG100_ROOT=str(work))
        args=[mvn,'-B','-ntp','-Dtest=Rag100Test']
        if env.get('RAG100_OFFLINE')=='1':args.append('-o')
        # The project pins Mockito through Spring Boot. Maven resolves it before tests.
        agent=Path(os.environ.get('RAG100_MOCKITO',Path.home()/'.m2/repository/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar'))
        if agent.is_file():
            args.append('-DargLine="-javaagent:'+str(agent.resolve())+'"')
        args.append('test')
        subprocess.run(args,cwd=srv,env=env,check=True)
        observed=work/'results/run.json'
        reference=HERE/'results/run.json'
        a=json.loads(observed.read_text(encoding='utf8'))
        b=json.loads(reference.read_text(encoding='utf8'))
        assert len(a)==len(b)==600
        for run,ref in zip(a,b):
            for key in ['id','group','order','video','chunks','sources']:
                assert run[key]==ref[key],(run['id'],run['group'],key)
            assert len(run['scores'])==len(ref['scores']) and all(abs(s-t)<1e-8 for s,t in zip(run['scores'],ref['scores'])),run['id']
        print('Matched 600 rankings. Same serialized output:',sha(observed)==sha(reference))
        subprocess.run([sys.executable,str(HERE/'tools/metrics.py')],cwd=HERE,check=True)
