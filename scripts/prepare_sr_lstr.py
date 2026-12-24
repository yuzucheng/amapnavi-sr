"""Adapt BSD LSTR ONNX to the SR RGB letterboxed image and OrtLaneBridge ABI."""
import sys
import numpy as np
import onnx
from onnx import helper as h, numpy_helper as nh, TensorProto as T

model=onnx.load(sys.argv[1])
g=model.graph
height,width=[d.dim_value for d in g.input[0].type.tensor_type.shape.dim[2:]]
assert g.input[0].name=='input_rgb' and g.input[1].name=='input_mask'
assert model.opset_import[0].version==11
def const(name,data,dtype=np.float32):
    g.initializer.append(nh.from_array(np.asarray(data,dtype=dtype),name))
    return name
def op(kind,args,name,**kw):
    g.node.append(h.make_node(kind,args,[name],name='sr_'+name,**kw))
    return name
old=list(g.node)
del g.node[:]
del g.input[:]
g.input.append(h.make_tensor_value_info('images',T.FLOAT,[1,3,416,416]))
op('Slice',['images',const('sr_start',[78],np.int64),const('sr_end',[338],np.int64),const('sr_axis',[2],np.int64)],'sr_crop')
op('Resize',['sr_crop',const('sr_roi',[]),const('sr_scale',[]),const('sr_size',[1,3,height,width],np.int64)],'sr_image',mode='linear',coordinate_transformation_mode='half_pixel')
op('Gather',['sr_image',const('sr_bgr',[2,1,0],np.int64)],'sr_channels',axis=1)
op('Sub',['sr_channels',const('sr_bias',np.array([.485,.456,.406]).reshape(1,3,1,1))],'sr_shift')
op('Div',['sr_shift',const('sr_norm',np.array([.229,.224,.225]).reshape(1,3,1,1))],'input_rgb')
# Keep the mask as a ConstantOfShape instead of serializing a large zero tensor.
op('ConstantOfShape',[const('sr_mask_size',[1,1,height,width],np.int64)],'input_mask')
g.node.extend(old)
a,b=[x.name for x in g.output[:2]]
del g.output[:]
op('Identity',[a],'output0')
op('Identity',[b],'output1')
g.output.extend([h.make_tensor_value_info('output0',T.FLOAT,[1,7,2]),h.make_tensor_value_info('output1',T.FLOAT,[1,7,8])])
onnx.checker.check_model(model)
onnx.save(model,sys.argv[2])
