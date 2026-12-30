'use strict';
const assert=require('node:assert/strict');
const V=require('../app/src/main/assets/vision/sr-vision.js').SrVision;
const T=require('../app/src/main/assets/three.min.js');
const fs=require('fs');
const html=fs.readFileSync('app/src/main/assets/sr_fusion.html','utf8');
for(const m of html.matchAll(/<script(?: [^>]*)?>([\s\S]*?)<\/script>/g)) new Function(m[1]);
for(const kind of ['truck','bus','motorcycle','bicycle']){
  const m=V.create(T,kind,null,null,null);
  assert(m.tlMat && m.chmslMat && m.blGlowLMat && m.blRMat && m.bodyMat);
  m.root.traverse(o=>{if(o.geometry) assert(o.geometry.attributes.position.array.every(Number.isFinite))});
}
const lines=[-1.5,-.5,.5,1.5].map(k=>[1,92,...Array.from({length:26},(_,i)=>{
  const x=Math.round(52+k*(50+2*i-42));return x<0||x>=104?-1:x;
})]);
const obs=[184,188,232,231,.82,7,185,188,232,231,.8,2];
assert.equal(V.boxes(obs).length,1);
assert.equal(V.lanes([...lines,lines[1]],true).count,3);
const car={id:'rt_0',x:0,dRel:9,z:13.65};
const state={ego:{vKph:50},laneCount:2,egoLaneIdx:0,cars:[car]};
let now=100000;
function frame(ls,extra={},objects=obs,curves){
  now+=650;
  return V.fuse({...state,...extra,vision:{stamp:now,lines:ls,rgb:true,d:{stamp:now,objects,curves,ms:55}}},now);
}
// High-confidence truck (0.82 >= 0.58) confirms immediately on frame 1;
// moderate-confidence truck (0.45) requires 2 hits within sliding window.
assert.equal(frame(lines,{},[184,188,232,231,.45,7]).cars[0].kind,undefined);
assert.equal(frame(lines,{},[184,188,232,231,.45,7]).cars[0].kind,'truck');
assert.equal(frame([]).laneCount,2);
assert.equal(frame(lines).laneCount,2);
const s=frame(lines);
assert.equal(s.laneCount,3); assert.equal(s.egoLaneIdx,1);
assert.equal(s.cars[0].dRel,9); assert.equal(car.kind,undefined);
assert.equal(frame([],{ego:{vKph:0}}).laneCount,3);
assert.equal(frame(lines,{laneLocked:true}).laneCount,2);
for(let i=0;i<6;i++)assert.equal(frame(lines,{signal:{distM:16}}).laneCount,2);
assert.equal(frame(lines,{cars:[]}).cars.length,0);
assert.equal(V.match([car,{...car,id:'other'}],V.boxes(obs),true).size,0);
assert.equal(V.match([{...car,x:4}],V.boxes(obs),true).size,0);
assert.equal(V.fuse({...state,vision:{stamp:now-3500}},now).laneCount,2);
for(const file of process.argv.slice(2)){
  const frames=JSON.parse(fs.readFileSync(file));
  V.reset();
  const counts={},kinds={}; let corrected=0,secondary=0,fused=0,ped=0;
  for(const f of frames){
    for(const o of V.boxes(f.objects))kinds[o.kind]=(kinds[o.kind]||0)+1;
    const a=V.lanes(f.lines,f.rgb);
    if(a)counts[a.count]=(counts[a.count]||0)+1;
    const b=V.fromCurves(f.curves);
    if(b && b.count===3)secondary++;
    const c=V.combine(a,b);
    if(c && c.count===3)fused++;
    const r=frame(f.lines,{cars:[]},f.objects,f.curves);
    if(V.directions(now).length)ped++;
    if(r.laneCount===3&&r.egoLaneIdx===1)corrected++;
  }
  console.log(file,frames.length,counts,kinds,{secondary,fused,ped},'3 lanes, middle (synthetic 2 lane baseline)',corrected);
}
console.log('SR vision tests passed');
const person=[75,160,105,258,.42,0];
V.reset();
frame([],{},person);
assert.deepEqual(V.directions(now),[]);
frame([],{},person);
assert.deepEqual(V.directions(now),[-1]);
assert.deepEqual(V.directions(now+2700),[]);
assert.equal(V.match([car],V.boxes(person),true).size,0);
V.reset();
frame([],{},[75,160,105,258,.89,0,65,220,110,269,.75,3]);
assert.deepEqual(V.directions(now),[]);
const curves=[-1.5,-.5,.5,1.5].map(k=>[.41,.96,0,0,0,.5,k,k*42/104]);
assert.equal(V.fromCurves(curves).count,3);
assert.equal(V.fromCurves([[0,1,NaN,0,0,1,2,3]]),null);
assert.equal(V.combine({count:2,left:0,right:1},V.fromCurves(curves)),null);
V.reset();
for(let j=0;j<5;j++){
  now+=1000;
  const d={stamp:now,objects:[],curves};
  const s={...state,vision:{rgb:true,stamp:now,lines:[],d}};
  for(let i=0;i<8;i++)assert.equal(V.fuse(s,now+i*55).laneCount,j<3?2:3);
}
console.log('LSTR and pedestrian tests passed');
V.reset();
for(let i=0;i<2;i++) frame([],{},[300,160,320,224,.56,0]);
assert.equal(V.personLabel(1),'右前方有人');
for(let i=0;i<2;i++) frame([],{},[65,160,85,246,.61,0]);
assert.equal(V.personLabel(-1),'左前方行人');
