# tune.txt -> assets/tune.f32: count, sizes, numbers
import numpy as np,re
L=[]
for l in open('tune.txt'):
    l=l.split('#')[0].strip()
    if l.startswith('['): L.append([])
    elif l: L[-1]+=[float(x) for x in l.split()]
np.array([len(L)]+[len(x) for x in L]+[y for x in L for y in x],'<f4').tofile('assets/tune.f32'); print([len(x) for x in L])
