"""Build the local SR detector from the Apache-2.0 OpenCV Zoo NanoDet model.
Use onnx 1.16, numpy and the original file specified in vision/NOTICE.txt.
Input is RGB [0,1]. Output is top 48 boxes (x1,y1,x2,y2,score,COCO id).
"""
import hashlib
import sys
from pathlib import Path
import numpy as np
import onnx
from onnx import helper as h, numpy_helper as nh, TensorProto as T

source = Path(sys.argv[1]).read_bytes()
if hashlib.sha256(source).hexdigest() != '4b82da9944b88577175ee23a459dce2e26e6e4be573def65b1055dc2d9720186':
    raise ValueError("unexpected NanoDet graph")
model = onnx.load_from_string(source)
g = model.graph
def const(name, value, dtype=np.float32):
    g.initializer.append(nh.from_array(np.asarray(value,dtype=dtype),name))
    return name
def node(op, inputs, name, **kw):
    g.node.append(h.make_node(op,inputs,[name],name='sr_'+name,**kw))
    return name
old=list(g.node)
del g.node[:]
# Exported weights are constants, never overridable runtime inputs.
assert {i.name for i in g.input[1:]}.issubset({i.name for i in g.initializer})
del g.input[1:]
g.input[0].name='images'
node('Gather',['images',const('bgr',[2,1,0],np.int64)],'blueFirst',axis=1)
node('Sub',['blueFirst',const('mu',np.array([103.53,116.28,123.675]).reshape(1,3,1,1)/255)],'centered')
node('Mul',['centered',const('gain',255/np.array([57.375,57.12,58.395]).reshape(1,3,1,1))],'input.1')
g.node.extend(old)
node('Concat',['792','814','836'],'cls',axis=1)
node('Concat',['795','817','839'],'dist',axis=1)
node('ReduceMax',['cls'],'scores',axes=[2],keepdims=0)
g.node.append(h.make_node('TopK',['scores',const('k',[48],np.int64)],['conf','indices'],axis=1))
node('Squeeze',['indices'],'ids',axes=[0])
node('Gather',['cls','ids'],'selected',axis=1)
node('ArgMax',['selected'],'label',axis=2,keepdims=1)
node('Cast',['label'],'labels',to=T.FLOAT)
node('Gather',['dist','ids'],'dfl',axis=1)
node('Reshape',['dfl',const('dims',[1,48,4,8],np.int64)],'bins')
node('Softmax',['bins'],'prob',axis=3)
node('Mul',['prob',const('values',range(8))],'weighted')
node('ReduceSum',['weighted'],'offset',axes=[3],keepdims=0)
centres=[];steps=[]
for s in (8,16,32):
    for y in range(416//s):
        for x in range(416//s):
            centres.append([s*x+(s-1)*.5,s*y+(s-1)*.5]*2)
            steps.append([-s,-s,s,s])
node('Gather',[const('xy',[centres]),'ids'],'anchors',axis=1)
node('Gather',[const('stride',[steps]),'ids'],'direction',axis=1)
node('Mul',['offset','direction'],'dxy')
node('Add',['anchors','dxy'],'boxes')
node('Unsqueeze',['conf'],'output1',axes=[2])
node('Concat',['boxes','output1','labels'],'output0',axis=2)
del g.output[:]
g.output.extend([h.make_tensor_value_info('output0',T.FLOAT,[1,48,6]),h.make_tensor_value_info('output1',T.FLOAT,[1,48,1])])
onnx.checker.check_model(model)
onnx.save(model,sys.argv[2])
