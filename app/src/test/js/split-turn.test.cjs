const {test}=require('node:test');
const assert=require('node:assert/strict');
const vm=require('node:vm');
const html=require('node:fs').readFileSync(__dirname+'/../../main/assets/sr_fusion.html','utf8');
const code=html.slice(html.indexOf('    var stepKey='),html.indexOf('    var didReset = explicitSnap'));
function rig(){
 const nav={srTripKey:'1',active:true,sdkActive:true,srStepKey:'1/1'};
 const c={followRampTurn:()=>null,target:{nav,ego:{}},smooth:{interDist:3,rampDist:null},vMps:12,nowMs:10,dt:.05,
   clamp:(v,a,b)=>Math.min(Math.max(v,a),b),isTurningType:()=>true,
   getIntersectionInfo:()=>({distM:3,turnType:'left'}),getRampInfo:()=>null};
 const run=new vm.Script(code);
 c.frame=()=>{c.nowMs+=50;run.runInNewContext(c);return c.smooth.liveTurn};
 return c;
}
test('late repeat of one turn ignored, following left turn accepted',()=>{
 const c=rig();
 assert.ok(c.frame());
 c.smooth.liveTurn.turnDist=50;c.smooth.exitP=1;
 assert.equal(c.frame(),null);
 for(let i=0;i<120;i++)assert.equal(c.frame(),null);
 c.target.nav.srStepKey='1/2';
 assert.equal(c.frame().key,'1/2');
});
test('no creeping through a junction while stopped, no stale turn after reroute',()=>{
 const c=rig();c.vMps=0;
 assert.ok(!c.frame());
 c.vMps=12;const d=c.frame().turnDist;
 c.vMps=0;assert.equal(c.frame().turnDist,d);
 c.target.nav.srTripKey='2';c.target.nav.srStepKey='';
 assert.equal(c.frame(),null);
});
test('renderer parses, no snapshot transition or rainbow rails',()=>{
 new vm.Script(html.split('<script>').at(-1).split('</script>')[0]);
 assert.doesNotMatch(html,/snapForFade|startTurnFade|fadeCanvas|strokePathEdgeRails\(rLeftPts/);
 assert.equal(html.match(/drawC3MainChevrons\(/g)?.length,1);
});
test('fixed exit point stays on same pavement as camera follows a left or right turn',()=>{
 const env={};vm.runInNewContext(html.slice(html.indexOf('  function exitTangent('),html.indexOf('  function drawExitLeg(')),env);
 for(const side of [-1,1]){
   const arc={arc:[{ts:1,tl:0,d:0},{ts:0,tl:side,d:30},{ts:0,tl:side,d:330}],
     sample:d=>({s:15,l:side*(d-15),ts:0,tl:side})};
   const road={pt:(s,l)=>({x:l,z:s,th:0}),turnArc:arc};
   for(const d of [0,10,29.9,30,30.1,50]){
     const frame=env.exitFrame({}, {x:side*(d-15),z:-15,yaw:side*Math.PI/2},road,d,null);
     assert.ok(Math.abs(frame.originX+frame.s*frame.join-15*side)<.001);
     assert.ok(Math.abs(frame.originZ+frame.c*frame.join-15)<.001);
   }
 }
});

function renderRig(){
 const env={target:{nav:{active:true,isExit:true,turnType:'right',distM:66},signal:null},
   clamp:(x,l,h)=>Math.min(h,Math.max(x,l)),lerp:(a,b,t)=>a+(b-a)*t};
 vm.runInNewContext(html.slice(html.indexOf('  function isTurningType('),html.indexOf('  function drawPoly(')),env);
 return env;
}
test('left, right and ramp start in occupied lane for 1–6 lanes, even during lateral motion',()=>{
 const e=renderRig();
 for(let n=1;n<=6;n++)for(let lane=0;lane<n;lane++)for(const shift of [-.55,0,.55]){
   const road={lw:3.55,leftOff:-(lane+.5)*3.55,rightOff:(n-lane-.5)*3.55,a0:shift};
   for(const side of [-1,1]){
     const tt=side<0?'left':'right';
     e.target.nav.turnType=tt;
     const start=e.maneuverStart(road,0);
     const ramp=e.getRampInfo(null);
     const turn=e.buildTurnArc(road,{turnType:tt,stopZ:.2,cwEnd:4.6,crossW:18},start,false);
     const branch=e.buildRampArc(road,ramp,start);
     for(const arc of [turn,branch]){
       assert.ok(Math.abs(arc.sample(0).l+shift)<.0001);
       assert.ok(arc.sample(50).l*side>0);
       for(let d=1;d<100;d++){
         const a=arc.sample(d-1),b=arc.sample(d);
         assert.ok(Math.hypot(a.l-b.l,a.s-b.s)<1.001);
         assert.ok(a.ts*b.ts+a.tl*b.tl>.82);
       }
     }
   }
 }
});
test('exit remains visible inside 60m, signed SDK deflection changes branch curvature',()=>{
 const e=renderRig();
 for(const distM of [200,66,59,21,4,0]) {
   e.target.nav.distM=distM;
   assert.ok(e.getRampInfo(null));
 }
 e.target.nav.srAngle=.2;
 const shallow=e.getRampInfo(null).sampleBranch(170,0);
 e.target.nav.srAngle=.8;
 assert.ok(e.getRampInfo(null).sampleBranch(170,0).dl>shallow.dl);
});
test('moving ramp projection stays on car from entry through the new road, without replacing the frame',()=>{
 const e=renderRig();
 e.smoothstep=x=>{const u=e.clamp(x,0,1);return u*u*(3-2*u)};
 vm.runInNewContext(html.slice(html.indexOf('  function rampRoad('),html.indexOf('  function exitTangent(')),e);
 for(const side of [-1,1])for(const angle of [.15,.56,1.15]){
   e.target.nav.srAngle=side*angle;
   const ramp=e.getRampInfo(null,66,side);
   const road={leftOff:-5.325,rightOff:5.325,pt:(s,l)=>({x:l,z:s,th:0})};
   const arc=road.turnArc=e.buildRampArc(road,ramp,0);
   const end=arc.mouth+105;
   let last;
   for(let d=.1;d<=end;d+=.5){
     const q=arc.sample(d), pose={x:q.l,z:-q.s,yaw:Math.atan2(q.tl,q.ts)};
     const out=e.rampRoad(road,road,pose,d,arc.mouth);
     const centre=out.pt(0,0);
     assert.ok(Math.hypot(centre.x,centre.z)<.001);
     const ahead=out.pt(20,0);
     if(last)assert.ok(Math.hypot(last.x-ahead.x,last.z-ahead.z)<1);
     if(d>arc.mouth+90)assert.ok(Math.abs(ahead.x)<.001 && Math.abs(ahead.z-20)<.001);
     last=ahead;
   }
 }
 const fn=html.slice(html.indexOf('  function drawRampLeg('),html.indexOf('  function exitTangent('));
 assert.doesNotMatch(fn,/clearRect|drawMapTerrain|drawImage|fadeCanvas/);
});
test('a close right turn survives advancing SDK steps before the ramp finishes',()=>{
 const e=renderRig();
 e.smoothstep=x=>e.clamp(x,0,1);
 vm.runInNewContext(html.slice(html.indexOf('  function followRampTurn('),html.indexOf('  function tick(nowMs)')),e);
 const lt={kind:'ramp',key:'1/4',turnDist:62};
 const right={turnType:'right',distM:37};
 assert.equal(e.followRampTurn(lt,'1/5',right,.05,20),null);
 for(let i=0;i<12;i++){lt.turnDist++;assert.equal(e.followRampTurn(lt,'1/5',right,.05,20),null)}
 let turn;
 for(let i=0;i<30 && !turn;i++){
   const prev=lt.next.remaining;
   lt.turnDist++;
   turn=e.followRampTurn(lt,'1/6',null,.05,20);
   assert.ok(prev-lt.next.remaining<1.4);
 }
 assert.ok(lt.next.remaining<=5.5);
 assert.equal(turn.turnType,'right');assert.equal(turn.key,'1/5');
 assert.equal(e.followRampTurn(turn,'1/6',null,.05,20),null);
});
test('corner camera follows the car from entry and finishes in the outgoing frame',()=>{
 const e={W:720,H:586,glCam:null,lerp:(a,b,t)=>a+(b-a)*t,smoothstep:t=>{t=Math.max(0,Math.min(1,t));return t*t*(3-2*t)}};
 vm.runInNewContext(html.slice(html.indexOf('  function getCamera('),html.indexOf('  function project(')),e);
 for(const side of [-1,1]){
   let last=0;
   for(let d=0;d<=68;d+=.5){
     e.smooth={turnDist:d,interCam:1,exitP:Math.min(1,d/53),camX:0};
     const car={x:d*side,z:-Math.min(d,9),yaw:side*Math.PI/2*Math.min(d/19,1)};
     const cam=e.getCamera({turnType:side<0?'left':'right'},car,null);
     const x=car.x-cam.camX,z=cam.camZ-car.z;
     assert.ok(Math.abs(Math.hypot(x,z)-cam.camBack)<1e-5);
     const yaw=Math.atan2(x,z);
     assert.ok(Math.abs(yaw-last)<.05);
     last=yaw;
   }
   assert.ok(Math.abs(last-side*Math.PI/2)<.001);
 }
});
test('shared pin order, bounds, host and coordinate system',()=>{
 const e={URL};
 vm.runInNewContext(html.slice(html.indexOf('  function sharedPin('),html.indexOf('  window.receivePlace=')),e);
 const a=e.sharedPin('SR\nhttps://uri.amap.com/marker?position=113.75,23.02&name=SR&coordinate=gaode');
 const t=e.sharedPin('https://apis.map.qq.com/uri/v1/marker?marker=coord:23.02,113.75;title:SR');
 for(const p of [a,t])assert.deepEqual([p.name,p.lat,p.lon],['SR',23.02,113.75]);
 for(const v of ['https://uri.amap.com/marker?position=23,113','https://uri.amap.com/marker?position=113,23&coordinate=gps','https://uri.amap.com.fake/marker?position=113,23','深圳北站'])assert.equal(e.sharedPin(v),null);
});
test('saved shortcuts survive reload, plan only, allow removal',()=>{
 const src=html.slice(html.indexOf('  var places ='),html.indexOf('  function sharedPin('))+
 html.slice(html.indexOf('  var routePoint='),html.indexOf('  function openSearchSheet()'));
 const store=new Map(),calls=[],el={},nodes={places:el,searchModal:{classList:{add(){}},querySelector:()=>({})},routeActions:{},sdkPlanBox:{style:{}},searchModalTitle:{}};
 const env={document:{getElementById:id=>nodes[id] || el},localStorage:{getItem:k=>store.get(k),setItem:(k,v)=>store.set(k,v)},
   escHtml:String,window:{NavBridge:{sdkPlanRoute:(s,mode)=>calls.push([JSON.parse(s).name,mode])}},
   sdkSearchMode:'dest',renderSdkPoiList(){},showHint(){}};
 const click=place=>el.onclick({target:{closest:()=>({dataset:{place}})}});
 const poi={name:'test',lat:23,lon:113};
 vm.runInNewContext(src,env);
 for(const k of ['home','work','fav']){env.placeMenu=poi;click(k)}
 vm.runInNewContext(src,env);
 for(const k of ['go-home','go-work','fav-0'])click(k);
 assert.deepEqual(calls,[['test',0],['test',0],['test',0]]);
 assert.match(nodes.routeActions.innerHTML,/发送地址/);
 assert.match(nodes.routeActions.innerHTML,/分享位置/);
 for(const [k,fn] of [['send','boxSend'],['share','sharePlace']]){
   let sent;
   env.window.NavBridge[fn]=s=>sent=JSON.parse(s);
   nodes.routeActions.onclick({target:{dataset:{action:k}}});
   assert.deepEqual(sent,poi);
 }
 for(const k of ['home','work','fav']){env.placeMenu=poi;click(k)}
 vm.runInNewContext(src,env);
 assert.equal(env.places.home,null);assert.equal(env.places.work,null);assert.equal(env.places.fav.length,0);
});
test('exit markings fixed relative to seam and directional arrows limited to overhead turns',()=>{
 const e=renderRig(), shapes=[];
 e.ctx={save(){},restore(){}};e.drawPoly=pts=>shapes.push(pts);
 e.smoothstep=x=>{x=e.clamp(x,0,1);return x*x*(3-2*x)};
 vm.runInNewContext(html.slice(html.indexOf('  function exitTangent('),html.indexOf('  function drawExitLeg(')),e);
 vm.runInNewContext(html.slice(html.indexOf('  function lanePaintDistance('),html.indexOf('  function drawViaductAndLanes(')),e);
 const road={lw:3.55,leftOff:-5.325,rightOff:5.325,a0:0,pt:(s,l)=>({x:l,z:s,th:0}),proj:(s,l)=>({x:l,y:s,s:4})};
 for(const turnType of ['left','right']){
   e.target.nav.turnType=turnType;
   const turn={turnType,stopZ:.2,cwEnd:4.6,crossW:18};
   road.turnArc=e.buildTurnArc(road,turn,0,false);
   for(let d=0;d<65;d+=.5){
     const f=e.exitFrame({}, {x:0,z:0,yaw:0},road,d,null);
     for(const scroll of [0,21,37,94])assert.ok(Math.abs(e.lanePaintDistance(f,scroll,8)+f.join)<1e-7);
   }
   for(const ramp of [null,e.getRampInfo(null)]){
     if(ramp)road.turnArc=e.buildRampArc(road,ramp,0);
     shapes.length=0;
     for(const cam of [{pano:0,exitP:0},{pano:1,exitP:1}])e.drawManeuverGuide(cam,road,turn,ramp,0,1);
     assert.equal(shapes.length,0);
     e.drawManeuverGuide({pano:.54,exitP:0},road,turn,ramp,0,1);
     assert.ok(shapes.length>=3);
     assert.ok(shapes.flat().every(p=>Number.isFinite(p.x+p.y)));
     assert.ok((turnType==='left'?-1:1)*shapes[0][0].x>0);
   }
 }
});
function fixturesRig(){
 const e=renderRig();
 e.smoothstep=x=>{x=e.clamp(x,0,1);return x*x*(3-2*x)};
 vm.runInNewContext(html.slice(html.indexOf('  function advanceFixtures('),html.indexOf('  function drawTrackedCameras(')),e);
 return e;
}
test('gantry passes behind ego after SDK drops the pin, stops with car, no repeated stale pin',()=>{
 const e=fixturesRig(),nav={active:true,srTripKey:'T',srStepKey:'T/2'},cam={kind:'monitor',distM:21};
 let state;
 const tick=(c,v)=>state=e.advanceFixtures(state,nav,c,null,v,.05,false);
 tick(cam,10);
 for(let i=0;i<20;i++)tick(cam,10);
 assert.equal(state.items[0].d,11);
 for(let i=0;i<60;i++)tick(null,0);
 assert.equal(state.items[0].d,11);
 nav.srStepKey='T/3';
 for(let i=0;i<32;i++)tick(null,10);
 assert.equal(state.items[0].d,-5);assert.equal(e.fixtureOpacity(state.items[0]),1);
 for(let i=0;i<120;i++)tick(cam,10);
 assert.equal(state.items.length,0);
});
test('near camera survives next pin, route reset discards both',()=>{
 const e=fixturesRig(),nav={active:true,srTripKey:'1'};
 let state=e.advanceFixtures(null,nav,{kind:'speed',distM:12},null,12,.05);
 state=e.advanceFixtures(state,nav,{kind:'speed',distM:95},null,12,.05);
 assert.equal(state.items.length,2);assert.ok(!state.items[1].retired);
 nav.srTripKey='2';
 assert.equal(e.advanceFixtures(state,nav,null,null,12,.05).items.length,0);
});
test('toll, tunnel and signal structures retain motion without stale signal phase',()=>{
 const e=fixturesRig();
 for(const kind of ['toll','tunnel','signal']){
   const nav={active:true,turnType:kind,distM:16,inTunnel:kind==='tunnel'};
   let state=e.advanceFixtures(null,nav,null,kind==='signal'?{distM:16,green:3}:null,10,.1);
   nav.turnType='straight';nav.inTunnel=false;
   for(let i=0;i<20;i++)state=e.advanceFixtures(state,nav,null,null,10,.1);
   assert.equal(state.items[0].d,-4);
   if(kind==='tunnel')assert.equal(state.exitDistance,-20);
   if(kind==='signal')assert.ok(!html.includes('sig:crossing.data'));
 }
});
test('road shoulders interpolate on both sides across lane count changes',()=>{
 const e=renderRig();
 vm.runInNewContext(html.slice(html.indexOf('  function laneEnvelope('),html.indexOf('  function buildRoadGeometry(')),e);
 let prev=e.laneEnvelope(null,3,1,0);
 for(const [n,idx] of [[7,4],[1,0],[4,1]]){
   for(let i=0;i<180;i++){
     const old={...prev};prev=e.laneEnvelope(prev,n,idx,1/30);
     for(const k of ['left','right'])assert.ok(Math.abs(prev[k]-old[k])<.05);
   }
   assert.equal(prev.left,idx);assert.equal(prev.right,n-idx-1);
 }
});
test('signals do not invent phases or turn early at a separate crossing',()=>{
 const e=renderRig();
 vm.runInNewContext(html.slice(html.indexOf('  function signalHeads('),html.indexOf('  function drawSignalBar(')),e);
 assert.equal(e.signalHeads({mapped:true}).length,0);
 assert.equal(e.signalHeads({leftRed:7,leftGreen:1}).length,0);
 assert.deepEqual(Array.from(e.signalHeads({uturnYellow:3,leftRed:4,green:6,rightYellow:2}),h=>h.index),[1,0,2,1]);
 e.target.nav={active:true,turnType:'right',distM:100,srStepKey:'2/4'};
 e.target.signal={mapped:true,distM:26,stepKey:'2/4'};
 assert.equal(e.getIntersectionInfo().turnType,'straight');
 e.target.signal.stepKey='1/4';assert.equal(e.getIntersectionInfo().sig,null);
 e.target.signal={mapped:true,distM:101,stepKey:'2/4'};assert.equal(e.getIntersectionInfo().turnType,'right');
});
test('stop line never borrows a colour from a different direction',()=>{
 const e=renderRig();
 vm.runInNewContext(html.slice(html.indexOf('  function signalHeads('),html.indexOf('  function drawSignalBar(')),e);
 const phase=(turnType,sig)=>e.signalPhase({turnType,sig});
 assert.equal(phase('right',{green:15}),-1);
 assert.equal(phase('uturn',{leftRed:3}),-1);
 assert.equal(phase('sharp_left',{leftYellow:2,red:9}),1);
 assert.equal(phase('straight',{green:4,rightRed:7}),2);
 assert.equal(phase('right',{rightRed:5}),0);
});
test('a mapped crossing comes before a later exit without initiating a turn',()=>{
 const e=renderRig();
 e.target.nav={active:true,isExit:true,turnType:'slight_right',distM:389,srStepKey:'1/4'};
 e.target.signal={mapped:true,distM:113,stepKey:'1/4'};
 const cross=e.getIntersectionInfo();
 assert.equal(cross.turnType,'straight');assert.equal(cross.distM,113);assert.equal(e.getRampInfo(cross),null);
 e.target.nav.distM=84;
 assert.equal(e.getIntersectionInfo(),null);assert.ok(e.getRampInfo(null));
});
test('paint stays under car across diagram hide and modulo boundary',()=>{
 const e={},cache=new Map(), arrows=[{advised:true},{advised:false}];
 vm.runInNewContext(html.slice(html.indexOf('  function pavementRows('),html.indexOf('  function drawPavement(')),e);
 for(let z=0;z<43;z++){
   let rows=e.pavementRows(cache,z,z===0?arrows:[]);
   assert.ok(rows.some(r=>r.z===14-z && r.arrows===arrows));
 }
 assert.equal(e.pavementRows(cache,300,[]).length,0);
});
test('animated path reaches from before turn to far exit on a skewed right',()=>{
 const e=renderRig(),shapes=[];
 e.ctx={save(){},restore(){}};e.drawPoly=pts=>shapes.push(pts[0]);
 e.smoothstep=x=>e.clamp(x,0,1);
 vm.runInNewContext(html.slice(html.indexOf('  function lanePaintDistance('),html.indexOf('  function drawViaductAndLanes(')),e);
 const road={lw:3.55,leftOff:-5.325,rightOff:5.325,a0:0,pt:(s,l)=>({x:l,z:s,th:0}),proj:(s,l)=>({x:l,y:s,s:4})};
 const turn={turnType:'right',stopZ:50,cwEnd:54.4,crossW:18,skew:.3};
 road.turnArc=e.buildTurnArc(road,turn,0,false);
 function draw(t){
   shapes.length=0;e.drawManeuverGuide({pano:1},road,turn,null,0,1,t);
   assert.ok(shapes.some(p=>p.x>160 && p.y>95));
   return shapes.filter(p=>p.y<42).at(-1).y;
 }
 assert.ok(Math.abs(draw(.2)-draw(.1)-.75)<1e-6);
});
test('arrival holds the last lanes and refreshes speed and warnings; moving telemetry wins',()=>{
 let refresh=0;
 const target={ego:{vKph:75,limitKph:60},nav:{active:true,sdkActive:true},laneCount:5,overtake:{}};
 const env={window:{},demoLcState:null,demoStickyLane:null,target,srPaused:false,modalPaused:false,scheduleTick(){},updateHudDom(){refresh++},clamp:(x,a,b)=>Math.min(b,Math.max(a,x))};
 const start=html.indexOf('  window.updateSr = function');
 vm.runInNewContext(html.slice(start,html.indexOf('\n  };',start)+5),env);
 env.window.updateSr({ego:{vKph:0},nav:{arrived:true},laneCount:3,overtake:{state:'warn'}});
 assert.equal(refresh,1);
 assert.equal(target.ego.vKph,0);
 assert.equal(target.ego.limitKph,0);
 assert.equal(target.nav.active,false);
 assert.equal(target.laneCount,5);
 assert.equal(target.overtake.state,'warn');
 env.window.updateSr({ego:{vKph:19},nav:{arrived:true}});
 assert.equal(target.ego.vKph,19);
 env.window.updateSr({nav:{arrived:false,active:true}});
 assert.equal(target.nav.arrived,false);
});
test('curved ribbon keeps advancing through the apex and across the exit seam',()=>{
 const e=renderRig();
 vm.runInNewContext(html.slice(html.indexOf('  function flowHue('),html.indexOf('  function flowStrip(')),e);
 for(let z=0;z<300;z++){
   assert.ok(e.flowHue(z+1,42)>e.flowHue(z,42));
   assert.equal(Math.round(e.flowHue(z,44)-e.flowHue(z,34)),10);
 }
 for(const side of [-1,1]){
   const road={leftOff:-5.325,rightOff:5.325,lw:3.55};
   const turn={turnType:side<0?'uturn':'right_uturn',stopZ:12,cwEnd:16.4,crossW:18};
   const path=e.buildTurnArc(road,turn,0,false);
   for(let d=1;d<45;d++){
     const a=path.sample(d-1),b=path.sample(d);
     assert.ok(a.ts*b.ts+a.tl*b.tl>.94);
     assert.ok(Math.hypot(b.l-a.l,b.s-a.s)>.97);
   }
   assert.ok(path.sample(40).ts<-.99 && path.sample(40).l*side>road.rightOff);
 }
 assert.doesNotMatch(html,/hueBaseFast|srSlip|channelEdge/);
});
test('uturn camera tracks car continuously and rampRoad never hooks back before turning',()=>{
 const e={W:360,H:480,glCam:null,lerp:(a,b,t)=>a+(b-a)*t,clamp:(x,l,h)=>Math.min(h,Math.max(x,l)),
   smoothstep:t=>{t=Math.max(0,Math.min(1,t));return t*t*(3-2*t)}};
 vm.runInNewContext(html.slice(html.indexOf('  function getCamera('),html.indexOf('  function project(')),e);
 for(const tt of ['uturn','right_uturn']){
   const sign=tt==='right_uturn'?1:-1;
   let prevYaw=0;
   for(let d=0.5;d<=48;d+=1){
     e.smooth={turnDist:d,interCam:1,exitP:Math.min(1,d/42),camX:0};
     const car={x:sign*8,z:-8,yaw:sign*Math.PI*Math.min(d/24,1)};
     const cam=e.getCamera({turnType:tt},car,null);
     assert.ok(Math.abs(cam.viewYaw-prevYaw)<0.22);
     prevYaw=cam.viewYaw;
   }
   assert.ok(Math.abs(prevYaw-sign*Math.PI)<0.01);
 }
 const r=renderRig();
 r.smoothstep=x=>{const u=r.clamp(x,0,1);return u*u*(3-2*u)};
 vm.runInNewContext(html.slice(html.indexOf('  function rampRoad('),html.indexOf('  function exitTangent(')),r);
 r.target.nav.srAngle=0.45;
 const ramp=r.getRampInfo(null,66,1);
 const road={leftOff:-5.325,rightOff:5.325,pt:(s,l)=>({x:l,z:s,th:0})};
 const arc=road.turnArc=r.buildRampArc(road,ramp,0);
 const q=arc.sample(5), pose={x:q.l,z:-q.s,yaw:Math.atan2(q.tl,q.ts)};
 const out=r.rampRoad(road,road,pose,5,arc.mouth);
 // 140m ahead on a right-curving ramp must curve right, never hook back left to x=0
 assert.ok(out.pt(140,0).x > 10);
 const lbl={};
 vm.runInNewContext(html.slice(html.indexOf('  function validRoadLabel('),html.indexOf('  function drawAsphaltChar(')),lbl);
 assert.equal(lbl.validRoadLabel('京港澳高速'),'京港澳高速');
 assert.equal(lbl.validRoadLabel('当前道路'),'');
 assert.equal(lbl.validRoadLabel('左转'),'');
 assert.equal(lbl.validRoadLabel('中州大道南三环立交桥东向西匝道'),'中州大道南三环立交桥东…');
});
test('menu displays version badge and OTA modal script parses cleanly',()=>{
 const scripts=[...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m=>m[1]);
 assert.ok(scripts.length>=1);
 for(const src of scripts) new Function(src);
 assert.ok(html.includes('id="sideVerLabel"'));
 assert.ok(html.includes("id: 'about'"));
 assert.ok(html.includes('id="otaModal"'));
 assert.ok(html.includes('window.onOtaState = function'));
 assert.ok(html.includes('data-custom="ota_check"'));
 assert.ok(html.includes('data-custom="ota_download"'));
 assert.ok(html.includes('data-custom="ota_install"'));
 assert.ok(!html.includes('if (isElevated && isHighway)'));
 assert.ok(html.includes('Highway & Viaduct Cobra-Head Streetlight Poles'));
 assert.ok(!html.includes('十进一'));
});
test('SR total-route progress bar handles SDK, mid-trip, fallback, degraded total, reroute and traffic colors',()=>{
 const env={window:{},clamp:(v,a,b)=>Math.min(Math.max(v,a),b)};
 vm.runInNewContext(html.slice(html.indexOf('  function computeNavProgress('),html.indexOf('  function updateHudDom(')),env);
 const np={total:0,srvTotal:0,trip:'',dest:'',lastRem:0,seenRem:false,prog:0};
 // 1) Start frame before first remainDistM must stay at 0 (never jump to 100%)
 assert.equal(env.computeNavProgress(np,{active:true,arrived:false,srTripKey:'1',destName:'A',totalDistM:10000,remainDistM:0}),0);
 // 2) Normal SDK progression 0% -> 25% -> 50% -> 95% -> arrived
 assert.equal(env.computeNavProgress(np,{active:true,arrived:false,srTripKey:'1',destName:'A',totalDistM:10000,remainDistM:10000}),0);
 assert.ok(Math.abs(env.computeNavProgress(np,{active:true,arrived:false,srTripKey:'1',destName:'A',totalDistM:10000,remainDistM:7500})-0.25)<1e-6);
 assert.ok(Math.abs(env.computeNavProgress(np,{active:true,arrived:false,srTripKey:'1',destName:'A',totalDistM:10000,remainDistM:5000})-0.50)<1e-6);
 assert.ok(Math.abs(env.computeNavProgress(np,{active:true,arrived:false,srTripKey:'1',destName:'A',totalDistM:10000,remainDistM:500})-0.95)<1e-6);
 assert.equal(env.computeNavProgress(np,{active:false,arrived:true,srTripKey:'1',destName:'A',totalDistM:10000,remainDistM:0}),1);
 // 3) Stop nav resets cleanly
 assert.equal(env.computeNavProgress(np,{active:false,arrived:false}),0);
 assert.equal(np.total,0);
 // 4) Mid-trip entry into standalone SR
 assert.ok(Math.abs(env.computeNavProgress(np,{active:true,arrived:false,srTripKey:'2',destName:'B',totalDistM:10000,remainDistM:4000})-0.60)<1e-6);
 // 5) Degraded source sending totalDistM === remainDistM every frame must NOT pin progress at 0
 const npDeg={total:0,srvTotal:0,trip:'',dest:'',lastRem:0,seenRem:false,prog:0};
 assert.equal(env.computeNavProgress(npDeg,{active:true,arrived:false,srTripKey:'',destName:'C',totalDistM:8000,remainDistM:8000}),0);
 assert.ok(Math.abs(env.computeNavProgress(npDeg,{active:true,arrived:false,srTripKey:'',destName:'C',totalDistM:6000,remainDistM:6000})-0.25)<1e-6);
 assert.ok(Math.abs(env.computeNavProgress(npDeg,{active:true,arrived:false,srTripKey:'',destName:'C',totalDistM:4000,remainDistM:4000})-0.50)<1e-6);
 // 6) Legacy/C3 mode without totalDistM latches initial remainDistM
 const npLeg={total:0,srvTotal:0,trip:'',dest:'',lastRem:0,seenRem:false,prog:0};
 assert.equal(env.computeNavProgress(npLeg,{active:true,arrived:false,srTripKey:'',destName:'D',totalDistM:0,remainDistM:8000}),0);
 assert.ok(Math.abs(env.computeNavProgress(npLeg,{active:true,arrived:false,srTripKey:'',destName:'D',totalDistM:0,remainDistM:2000})-0.75)<1e-6);
 // 7) Dynamic traffic segments (no hardcoded fake yellow block)
 assert.ok(html.includes('id="tbSegs"'));
 assert.ok(!html.includes('flex:1; background:#f59e0b;'));
 assert.equal(env.trafficStatusColor(1),'#16b978');
 assert.equal(env.trafficStatusColor(2),'#f59e0b');
 assert.equal(env.trafficStatusColor(3),'#ef4444');
});
test('multi-lane turns align outgoing road with cross-street curb from every lane, cars track turn arc and rainbow clips under lead car',()=>{
 const r=renderRig();
 const lw=3.55;
 r.smooth={laneCount:3,egoIdx:1,laneW:lw};
 for(const tt of ['left','right']){
   for(const n of [2,3,4,5]){
     r.smooth.laneCount=n;
     r.target.nav={active:true,isExit:false,turnType:tt,distM:25};
     for(let ego=0;ego<n;ego++){
       r.smooth.egoIdx=ego;
       const leftOff=-(ego+0.5)*lw, rightOff=(n-ego-0.5)*lw;
       const road={lw,leftOff,rightOff,pt:(s,l)=>({x:l,z:s,th:0})};
       const inter=r.getIntersectionInfo(25);
       const arc=r.buildTurnArc(road,inter,0);
       const exitS=arc.arc[arc.arc.length-1].s;
       const halfCW=inter.crossW*0.5;
       const midS=inter.cwEnd+halfCW;
       if(tt==='left'){
         // On 2 lanes (width 7.1m < min halfCrossW 9.0m), outgoing sits cleanly inside [midS, farZ]
         if(n*lw>=9.0){
           assert.ok(Math.abs((exitS+leftOff)-midS)<0.05,`left n=${n} ego=${ego} leftEdge=${exitS+leftOff} vs midS=${midS}`);
           assert.ok(Math.abs((exitS+rightOff)-inter.farZ)<0.05,`left n=${n} ego=${ego} rightEdge=${exitS+rightOff} vs farZ=${inter.farZ}`);
         }else{
           assert.ok(Math.abs((exitS+leftOff)-midS)<0.05,`left n=${n} ego=${ego} leftEdge=${exitS+leftOff} vs midS=${midS}`);
           assert.ok((exitS+rightOff)<=inter.farZ+0.05);
         }
       }else{
         if(n*lw>=9.0){
           assert.ok(Math.abs((exitS-leftOff)-midS)<0.05,`right n=${n} ego=${ego} leftEdge=${exitS-leftOff} vs midS=${midS}`);
           assert.ok(Math.abs((exitS-rightOff)-inter.cwEnd)<0.05,`right n=${n} ego=${ego} rightEdge=${exitS-rightOff} vs cwEnd=${inter.cwEnd}`);
         }else{
           assert.ok(Math.abs((exitS-leftOff)-midS)<0.05,`right n=${n} ego=${ego} leftEdge=${exitS-leftOff} vs midS=${midS}`);
           assert.ok((exitS-rightOff)>=inter.cwEnd-0.05);
         }
       }
     }
   }
 }
 assert.ok(html.includes('var inTurnArc = !!(smooth.turnDist > 0 && road.turnArc);'));
 assert.ok(html.includes('if (sc.missT > 0.38)'));
 assert.ok(html.includes('var cutZ = rainbowPath ? (sc.z - 0.35) : (sc.z - 1.65);'));
 assert.ok(html.includes('var leadArcCut = 1e9;'));
 assert.ok(html.includes('cam.leadArcCut = leadArcCut;'));
 assert.ok(html.includes('if(seam>-22){'));
});
test('next service area formatter, facility decoder, sorting and HUD wiring',()=>{
 const env={window:{},clamp:(v,a,b)=>Math.min(Math.max(v,a),b)};
 vm.runInNewContext(html.slice(html.indexOf('  function computeNavProgress('),html.indexOf('  function updateHudDom(')),env);
 assert.equal(env.formatServiceAreaDist(18420),'18.4公里');
 assert.equal(env.formatServiceAreaDist(125400),'125公里');
 assert.equal(env.formatServiceAreaDist(853),'850米');
 assert.equal(env.formatServiceAreaEta(720),'12分');
 assert.equal(env.formatServiceAreaEta(4500),'1时15分');
 assert.equal(env.formatServiceAreaEta(0),'');
 const facs=env.decodeServiceAreaFacilities(1|4|64|2);
 assert.deepEqual(Array.from(facs,f=>f.lbl),['加油','充电','卫生间','餐饮']);
 const list=env.normalizeServiceAreas({active:true,serviceAreas:[
   {name:'虎门服务区',distM:46200,timeSec:1680,detail:5},
   {name:'已过服务区',distM:10,timeSec:5,detail:1},
   {name:'东莞服务区',distM:18420,timeSec:720,detail:71,lat:22.98,lon:113.76},
   {name:'厚街服务区',distM:81000,timeSec:3000,detail:3},
   {name:'第四个服务区',distM:120000,timeSec:4200,detail:1}
 ]});
 assert.equal(list.length,3);
 assert.equal(list[0].name,'东莞服务区');
 assert.equal(list[1].name,'虎门服务区');
 assert.equal(list[2].name,'厚街服务区');
 assert.equal(env.normalizeServiceAreas({active:false,serviceAreas:[{name:'东莞服务区',distM:18420}]}).length,0);
 assert.ok(html.includes('id="sapaCard"'));
 assert.ok(html.includes('.sr-split .sapa-card'));
 assert.ok(!html.includes('.sr-split .sapa-card { display:none'));
});
test('V1.5.17 C3 HUD, gantry pillar outside emergency lane, all-road opposite lanes, offline service area',()=>{
 assert.ok(!html.includes('data-act="lane_left"'),'left lane change button removed');
 assert.ok(!html.includes('data-act="lane_right"'),'right lane change button removed');
 assert.ok(!html.includes('data-act="speed_down"'),'-5 button removed');
 assert.ok(!html.includes('data-act="speed_up"'),'+5 button removed');
 assert.ok(!html.includes('id="c3InfoCard"'),'bottom-right C3 info box removed');
 assert.ok(html.includes('id="btnOvtSq"') && html.includes('<button class="q-sq" id="btnRainbow"'),'rainbow toggle sits beside overtake toggle');
 assert.ok(html.includes('.ego-speed { font-size: 46px;') && html.includes('.cruise-col b { display: block; font-size: 27px;'),'top-right speed and cruise numbers enlarged');
 assert.ok(html.includes('var postROff=rOff + camEmgW*(1-narrow) + 1.15;'),'camera gantry right pillar outside road+emergency lane');
 assert.ok(html.includes('var hasOpp = !inter && oppCnt > 0;'),'opposite carriageway rendered on any road with oppLanes');
 assert.ok(html.includes('var offCurveProf = (!hasNavCurve && target.offline'),'offline 4m road curvature feeds far-road spline');
 const env={window:{},clamp:(v,a,b)=>Math.min(Math.max(v,a),b)};
 vm.runInNewContext(html.slice(html.indexOf('  function computeNavProgress('),html.indexOf('  function updateHudDom(')),env);
 const offSa=env.normalizeServiceAreas({active:false,serviceAreas:[{name:'西渡服务区',distM:8400,offline:true}]});
 assert.equal(offSa.length,1);
 assert.equal(offSa[0].name,'西渡服务区');
});
test('V1.5.18 Amap-style 5-zone portrait HUD, green lower-left sapa card & clean landscape/split baselines',()=>{
 assert.ok(html.includes('id="topLeftCol"') && html.includes('id="topRightCol"'),'flex top columns prevent alert/speed collisions');
 assert.ok(html.includes('id="botNavSummary"') && html.includes('id="btnBotStop"'),'portrait active nav floating bottom bar with stop & ETA');
 assert.ok(html.includes('id="btnOrientQ"'),'portrait right-side yellow-box quick stack includes orient toggle');
 assert.ok(html.includes('.sapa-next-strip'),'two-tier green highway service area card');
 assert.ok(html.includes("hudRoot.style.setProperty('--nav-h', navHStr)"),'dynamic --nav-h keeps portrait speed badge cleanly below nav card');
 assert.ok(html.includes('id="navCamBadge"'),'portrait top nav card integrates camera alert');
 assert.ok(html.includes('var ribAnchorS = (isTunnelNav && Number.isFinite(portalInS)) ? portalInS : (-rawScrollZ);'),'tunnel interior scrolls at exact vehicle speed with NaN guard');
 assert.ok(!html.includes('in-home-widget'),'legacy home widget code removed');
 assert.ok(html.includes("k: 'floating_window'"),'background floating window setting added');
});

test('position correction expands shoulders gradually without a lane-change glide',()=>{
 const e=renderRig();
 vm.runInNewContext(html.slice(html.indexOf('  function laneEnvelope('),html.indexOf('  function buildRoadGeometry(')),e);
 const start=()=>e.laneEnvelope(null,4,1,0);
 const correction=e.laneEnvelope(start(),4,2,1/30,'correct');
 assert.ok(correction.left>1 && correction.left<1.05);
 assert.ok(correction.right<2 && correction.right>1.95);
 assert.equal(e.laneEnvelope(start(),4,2,1/30,'cross').left,2);
 const frame=html.slice(html.indexOf('    var singleShift='),html.indexOf('    // Frame-locked continuous smoothstep'));
 for(const laneEvent of ['correct','cross']){
   const smooth={sides:start(),lastEgoLaneIdx:1,laneW:3.5,laneGlideX:0};
   vm.runInNewContext(frame,{...e,smooth,target:{ego:{},laneCount:4,egoLaneIdx:2,laneEvent},dt:.033});
   assert.equal(smooth.laneGlideX>0,laneEvent==='cross');
 }
});

test('mapped turn uses light position and keeps geometry without a phase through 90s of idle and SDK handoff',()=>{
 const e=fixturesRig(),nav=e.target.nav;
 Object.assign(nav,{isExit:false,srTripKey:'a',srStepKey:'a/2',turnType:'left',distM:28});
 e.target.signal={mapped:true,distM:12,stepKey:'a/2',red:7};
 const raw=e.getIntersectionInfo();
 assert.equal(raw.distM,12);
 let state=e.advanceFixtures(null,nav,null,e.target.signal,0,.1);
 let inter=e.retainCrossing(state,raw,nav,true,null);
 assert.ok(Math.abs(inter.stopZ-2.65)<.001);
 e.target.signal=null;
 nav.srStepKey='';
 for(let i=0;i<901;i++){
   if(i===100)nav.srStepKey='a/3';
   state=e.advanceFixtures(state,nav,null,null,0,.1);
   inter=e.retainCrossing(state,null,nav,true,null);
   assert.equal(inter.turnType,'left');
   assert.equal(inter.sig.red,undefined);
   assert.ok(Math.abs(inter.stopZ-2.65)<.001);
 }
 for(let i=0;i<3;i++){
   const before=inter.stopZ;
   state=e.advanceFixtures(state,nav,null,null,2,.1);
   inter=e.retainCrossing(state,null,nav,false,null);
   assert.ok(Math.abs(before-inter.stopZ-.2)<.001);
   inter=e.retainCrossing(state,null,nav,true,null);
 }
 nav.srTripKey='b';
 state=e.advanceFixtures(state,nav,null,null,0,.1);
 assert.equal(e.retainCrossing(state,null,nav,true,null),null);
});
test('bounded stationary correction and independent next light',()=>{
 const e=fixturesRig(),nav={active:true,srTripKey:'A',turnType:'straight'};
 let st=e.advanceFixtures(null,nav,{distM:14},null,0,.1);
 st=e.advanceFixtures(st,nav,{distM:10},null,0,.1);
 for(let i=0;i<60;i++)st=e.advanceFixtures(st,nav,null,null,0,.1);
 assert.ok(Math.abs(st.items[0].d-10)<.01);
 st=e.advanceFixtures(st,nav,null,{distM:11,mapped:true},0,.1);
 st=e.advanceFixtures(st,nav,null,{distM:65,mapped:true},0,.1);
 assert.equal(st.items.filter(f=>f.kind==='signal').length,2);
});
test('exit projection starts at tangent and matches new curvature and width after 24 metres',()=>{
 const e=fixturesRig();
 vm.runInNewContext(html.slice(html.indexOf('  function joinExitRoad('),html.indexOf('  function exitFrame(')),e);
 for(const [from,to] of [[2,3],[3,2],[4,2],[2,5]]){
   const seam=from*3;
   const road={pt:z=>({x:z*z*.002,z,th:Math.atan(.004*z)})};
   const out=e.joinExitRoad(road,seam);
   for(let lane=0;lane<=to;lane++){
     const l=(lane-.5)*3.55;
     const a=out.pt(seam,l),b=out.pt(seam+24,l),q=road.pt(seam+24);
     assert.equal(a.x,l);assert.equal(a.z,seam);assert.equal(a.th,0);
     assert.ok(Math.abs(b.x-q.x-l*Math.cos(q.th))<1e-6);
     assert.ok(Math.abs(b.th-q.th)<1e-6);
   }
 }
});
test('replay clock tracks 5x with 60 km/h displayed and normal driving stops immediately',()=>{
 const e=fixturesRig(),nav=e.target.nav;
 vm.runInNewContext(html.slice(html.indexOf('  function travelSpeed('),html.indexOf('  function tick(nowMs)')),e);
 Object.assign(nav,{sdkEmulator:true,simBase:60,simRate:5,isExit:false,turnType:'straight',distM:1400,srTripKey:'sim'});
 const speed=e.travelSpeed(nav,{vKph:60},60);
 assert.ok(Math.abs(speed-300/3.6)<.001);
 assert.equal(e.travelSpeed({active:true},{vKph:0},12),0);
 const pin=e.target.signal={mapped:true,distM:204};
 let st,inter;
 for(let i=0;i<80;i++){
   st=e.advanceFixtures(st,nav,null,pin,speed,.05);
   inter=e.retainCrossing(st,e.getIntersectionInfo(),nav,false,null);
   if(i===45)assert.ok(inter.distM>15 && inter.distM<18);
 }
 assert.equal(inter,null);
});
