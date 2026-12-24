"""Offline qcamera.ts -> SR vision frames. Requires ffmpeg, numpy, onnxruntime and Pillow.
From project root: python scripts/replay_sr_vision.py clip.ts > /tmp/frames.json
node scripts/test_sr_vision.js /tmp/frames.json
No GPS, control, video export, or network. The test uses synthetic lane priors and speed.
"""
import json
import os
from pathlib import Path
import subprocess
import sys

import numpy as np
import onnxruntime as ort
from PIL import Image

ASSETS = Path(__file__).resolve().parents[1] / 'app/src/main/assets'
OPTIONS = ort.SessionOptions()
OPTIONS.intra_op_num_threads = 1
OPTIONS.log_severity_level = 3


def session(name):
    return ort.InferenceSession(str(ASSETS / name), OPTIONS, providers=['CPUExecutionProvider'])


def tensor(image):
    return {'images': np.asarray(image, dtype=np.float32).transpose(2, 0, 1)[None] / 255}


def lines_for(pred, proto):
    lines, keep = [], []
    for row in sorted(pred[0].T, key=lambda r: -r[4:10].max()):
        score, cls = row[4:10].max(), int(row[4:10].argmax())
        if score < .35:
            break
        if cls in (3, 4):
            continue
        cx, cy, w, h = row[:4]
        x, y = cx-w/2, cy-h/2
        duplicate = False
        for c, a, b, u, v in keep:
            if c != cls:
                continue
            area = max(0, min(x+w, a+u)-max(x, a))*max(0, min(y+h, b+v)-max(y, b))
            if area > .5*(w*h+u*v-area):
                duplicate = True
                break
        if duplicate:
            continue
        keep.append((cls, x, y, w, h))
        x0, y0, x1, y1 = np.clip(np.array([x,y,x+w,y+h])/4,0,103).astype(int)
        mask = (row[10:] @ proto.reshape(32,-1)).reshape(104,104) > 0
        line = [cls, int(score*100)]
        for i in range(50,101,2):
            r = np.flatnonzero(mask[i,x0:x1+1])
            line.append(int(x0+r.mean()) if y0<=i<=y1 and 0<len(r)<=12 else -1)
        lines.append(line)
    return lines


def replay(path):
    vehicle, lane = session('vision/vehicle.onnx'), session('lane.onnx')
    lstr = session('vision/lstr.onnx')
    frames = []
    with subprocess.Popen([os.getenv('FFMPEG','ffmpeg'),'-loglevel','error','-i',str(path),
                           '-vf','fps=2,scale=416:416','-pix_fmt','rgb24','-f','rawvideo','-'],
                          stdout=subprocess.PIPE) as p:
        while data := p.stdout.read(416*416*3):
            rgb = Image.frombytes('RGB',(416,416),data)
            padded = Image.new('RGB',(416,416),(128,128,128))
            padded.paste(rgb.resize((416,260),Image.Resampling.BILINEAR),(0,78))
            inputs=tensor(padded)
            boxes = vehicle.run(None,inputs)[0][0]
            logits,curves = lstr.run(None,inputs)
            selected=curves[0, logits[0,:,1]-logits[0,:,0]>=1.4].tolist()
            boxes[:,[1,3]] = (boxes[:,[1,3]]-78)*1.6
            raw = np.trunc(boxes[boxes[:,4]>=.30].flatten()*100).astype(int)/100
            frames.append(dict(objects=raw.tolist(),curves=selected,lines=lines_for(*lane.run(None,tensor(rgb))),rgb=True))
        if p.wait() or not frames:
            raise RuntimeError('No usable video')
    return frames


if __name__ == '__main__':
    json.dump(replay(Path(sys.argv[1]).resolve(strict=True)),sys.stdout)
