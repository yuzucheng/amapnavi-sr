const {test}=require('node:test');
const assert=require('node:assert/strict');
const vm=require('node:vm');
const html=require('node:fs').readFileSync(__dirname+'/../../main/assets/sr_fusion.html','utf8');
function rig(){
 const events=[],nodes={},ops=[],timers=[];
 function element(id){
  return nodes[id] ||= {value:'',hidden:false,addEventListener(){},querySelector(){return {}},classList:{toggle(){}}};
 }
 const win={onSdkPoiResults:r=>ops.push(r.items.map(p=>p.name))};
 const bridge=win.NavBridge={xzAction:(...a)=>events.push(a),sdkPlanRoute:(p,mode)=>{ops.push([JSON.parse(p).name,mode]);nav.dest=JSON.parse(p);},
 sdkStartNav:(...p)=>ops.push(p),sdkUpdatePrefs:p=>ops.push(JSON.parse(p)),sdkSelectRoute:i=>ops.push(i)};
 const nav={hasKey:true,routes:[{routeId:17,lengthM:1111,timeSec:200,toll:2}]};
 const e={window:win,document:{getElementById:element},sdkNavState:nav,pullSdkNavState(){},openSearchSheet(){},triggerPoiSearch:q=>ops.push(q),setTimeout(f,t){timers.push([f,t]);return timers.length},clearTimeout(){},renderSdkPoiList(){},closeModal(){},places:{}};
 vm.runInNewContext(html.slice(html.indexOf('  // XiaoZhi v1.'),html.indexOf('  // 语音搜索目的地')),e);
 element('xzEntry').onclick();
 assert.ok(events.some(([op])=>op==='open'));
 win.xzReceive({type:'activate',text:'test'});
 function say(text){win.xzReceive({type:'localText',text})}
 function done(){win.xzReceive({type:'localDone'});timers.at(-1)[0]()}
 return {win,events,nodes,ops,nav,say,done,bridge};
}
function station(){
 const t=rig();
 t.say('导航道附近的火车站');
 assert.equal(t.ops[0],'火车站');
 t.win.onSdkPoiResults({query:'别的搜索',items:[{name:'错误结果'}]});
 assert.equal(t.ops.length,1);
 t.win.onSdkPoiResults({query:'火车站',items:[{name:'甲站',distanceM:3600,lat:21,lon:110},{name:'乙站',distanceM:700,lat:22,lon:113}]});
 assert.deepEqual(t.ops[1],['甲站','乙站']);
 t.done();
 return t;
}
test('云端尚未绑定时自动使用导航识别，第二个只规划，确认才启动',()=>{
 const t=station();t.say('第二个');
 assert.deepEqual(t.ops[2],['乙站',0]);t.done();t.say('开始导航');
 assert.deepEqual(t.ops[3],[false,false]);
 assert.ok(t.events.every(([k])=>!['send','self','mic'].includes(k)));
});
test('不执行否定指令，最近候选依据高德距离，过期目的地不能开始',()=>{
 let t=station();t.say('不要第二个');assert.equal(t.ops.length,2);
 t=station();t.say('最近的那个');assert.deepEqual(t.ops[2],['乙站',0]);
 t.done();t.nav.dest={lat:3,lon:4};t.say('开始导航');assert.equal(t.ops.length,3);
});
test('语音关闭后迟到的识别结果不触发高德搜索',()=>{
 const t=rig();t.win.xzDismiss();t.say('火车站');assert.equal(t.ops.length,0);
});
test('分屏与全屏共用路口信号提示，未知相位不生成颜色或秒数',()=>{
 const node={classList:{add(){node.visible=true},remove(){node.visible=false}}};
 const code=html.slice(html.indexOf('    // Traffic light pill'),html.indexOf('    // Consecutive next-next turn pill'));
 const e={h:{signalPill:node},target:{signal:{mapped:true,distM:88,stepKey:'7/8'}},n:{srStepKey:'7/8'},hudHtml(el,s){el.html=s}};
 vm.runInNewContext(code,e);assert.equal(node.visible,true);assert.equal(node.html,'信号灯路口 · 88 m');
 e.n.srStepKey='7/9';vm.runInNewContext(code,e);assert.equal(node.visible,false);
 assert.ok(!html.includes('.sr-split .signal-pill, .sr-split .road-pill'));
});

function wakeRig(saved){
 const calls=[],nodes={},jobs=new Map();let seq=0;
 const element=id=>nodes[id]??={hidden:true,value:'',classList:{toggle(){}}};
 const win={NavBridge:{xzAction:(op,arg)=>calls.push([op,arg]),xzWake:v=>calls.push(['wake',v])},
   localStorage:{getItem:()=>saved,setItem:(_,v)=>saved=v},onSdkPoiResults(){}};
 const nav={navigating:true,hasKey:true,prefs:{innerVoice:true},dest:{name:'甲站',lat:23,lon:112}};
 for(const k of ['sdkStopNav','sdkRecalcRoute','sdkReadTraffic','sdkToggleVoice','sdkSwitchParallelRoad','boxSend','sdkPlanRoute'])win.NavBridge[k]=(...args)=>calls.push([k,...args]);
 const env={window:win,sdkNavState:nav,pullSdkNavState(){},places:{home:nav.dest},applyThemePref:m=>calls.push(['theme',m]),updateHudDom(){},document:{getElementById:element},openSearchSheet(){throw Error('不能打开搜索页')},
   setTimeout(f,t){jobs.set(++seq,[f,t]);return seq},clearTimeout(i){jobs.delete(i)},showHint(){}};
 vm.runInNewContext(html.slice(html.indexOf('  // XiaoZhi v1.'),html.indexOf('  // 语音搜索目的地')),env);
 function tick(ms){for(const [key,[f,t]] of Array.from(jobs)){if(t===ms&&jobs.delete(key))f()}}
 return {calls,nodes,tick,emit:(type,text,props)=>win.xzReceive({type,text,...props}),saved:()=>saved};
}
test('前台两次本地唤醒不打开路线页，关闭后复位，后台忽略迟到事件',()=>{
 const t=wakeRig();
 t.tick(1500);
 assert.deepEqual(t.calls,[['wake',true]]);
 for(let i=0;i<2;i++){
   t.emit('awakened');t.emit('awakened');
   t.emit('connected');t.emit('hello','',{session_id:'test'});
   assert.equal(t.calls.filter(c=>c[0]==='mic').length,i+1);
   assert.equal(t.nodes.xzBar.hidden,false);
   t.nodes.xzExit.onclick();t.tick(500);
   assert.equal(t.nodes.xzBar.hidden,true);
   assert.deepEqual(t.calls.at(-1),['wake',true]);
 }
 t.emit('background');t.emit('awakened');t.tick(500);
 assert.equal(t.calls.filter(c=>c[0]==='mic').length,2);
 t.emit('foreground');t.tick(500);
 assert.deepEqual(t.calls.at(-1),['wake',true]);
 assert.ok(!t.calls.some(c=>c[0]==='localListen'));
});
test('未听清、临时占用后恢复唤醒，主动关闭后下次启动保持关闭',()=>{
 const t=wakeRig();t.tick(1500);t.emit('wakeBusy');t.tick(3500);
 assert.deepEqual(t.calls.at(-1),['wake',true]);
 t.emit('awakened');t.emit('activate','test');t.emit('localText','');t.tick(5200);t.tick(500);
 assert.deepEqual(t.calls.at(-1),['wake',true]);
 t.emit('awakened');t.emit('hello','',{session_id:'test'});t.nodes.xzWake.onclick();t.tick(500);
 assert.equal(t.saved(),'off');
 const again=wakeRig(t.saved());again.tick(1500);
 assert.equal(again.calls.length,0);
});
test('小智连上自动对话，播报中直接插话时中止旧声音，不接受过期结束通知',()=>{
 const t=wakeRig();t.tick(1500);t.emit('awakened');t.emit('connected');
 t.emit('hello','',{session_id:'session1'});
 const count=k=>t.calls.filter(c=>c[0]===k).length;
 assert.equal(count('mic'),1);
 t.emit('stt','附近的火车站');t.emit('tts','',{state:'start'});
 assert.ok(t.nodes.xzTalk.hidden);
 assert.equal(count('monitor'),1);
 t.emit('awakened');assert.equal(count('flush'),0);
 t.emit('bargeIn');t.emit('bargeIn');
 assert.equal(count('flush'),1);
 assert.ok(t.calls.some(([op,data])=>op==='send'&&JSON.parse(data).type==='abort'));
 assert.equal(count('mic'),2);
 t.emit('tts','',{state:'stop'});t.emit('drained');
 assert.equal(count('drain'),0);assert.equal(count('mic'),2);
 t.emit('stt','附近的加油站');t.emit('tts','',{state:'start'});t.emit('tts','',{state:'stop'});
 assert.equal(count('drain'),1);t.emit('drained');assert.equal(count('mic'),3);
 assert.equal(t.calls.filter(([op,s])=>op==='send'&&JSON.parse(s).type==='abort').length,1);
 t.emit('stt','再见');t.tick(500);assert.deepEqual(t.calls.at(-1),['wake',true]);
});
test('常用指令在收到识别文本后直接执行，工具回调不能重复执行',()=>{
 for(const [text,op,arg] of [['帮我切换到夜间模式','theme','night'],['交换位置','split','swap'],['只看地图','split','mapOnly'],['只看SR','split','srOnly'],['播报前方路况','sdkReadTraffic'],['切换主辅路','sdkSwitchParallelRoad'],['静音','sdkToggleVoice'],['重新规划路线','sdkRecalcRoute'],['结束导航','sdkStopNav'],['发到车机','boxSend'],['回家','sdkPlanRoute']]){
  const t=wakeRig();t.tick(1500);t.emit('awakened');t.emit('hello','',{session_id:'test'});
  t.emit('stt',text);
  t.emit('mcp','',{payload:{id:7,method:'tools/call',params:{name:'navigation.control'}}});
  const a=t.calls.filter(c=>c[0]===op);assert.equal(a.length,1,text);if(arg)assert.equal(a[0][1],arg);
 }
});
test('拒绝否定指令、无序号目的地和未要求的发送',()=>{
 for(const text of ['不要结束导航','别发到车机','第三个发到车机','导航到附近火车站']){
  const t=wakeRig();t.tick(1500);t.emit('awakened');t.emit('hello','',{session_id:'test'});
  t.emit('stt',text);
  assert.equal(t.calls.filter(c=>['sdkStopNav','boxSend'].includes(c[0])).length,0);
 }
});
