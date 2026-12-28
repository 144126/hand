# mdbr-leaf-ir (MongoDB, Apache-2.0) -> leaf.bin and vocab.txt for Leaf.kt. int8 per row; the word table int4 per row.
# In a folder with model.safetensors, tokenizer.json and 2_Dense/model.safetensors (as dense.safetensors) from
# huggingface.co/MongoDB/mdbr-leaf-ir: uv run --with numpy python leaf.py, then copy both files to app/src/main/assets.
import json,struct,numpy as np
def st(p):
    b=open(p,'rb').read(); n=struct.unpack('<Q',b[:8])[0]; h=json.loads(b[8:8+n]); h.pop('__metadata__',None)
    return {k:np.frombuffer(b[8+n+v['data_offsets'][0]:8+n+v['data_offsets'][1]],{'F32':np.float32,'I64':np.int64}[v['dtype']]).reshape(v['shape']) for k,v in h.items()}
def q(w,top):
    s=np.abs(w).max(1)/top; s[s==0]=1; return np.clip(np.round(w/s[:,None]),-top,top).astype(np.int8),s.astype(np.float32)
W={k.removeprefix('bert.'):v for k,v in st('model.safetensors').items()}; D=st('dense.safetensors')
if __name__=='__main__':
    print({k:v.shape for k,v in W.items() if 'layer.0' in k or 'layer' not in k},{k:v.shape for k,v in D.items()})
    o=open('leaf.bin','wb')
    e,s=q(W['embeddings.word_embeddings.weight'],7); s.tofile(o); ((e[:,0::2]&15)|((e[:,1::2]&15)<<4)).astype(np.uint8).tofile(o)
    f=lambda x:x.astype('<f4').tofile(o)
    f(W['embeddings.position_embeddings.weight'][:256]+W['embeddings.token_type_embeddings.weight'][0]); f(W['embeddings.LayerNorm.weight']); f(W['embeddings.LayerNorm.bias'])
    def m(w,b): a,s=q(w,127); f(s); a.tofile(o); f(b)
    for i in range(6):
        p=f'encoder.layer.{i}.'
        for n in ['attention.self.query','attention.self.key','attention.self.value','attention.output.dense']: m(W[p+n+'.weight'],W[p+n+'.bias'])
        f(W[p+'attention.output.LayerNorm.weight']); f(W[p+'attention.output.LayerNorm.bias'])
        for n in ['intermediate.dense','output.dense']: m(W[p+n+'.weight'],W[p+n+'.bias'])
        f(W[p+'output.LayerNorm.weight']); f(W[p+'output.LayerNorm.bias'])
    m(D['linear.weight'],D['linear.bias']); o.close()
    t=json.load(open('tokenizer.json')); v=t['model']['vocab']; print(t['normalizer'],t['pre_tokenizer'],{k:t['model'][k] for k in t['model'] if k!='vocab'})
    open('vocab.txt','w').write('\n'.join(sorted(v,key=v.get)))
