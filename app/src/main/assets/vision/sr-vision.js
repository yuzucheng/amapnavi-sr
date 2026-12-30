// All inference remains local. Only decorate the display copy of native telemetry.
(function(root){
'use strict';
const classes={0:'person',1:'bicycle',2:'car',3:'motorcycle',5:'bus',7:'truck'};
const names={person:'人员',bicycle:'自行车',motorcycle:'摩托车',bus:'客车',truck:'货车',car:'乘用车'};
function boxes(raw){
  const out=[];
  for(let i=0;i+5<raw.length;i+=6){
    const [l,t,r,b,p,id]=raw.slice(i,i+6), kind=classes[id];
    const w=r-l,h=b-t;
    const minP=kind==="bus"?.44:kind==="truck"?.36:.30;
    const minW=kind==="person"?5:7;
    if(!kind || p<minP || w<minW || h<9 || b<145)continue;
    if(out.some(o=>{
      if((kind==='person')!==(o.kind==='person'))return false;
      const a=Math.max(0,Math.min(r,o.r)-Math.max(l,o.l))*Math.max(0,Math.min(b,o.b)-Math.max(t,o.t));
      return a>.4*(w*h+o.w*o.h-a);
    }))continue;
    out.push({kind,l,t,r,b,w,h,p,x:(r+l)/2});
  }
  return out;
}
// Project short dashed segments onto a common scan line. Reject ambiguous pairs,
// parallel markings at a curb, and widths not consistent with the ego corridor.
function lanes(lines,rgb){
  const fits=[];
  for(const [type,score,...xs] of lines){
    if(score<42)continue;
    let n=0,s=0,t=0,ss=0,st=0;
    xs.forEach((x,i)=>{
      const y=50+i*2;
      if(x<0 || y>92) return;
      n++;s+=y;t+=x;ss+=y*y;st+=x*y;
    });
    if(n<3)continue;
    const m=(n*st-s*t)/(n*ss-s*s),x=t/n+m*(74-s/n);
    if(Math.abs(m)<.14 || Math.abs(m)>3 || (x-52)*m<=0)continue;
    if(xs.some((v,i)=>v>=0 && i<=21 && Math.abs(v-x-m*(50+i*2-74))>2.5))continue;
    fits.push({m,x,type,n});
  }
  const sides=[-1,1].map(sign=>fits.filter(f=>sign*(f.x-52)>3).sort((a,b)=>sign*(a.x-b.x)));
  if(!sides[0].length||!sides[1].length)return null;
  const l=sides[0][0],r=sides[1][0],w=r.x-l.x,vy=74-w/(r.m-l.m);
  if(w<(rgb?17:24)||w>(rgb?47:69)||vy<30||vy>56||Math.abs((l.x+r.x)/2-52)>.32*w)return null;
  function count(a,sign){
    let edge=a[0],k=0;
    for(const f of a.slice(1)){
      if(edge.type!==1)break;
      const gap=sign*(f.x-edge.x)/w;
      if(gap<.73)continue;
      if(gap>1.28)break;
      if(Math.abs((f.x-edge.x)-(74-vy)*(f.m-edge.m))>w*.37)continue;
      edge=f;k++;
    }
    return k;
  }
  const left=count(sides[0],-1),right=count(sides[1],1);
  return {left,right,vy,count:left+right+1};
}
// Use image geometry only to associate candidates. Never synthesize distance or new objects.
function match(cars,det,rgb){
  const pairs=[],f=rgb?204:465;
  for(const c of cars){
    const z=(c.dRel>0?c.dRel:c.z)+1.5;
    if(!(c.z>0 && z>=3 && z<57 && isFinite(c.x)) || c.id==null)continue;
    for(const o of det){
      if(o.kind==="person"||o.w<6)continue;
      const w=f*({car:1.85,truck:2.4,bus:2.5,motorcycle:.8,bicycle:.65}[o.kind])/z;
      const dx=Math.abs(o.x-208-c.x*f/z)/Math.max(15,w*.72);
      const dy=Math.abs(o.b-(rgb?186:177)-(rgb?1.60:1)*1.4*f/z)/46;
      const dw=Math.abs(Math.log(o.w/w));
      if(dx>1.25 || dy>1.75 || dw>.82)continue;
      pairs.push({id:c.id,o,cost:dx+.50*dy+dw-.35*o.p});
    }
  }
  pairs.sort((a,b)=>a.cost-b.cost);
  const chosen=new Map(),used=new Set();
  for(const p of pairs){
    if(chosen.has(p.id)||used.has(p.o)||p.cost>1.60)continue;
    if(pairs.some(q=>q!==p && (q.id===p.id||q.o===p.o) && q.cost<p.cost+.12))continue;
    chosen.set(p.id,p.o); used.add(p.o);
  }
  return chosen;
}
// LSTR predicts 7 independent rational curves. Sample only inside their support.
// Broad paint, short traces or two boundaries on the same side cannot prove a lane.
function fromCurves(curves){
  const lines=[];
  for(const row of curves||[]){
    if(row.length!==8||!row.every(Number.isFinite))continue;
    const [lo,hi,k,f,m,n,g,h]=row;
    if(lo>.57 || hi<.57 || hi-lo<.105)continue;
    const points=[];
    for(let y=50;y<=100;y+=2){
      const v=y/104,u=v-f;
      const x=(k/(u*u)+m/u+n+g*v-h)*104;
      points.push(v>=lo && v<=hi && Math.abs(u)>.025 && x>=0 && x<104?x:-1);
    }
    // 1 means traversable for the geometry test only. Never publish line types.
    lines.push([1,100,...points]);
  }
  return lanes(lines,true);
}
function combine(a,b){
  if(!b || b.count<2)return a;
  if(!a)return b;
  if(a.count===1)return a;
  return a.left===b.left && a.right===b.right?a:null;
}
let people=[],peopleStamp=0,visualActors=[],visualActorsStamp=0,personLocks=[];
function estPos(o,rgb){
  const f=rgb?204:465,hor=rgb?186:177,sy=rgb?1.60:1;
  const dy=Math.max(10,(o.b-hor)/sy);
  const z=Math.max(4.5,Math.min(36,1.4*f/dy));
  const x=Math.max(-9.5,Math.min(9.5,(o.x-208)*z/f));
  return {x,z};
}
function updatePeople(det,d,rgb){
  const riders=det.filter(o=>o.kind==='motorcycle'||o.kind==='bicycle');
  const previous=d.stamp-peopleStamp<=3000?people:[];
  people=det.filter(o=>o.kind==='person' && o.p>=.35 && o.h>=(rgb?1.25:1.0)*o.w &&
    !riders.some(r=>Math.abs(o.x-r.x)<r.w*.65 && o.b>r.t && o.b<r.b+10))
    .map(o=>{
      const prior=previous.find(q=>Math.abs(q.x-o.x)<96 && Math.abs(q.b-o.b)<64);
      // COCO person includes riders. Use a generic label for uncertain silhouettes.
      const upright=o.h/o.w>(rgb?3.4:2.4);
      const pos=estPos(o,rgb);
      return {...o,x3d:pos.x,z3d:pos.z,upright,valid:o.p>=.48 || !!prior,walkingShape:upright && prior && prior.upright};
    });
  peopleStamp=d.stamp;
}
function updateVisualActors(det,matched,d,rgb){
  const matchedSet=new Set(matched.values());
  const out=[];
  const nowStamp=d.stamp;
  const freshPeople=[];
  for(const p of people){
    if(p.valid || (p.p>=.38 && p.h/p.w>=(rgb?1.8:1.35))){
      const actor={kind:'person',x:p.x3d,z:p.z3d,p:p.p,stamp:nowStamp};
      freshPeople.push(actor);
      out.push(actor);
    }
  }
  // Hold recent pedestrians briefly (1.6s) so a dropped frame never pops a person into a car
  personLocks=personLocks.filter(l=>nowStamp-l.stamp<=1600 && !freshPeople.some(f=>Math.abs(f.x-l.x)<1.5 && Math.abs(f.z-l.z)<4.5));
  for(const l of personLocks)out.push(l);
  for(const f of freshPeople)personLocks.push(f);
  for(const o of det){
    if(matchedSet.has(o) || o.kind==='person' || o.kind==='car')continue;
    if((o.kind==='motorcycle'||o.kind==='bicycle') && o.p>=.32 && o.b>=158){
      const pos=estPos(o,rgb);
      out.push({kind:o.kind,x:pos.x,z:pos.z,p:o.p});
    } else if((o.kind==='bus'||o.kind==='truck') && o.p>=.38 && o.b>=158){
      const pos=estPos(o,rgb);
      // Never spawn a truck/bus right on top of a locked pedestrian
      if(!personLocks.some(l=>Math.abs(pos.x-l.x)<1.6 && Math.abs(pos.z-l.z)<5.0))
        out.push({kind:o.kind,x:pos.x,z:pos.z,p:o.p});
    }
  }
  // 渲染 C3 检出的雪糕桶 (cid=6 -> cone) 与施工路障/机械 (cid=8 -> barrier)
  const rawCones=Array.isArray(d.cones)?d.cones:[];
  for(let i=0;i+5<rawCones.length;i+=6){
    const [l,t,r,b,p,cid]=rawCones.slice(i,i+6);
    if(p<.38 || b<155)continue;
    const pos=estPos({x:(l+r)/2,b},rgb);
    const kind=(Math.round(cid)===8)?'barrier':'cone';
    if(!out.some(a=>(a.kind==='cone'||a.kind==='barrier') && Math.abs(a.x-pos.x)<.7 && Math.abs(a.z-pos.z)<1.6))
      out.push({kind,x:pos.x,z:pos.z,p});
  }
  visualActors=out.slice(0,14);
  visualActorsStamp=nowStamp;
}
function getVisualActors(now){
  if(now-visualActorsStamp>2800||now<visualActorsStamp)return [];
  return visualActors;
}
function bearing(o){return o.x<155?-1:o.x>261?1:0;}
function personLabel(dir){
  const group=people.filter(o=>o.valid && bearing(o)===dir);
  return ['左前方','前方','右前方'][dir+1]+(group.length && group.every(o=>o.walkingShape)?'行人':'有人');
}
function directions(now){
  if(now-peopleStamp>2600||now<peopleStamp)return [];
  return Array.from(new Set(people.filter(o=>o.valid).map(bearing)));
}
// A bearing only. Never place a pedestrian at a made-up distance or feed it to C3.
function drawPeople(ctx,w,h,now){
  const dirs=directions(now);
  if(!dirs.length)return;
  ctx.save();
  const r=Math.min(1.2,w/370,h/300);
  ctx.translate(w*.5,h*.29);ctx.scale(r,r);
  ctx.font='600 13px sans-serif';ctx.textAlign='left';ctx.textBaseline='middle';
  for(const dir of dirs){
    ctx.save();ctx.translate(dir*106,0);
    ctx.fillStyle='rgba(30,26,20,.89)';
    ctx.beginPath();ctx.moveTo(-34,-15);ctx.lineTo(34,-15);ctx.arc(34,0,15,-Math.PI/2,Math.PI/2);
    ctx.lineTo(-34,15);ctx.arc(-34,0,15,Math.PI/2,Math.PI*1.5);ctx.fill();
    ctx.strokeStyle=ctx.fillStyle='#ffcc68';ctx.lineWidth=2;ctx.lineCap='round';ctx.stroke();
    ctx.beginPath();ctx.arc(-32,-8,2.3,0,Math.PI*2);ctx.fill();
    ctx.beginPath();ctx.moveTo(-38,0);ctx.lineTo(-33,-4);ctx.lineTo(-28,0);ctx.lineTo(-25,0);
    ctx.moveTo(-33,-4);ctx.lineTo(-34,2);ctx.lineTo(-38,8);
    ctx.moveTo(-34,2);ctx.lineTo(-30,4);ctx.lineTo(-28,9);ctx.stroke();
    ctx.fillText(personLabel(dir),-21,1);ctx.restore();
  }
  ctx.restore();
}
let voteStamp,last,mode,seen,streak,hold,tracks,info,st={active:false,src:'none',lane:false,veh:false,cone:false,lstr:false};
function reset(){
  people=[];peopleStamp=visualActorsStamp=voteStamp=last=seen=0;visualActors=[];personLocks=[];streak=[];hold=null;tracks=new Map();info='等待 C3 前视画面';
  st={active:false,src:'none',lane:false,veh:false,cone:false,lstr:false};
}
reset();
function fuse(s,now){
  const v=s.vision;
  if(!v || !v.stamp || now-v.stamp>3000 || now<v.stamp){reset();return s;}
  if(mode!==v.rgb || v.stamp<last || v.stamp-last>3100){reset();mode=v.rgb;}
  const cars=s.cars||[],d=v.d;
  const lock=s.laneLocked || (s.laneArrows||[]).length || s.signal ||
      (s.nav && s.nav.active && s.nav.distM>=0 && s.nav.distM<75);
  const moving=s.ego && s.ego.vKph>4;
  if(lock){hold=null;streak=[];}
  const fresh=d && now>=d.stamp && now-d.stamp<6000;
  const neural=fresh && v.rgb && Array.isArray(d.curves) && Math.abs(v.stamp-d.stamp)<3500;
  const id=neural?d.stamp:v.stamp;
  last=v.stamp;
  if(id>voteStamp){
    voteStamp=id;
    const base=lanes(v.lines,v.rgb);
    const a=neural?combine(base,fromCurves(d.curves)):base;
    if(lock || !moving)streak=[];
    else {
      streak=streak.filter(f=>now-f.time<=5500).slice(-6);
      streak.push({time:now,a});
      if(a && a.count>=2 && streak.filter(f=>f.a && f.a.left===a.left && f.a.right===a.right).length>=4)
        hold={...a,time:now};
    }
  }
  if(hold && moving && now-hold.time>4200)hold=null;
  const out={...s};
  if(hold && s.laneCount>0){
    const n=Math.max(s.laneCount,hold.count);
    out.laneCount=n;
    out.egoLaneIdx=Math.max(hold.left,Math.min(n-1-hold.right,s.egoLaneIdx));
    if(out.egoLaneIdx!==s.egoLaneIdx || n!==s.laneCount)out.laneEvent='correct';
  }
  for(const [id,t] of tracks){
    const c=cars.find(c=>c.id===id);
    if(!c || now-t.time>3500 || Math.abs(c.x-t.x)>2 || Math.abs(c.z-t.z)>12)tracks.delete(id);
  }
  if(fresh && d.stamp>seen){
    const previous=seen; seen=d.stamp;
    const det=boxes(d.objects),matched=match(cars,det,v.rgb);
    updatePeople(det,d,v.rgb);
    updateVisualActors(det,matched,d,v.rgb);
    const grp=k=>(k==='bicycle'||k==='motorcycle')?'bike':k;
    for(const [id,o] of matched){
      const c=cars.find(c=>c.id===id),prev=tracks.get(id);
      const sameGrp=prev && grp(prev.candidate)===grp(o.kind) && d.stamp-prev.time<=2800;
      const n=sameGrp?prev.n+1:1;
      const instant=o.p>=.58;
      const confirmed=(instant||n>=2)?d.stamp:(prev && prev.confirmed);
      const kind=(instant||n>=2)?o.kind:(prev && d.stamp-confirmed<3500?prev.kind:null);
      tracks.set(id,{candidate:o.kind,n,kind,confirmed,x:c.x,z:c.z,time:d.stamp,seen});
    }
    const srcTag=v.src==='egpu'?'外置显卡 eGPU ':v.src==='hybrid'?'三芯协同 ':v.src==='c3'?'C3-GPU ':v.src==='local_hi'?'本地全速 ':v.src==='local_eco'?'本地省算力 ':v.src==='lane_only'?'极端保虚实线 ':'本地均衡 ';
    info=srcTag+(v.rgb?'全景':'中心灰度')+' · 目标 '+d.ms+' ms'+(d.curves?' · LSTR '+d.laneMs+' ms / '+d.curves.length+' 线':'')+' · '+(det.map(o=>names[o.kind]).join('、')||'未检出目标')+' · 匹配 '+matched.size;
  } else if(!d)info=v.src==='lane_only'?'降级保虚实线（自动暂停车型识别）':'等待车型推理';
  st={
    active:true,
    src:v.src||'local_mid',
    lane:Array.isArray(v.lines),
    veh:!!fresh && v.src!=='lane_only',
    cone:!!(fresh && Array.isArray(d.cones)),
    lstr:!!(fresh && Array.isArray(d.curves))
  };
  if(s.cars)out.cars=cars.map(c=>{const t=tracks.get(c.id);return t && t.kind?{...c,kind:t.kind}:c;});
  return out;
}
root.SrVision={fromCurves,combine,directions,personLabel,drawPeople,getVisualActors,boxes,lanes,match,fuse,reset,status:()=>st,summary:()=>info+' · '+(hold?'可见至少 '+hold.count+' 车道':'沿用原车道估计')};
})(typeof window==='undefined'?module.exports:window);

// Merge static primitives by material once per model. Local +Z is the rear bumper.
(function(V){
const templates={};
function build(T,kind){
  const parts=new Map(),person=kind==='person',cone=kind==='cone',barrier=kind==='barrier',bus=kind==='bus',bike=kind==='bicycle',small=bike||kind==='motorcycle';
  const w=cone?.38:barrier?1.15:person ? 0.56 : small ? 0.62:2.36,L=cone?.38:barrier?.48:person ? 0.56 : small?1.96:bus?9.4:6.6,H=cone?.78:barrier?.92:person ? 1.72 : small?1.72:bus?3.15:3.1;
  const back=cone?.19:barrier?.24:person ? 0.28 : small ? 0.77:2.25,front=back-L,mid=(back+front)/2;
  function add(key,g,x,y,z,rx=0,ry=0,rz=0){
    g.rotateX(rx);g.rotateY(ry);g.rotateZ(rz);g.translate(x,y,z);
    if(g.index)g=g.toNonIndexed();
    if(!parts.has(key))parts.set(key,{p:[],n:[]});
    const a=parts.get(key);
    a.p.push(...g.attributes.position.array);a.n.push(...g.attributes.normal.array);
  }
  function box(key,x,y,z,a,b,c,rot=0){add(key,new T.BoxGeometry(a,b,c),x,y,z,rot);}
  function wheel(x,z,r,width){
    add('rubber',new T.CylinderGeometry(r,r,width,20),x,r,z,0,0,Math.PI/2);
    add('alloy',new T.CylinderGeometry(r*.58,r*.58,width+.018,16),x,r,z,0,0,Math.PI/2);
    add('trim',new T.CylinderGeometry(r*.29,r*.29,width+.03,10),x,r,z,0,0,Math.PI/2);
  }
  if(cone){
    // 3D 交通雪糕桶：黑色橡胶底座 + 亮橙色锥体 + 白色反光环
    box('rubber',0,.035,0,.38,.07,.38);
    add('orange',new T.CylinderGeometry(.045,.155,.68,14),0,.41,0);
    add('helmet',new T.CylinderGeometry(.082,.112,.14,14),0,.47,0);
    box('bodyMat',0,.4,0,.01,.01,.01);
  }else if(barrier){
    // 3D 施工水马/路障：底部宽座 + 橙红主体 + 白色反光横条
    box('rubber',0,.09,0,1.15,.18,.48);
    box('orange',0,.52,0,1.08,.72,.34);
    box('helmet',0,.62,0,1.10,.16,.36);
    box('bodyMat',0,.5,0,.01,.01,.01);
  }else if(person){
    // 3D standing/walking pedestrian silhouette (Tesla/ADS style)
    add('helmet',new T.SphereGeometry(.14,14,10),0,1.56,0);
    add('accent',new T.CylinderGeometry(.17,.14,.56,12),0,1.12,0);
    for(const s of [-1,1]){
      box('accent',s*.22,1.10,s*.04,.09,.46,.09,s*.16);
      box('trim',s*.09,.44,s*-.06,.11,.78,.12,s*-.12);
    }
    box('bodyMat',0,1.12,0,.01,.01,.01);
  }else if(small){
    box('trim',0,.783,.61,bike ? 0.2:.46,.087,.49);
    box('trim',0,.683,.61,.089,.26,.22,-.57);
    for(const z of [-.65,.65]){
      if(bike){
        add('rubber',new T.TorusGeometry(.31,.027,6,22),0,.34,z,0,Math.PI/2);
        for(let i=0;i<6;i++)box('alloy',0,.34,z,.012,.6,.012,i*Math.PI/6);
      }else wheel(0,z,.31,.17);
      box('trim',0,.53,z*.72,.075,.64,.08,-Math.sign(z)*.83);
    }
    box('bodyMat',0,.61,0,bike ? 0.08:.44,bike ? 0.08:.34,.92,.18);
    box('rubber',0,.82,.26,.31,.12,bike ? 0.25:.74);
    box('trim',0,.84,-.48,.07,.59,.07,.29);
    box('alloy',0,1.08,-.42,.64,.05,.06);
    add('bodyMat',new T.SphereGeometry(1,12,10).scale(.237,.374,.175),0,1.16,.07,-.28);
    add('helmet',new T.SphereGeometry(.187,16,10),0,1.62,-.046);
    box('glass',0,1.61,-.183,.31,.11,.1);
    for(const s of [-1,1]){
      box('trim',s*.16,.79,.034,.15,.16,.46,.25);
      box('rubber',s*.16,.53,-.11,.13,.47,.14,-.13);
      box('bodyMat',s*.22,1.21,-.195,.113,.116,.51,-.52);
    }
  }else{
    box('trim',0,.56,mid,w-.25,.34,L-.2);
    for(const s of [-1,1]){
      for(const z of [front+1.25,back-1.46])wheel(s*1.03,z,.46,.32);
      box('trim',s*1.25,1.87,front+.32,.19,.35,.2);
    }
    if(bus){
      box('bodyMat',0,1.10,mid,w,.92,L);
      box('glass',0,2.21,mid,w+.014,1.28,L+.02);
      box('bodyMat',0,2.95,mid,w,.21,L);
      box('alloy',0,3.09,mid,1.65,.18,3.5);
      for(const s of [-1,1]){
        for(let z=front+.2;z<back;z+=1.29)box('trim',s*1.194,2.21,z,.042,1.29,.086);
        box('accent',s*1.185,1.26,mid,.025,.12,L);
      }
      box('trim',0,2.54,back+.022,1.48,.32,.03);
      for(let j=0;j<5;j++)box('trim',0,.99+j*.087,back+.025,1.46,.039,.045);
    }else{
      box('bodyMat',0,1.13,front+.93,w,1.00,1.86);
      box('glass',0,1.98,front+.81,w+.014,.73,1.64);
      box('bodyMat',0,1.98,front+1.75,w,.73,.23);
      box('bodyMat',0,2.43,front+.96,w,.19,1.94);
      box('bodyMat',0,2.6,front+1.21,2.18,.53,1.32,-.32);
      box('alloy',0,1.98,mid+1.02,w,2.25,L-2.04);
      for(const s of [-1,1]){
        box('panel',s*.568,1.98,back+.022,1.095,2.13,.042);
        box('trim',s*.31,1.96,back+.058,.044,1.97,.043);
        for(const y of [1.16,1.94,2.73])box('alloy',s*1.02,y,back+.058,.18,.094,.053);
        for(let j=0;j<9;j++)box('panel',s*1.19,1.98,back-.25-j*.49,.036,2.14,.065);
      }
      box('trim',0,.48,back,2.24,.13,.17);
    }
    box('trim',0,.67,back,w,.24,.13);
    box('plate',0,.69,back+.08,.52,.17,.028);
    for(const s of [-1,1])box('hlMat',s*.87,.87,front-.018,.44,.14,.055);
  }
  const noLight=person||cone||barrier;
  const y=noLight ? 0.5 : small ? 0.78:bus?1.12:.68;
  for(const s of [-1,1]){
    if(noLight){
      box('tlMat',0,0,0,.001,.001,.001);
      box(s<0?'blLMat':'blRMat',0,0,0,.001,.001,.001);
    } else {
      box('tlMat',s*w*(small ? 0.135:.395),y,back+.093,small ? 0.11:.29,bus ? 0.6:.123,.06);
      box(s<0?'blLMat':'blRMat',s*w*(small ? 0.25:.45),y+.13,back+.135,small ? 0.088:.18,.08,.046);
    }
  }
  box('chmslMat',0,noLight ? 0 : small ? 0.85:H-.15,noLight ? 0 : back+.09,noLight ? .001 : small ? 0.14:.65,noLight ? .001 : .07,noLight ? .001 : .039);
  const geos={};
  for(const [key,a] of parts){
    const g=geos[key]=new T.BufferGeometry();
    g.setAttribute('position',new T.Float32BufferAttribute(a.p,3));
    g.setAttribute('normal',new T.Float32BufferAttribute(a.n,3));
  }
  return {geos,H,w,L,mid,y};
}
V.create=function(T,kind,shadow,red,amber){
  const t=templates[kind]||(templates[kind]=build(T,kind));
  const m={root:new T.Group(),height:t.H,fadeMats:[]};
  const colors={bodyMat:0x488ecc,rubber:0x141923,glass:0x1b3449,trim:0x354354,alloy:0xa7bbce,panel:0xe2edf3,accent:0x2ed6cd,helmet:0xf4f7fa,orange:0xff621a,plate:0x1873c1,tlMat:0xe63042,blLMat:0xffab26,blRMat:0xffab26,chmslMat:0xff3032,hlMat:0xffffff};
  for(const key in t.geos){
    const light=key.endsWith('Mat')&&key!=='bodyMat',dynamic=key.startsWith('bl')||key==='chmslMat';
    const mat=m[key]=light?new T.MeshBasicMaterial({color:colors[key],transparent:dynamic,opacity:dynamic?0:1}):new T.MeshStandardMaterial({color:colors[key],roughness:key==='glass' ? 0.21:.54,metalness:.23});
    if(!dynamic)m.fadeMats.push({mat,baseOpacity:1,baseTransparent:false});
    m.root.add(new T.Mesh(t.geos[key],mat));
  }
  m.shMat=new T.MeshBasicMaterial({map:shadow,transparent:true,depthWrite:false,opacity:shadow ? 0.8:0});
  const plane=new T.Mesh(new T.PlaneGeometry(t.w*1.72,t.L*1.28),m.shMat);
  plane.rotation.x=-Math.PI/2;plane.position.set(0,.023,t.mid);m.root.add(plane);
  for(const s of [-1,0,1]){
    const mat=new T.SpriteMaterial({map:s?amber:red,transparent:true,opacity:0,depthWrite:false,blending:T.AdditiveBlending});
    m[s<0?'blGlowLMat':s?'blGlowRMat':'brkGlowMat']=mat;
    const g=new T.Sprite(mat);g.position.set(s*t.w*.42,t.y,t.mid+t.L/2+.18);g.scale.set(t.w*(s ? 0.56:1.7),.92,1);m.root.add(g);
  }
  return m;
};
})(typeof window==='undefined'?module.exports.SrVision:window.SrVision);
