'use strict';

const exerciseFiles={
  'analysis.docx':'演训数据分析.docx','quality.pdf':'数据质量报告.pdf','results.xlsx':'能力指标计算结果.xlsx',
  'fit.docx':'模板适配分析.docx','outline.docx':'报告目录方案.docx','mapping.xlsx':'章节材料映射.xlsx'
};
const stageExpansion=new Map();
function exerciseFile(name){
  const a=el('a',exerciseFiles[name],'exercise-file');a.href=endpoint()+'/artifacts/'+name;
  a.download=exerciseFiles[name];return a;
}
function exerciseStage(parent,key,title,summary,steps){
  const details=el('details',null,'exercise-stage'),heading=el('summary'),line=el('span');
  const stateKey=report.id+'/'+key;details.open=stageExpansion.get(stateKey)??true;
  line.append(el('strong',title),el('small',details.open?'收起 ⌃':'展开 ⌄'));
  heading.append(line,el('p',summary));details.append(heading);
  details.ontoggle=()=>{stageExpansion.set(stateKey,details.open);line.lastChild.textContent=details.open?'收起 ⌃':'展开 ⌄';};
  const list=el('ol');
  for(const [label,text,file] of steps){
    const item=el('li');item.append(el('h3',label));
    if(Array.isArray(text)){
      for(const s of text){const line=el('p',null,'plan-adjustment');line.append(el('strong',s.title),document.createTextNode('　'+s.reason));item.append(line);}
    }else item.append(el('p',text));
    if(file)item.append(exerciseFile(file));list.append(item);
  }
  details.append(list);parent.append(details);return details;
}
function showExerciseData(){
  const x=report.exercise;
  openDrawer('exercise-data','数据解析结果',x.total+' 条演训记录 · '+x.batches.length+' 份材料');
  for(const b of x.batches){
    const section=el('section',null,'analysis-source');section.append(el('h3',b.name));
    section.append(el('p',[b.scope,b.year?b.year+' 年':'',b.definition,b.key?b.count+' 条记录':'',b.rate==null?'':b.rate+'%（已登记）'].filter(Boolean).join(' · ')));
    for(const issue of b.issues||[])section.append(el('p','原件第 '+issue.row+' 行 · '+issue.recordId+' · '+issue.problem));
    section.append(button('查看材料原文',()=>showMaterial(b.id,'sources')));$('drawer-content').append(section);
  }
}
function renderExerciseStages(parent,files){
  const x=report.exercise,b=x.batches,outline=x.mapping;
  const total=scope=>b.filter(s=>s.scope===scope).reduce((a,s)=>a+s.count,0);
  const reused=b.filter(s=>s.rate!=null && s.scope!=='排除');
  const missing=b.reduce((n,s)=>n+(s.missingReferences||0),0),invalid=b.reduce((n,s)=>n+(s.invalidRows||0),0);
  const scopes=['本场','同口径历史','背景','排除'].map(k=>k+' '+total(k)+' 条').join('，');
  const dataStage=exerciseStage(parent,'data','演训数据智能解析',x.total+' 条记录已按年度、场次和口径完成核对。'+scopes+'。',[
    ['载入所选跨年度演训数据',b.filter(s=>s.key).map(s=>s.year+' 年 · '+s.key+' · '+s.count+' 条').join('；'),'analysis.docx'],
    ['识别数据结构与质量状态','按记录编号、年度、场次、口径和复核单号建索引。结构异常 '+invalid+' 条，缺少复核单号 '+missing+' 条。','quality.pdf'],
    ['检索并复用既有评估结果',reused.length?reused.map(s=>s.year+' 年首次解决率 '+s.rate+'%（'+s.definition+'）').join('，')+'。已按场次、口径和原件版本匹配模拟登记册。':'本次材料没有匹配的已登记结果。','results.xlsx'],
    ['按报告意图筛选适用数据',scopes+'。背景仅进入口径说明；无关场次不会进入起草材料。']
  ]);
  dataStage.append(button('查看数据解析结果',showExerciseData));
  const state='已采用'+x.template+'，共 '+outline.length+' 章，'+x.covered+' 章材料已覆盖，'+(outline.length-x.covered)+' 章待补充。';
  const adjustments=outline.filter(s=>!s.reason.startsWith('沿用'));
  const planStage=exerciseStage(parent,'plan','报告方案智能策划',state,[
    ['推荐一个最适合的报告模板',x.recommended+'。'+x.reason,'fit.docx'],
    ['说明推荐依据与适用边界','直接依据为读者咨询台登记与复核材料。到馆人数仅供说明口径差异，责任归属需另行举证。'],
    ['动态规划报告章节结构',adjustments.length?adjustments:'沿用基础章节。','outline.docx'],
    ['补全章节编写材料',outline.filter(s=>s.gap).map(s=>s.title+'：'+s.gap).join('；')||'各章节已有可用的材料。','mapping.xlsx']
  ]);
  planStage.append(button('查看推荐方案',()=>viewTab('plan')));
  for(const name of Object.keys(exerciseFiles))files.append(exerciseFile(name));
}
function evidenceAction(mode,text,file){
  return run('正在重新校验章节材料…',async()=>{
    await savePending();let materialId;
    if(file){
      const m=await (await request(api+'/materials?filename='+encodeURIComponent(file.name),{method:'POST',body:file})).json();materialId=m.id;
    }
    const data=await send(endpoint()+'/evidence','POST',{mode,text,materialId,revision:report.revision});
    await refreshMaterials();updateReport(data);
    notice(data.exercise.covered===data.sections.length?'材料已覆盖，可以采用方案。':'材料已保存，仍有待补充章节。');
  });
}
function drawExercisePlan(){
  const root=$('exercise-plan'),x=report.exercise;root.replaceChildren();root.hidden=!x;
  $('plan-gate').hidden=!x;if(!x)return;
  const grid=el('div',null,'exercise-metrics');
  const card=(label,content,sub)=>{const d=el('div');d.append(el('small',label),content,el('small',sub));grid.append(d);return d;};
  const select=el('select');select.setAttribute('aria-label','报告内容模板');
  for(const [value,title] of [['auto',x.recommended+'（Agent 推荐）'],['compare','跨年度复盘评估报告'],['single','单场服务评估报告']])select.add(new Option(title,value));
  select.value=x.choice;select.onchange=()=>run('正在重新规划章节…',async()=>{
    const choice=select.value;await savePending();updateReport(await send(endpoint(),'PUT',{revision:report.revision,exerciseChoice:choice}));
  });
  card('报告模板',select,x.reason);card('章节结构',el('strong',x.mapping.length+' 章'),'可调整章节与顺序');
  const gaps=x.mapping.filter(m=>m.gap);
  $('plan-gate').textContent=gaps.length?'仍有 '+gaps.length+' 章待补材料':'全部章节材料已覆盖';
  const coverage=card('材料覆盖',el('strong',x.covered+'/'+x.mapping.length),gaps.length?gaps.length+' 项待处理':'已覆盖');
  coverage.classList.toggle('gap',!!gaps.length);root.append(grid);
  if(gaps.length){
    const panel=el('section',null,'exercise-gaps');panel.append(el('h3','方案还需处理 '+gaps.length+' 项材料缺口'));
    for(const g of gaps){
      const div=el('div');div.append(el('strong',g.title),el('p',g.gap));
      if(g.sectionId==='custom-reader-history'){
        div.append(el('p','跨年合并可能掩盖分母差异。请补充同口径核对表或已复核的变化说明。'),button('由 Agent 自动补充',()=>evidenceAction('auto')));
      }
      div.append(button('定位章节',()=>locateSection(g.sectionId)));
      panel.append(div);
    }root.append(panel);
  }
  const form=el('section',null,'exercise-supplement');form.append(el('strong','补充材料'));
  const input=el('textarea');input.rows=2;input.placeholder='填写时间范围、指标口径、变化事实及资料来源';input.setAttribute('aria-label','补充材料说明');
  const upload=el('input');upload.type='file';upload.accept='.docx,.pdf,.xlsx,.csv,.txt,.md';upload.hidden=true;
  upload.onchange=()=>{if(upload.files.length)evidenceAction('file',null,upload.files[0]);};
  form.append(input,button('添加文字说明',()=>evidenceAction('text',input.value)),button('上传本地材料',()=>upload.click()),upload);
  for(const e of x.evidence.filter(e=>report.materialIds.includes(e.id))){
    const origin={auto:'资料库自动补充',text:'文字说明',file:'本地文件',selected:'已选材料'}[e.mode];
    form.append(button([origin,e.name,e.validation].filter(Boolean).join(' · '),()=>showMaterial(e.id,'sources'),'evidence-receipt'));
  }
  root.append(form);
}
