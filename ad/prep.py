# python prep.py <song dir with drums/bass/other.wav> : writes assets/levels.f32 (4 bars x 120 Hz) and words.blood.txt
import sys,subprocess,numpy as np
from scipy.signal import butter,sosfiltfilt
from PIL import ImageFont
D=sys.argv[1]; SR=44100; Z=10.2857143; N=int(31*120)
def load(s): return np.frombuffer(subprocess.run(['ffmpeg','-nostdin','-v','error','-ss',str(Z),'-i',f'{D}/{s}.wav','-ac','1','-ar',str(SR),'-f','f32le','-'],capture_output=True).stdout,'f4').astype('f8')
def env(x,lo,hi):
    y=sosfiltfilt(butter(3,[lo,hi],'band',fs=SR,output='sos'),x); e=np.zeros(N)
    for i in range(N):
        a=int(i*SR/120); e[i]=np.sqrt((y[a:a+900]**2).mean()) if a+900<len(y) else 0
    e/=np.percentile(e,98)+1e-9; o=np.zeros(N); v=0
    for i in range(N):                       # fast up, slow down
        t=min(e[i],1.15); v=v+(t-v)*(.75 if t>v else .10); o[i]=v
    return o
d,b,o=load('drums'),load('bass'),load('other')
L=np.stack([np.maximum(env(o,120,300),.9*env(b,35,120)),np.maximum(env(o,300,700),.9*env(d,150,900)),np.maximum(env(o,700,1600),.8*env(d,1500,5000)),np.maximum(env(o,1600,5000),.7*env(d,7000,14000))],1)
L.astype('<f4').tofile('assets/levels.f32'); print(L.shape,L[:6].round(2).tolist(),L.mean(0))
F=ImageFont.truetype('/home/ed/.local/share/fonts/InterTight-800.ttf',2048); K=.7439/2048
words=['turn','on','dark','theme','tell','mum','i','love','her','you','any','app','long','jobs','asks','first','yes','hands','off','hand','pay','$20','done','send',
 'opened maps','typed lagos','tapped search','read the page','opened contacts','tapped add','typed the name','tapped save','done.']
out=[]
for w in words:
    xs=[(F.getlength(w[:k+1])-F.getlength(w[k]))*K for k in range(len(w))]
    out.append(f'    if w == "{w}" {{ return Word {{ x: [{", ".join(f"{x:.4f}" for x in xs)}], w: {F.getlength(w)*K:.4f} }} }}')
open('words.txt','w').write('\n'.join(out)+'\n'); print(out[0])
