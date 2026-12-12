package dev.oseer.dashboard;

/**
 * The run board: one screen to say what to do, see who does each stage, change a model or a
 * reviewer for this run only, preview and start. English only, by decision: it carries no
 * message keys, so the page's language never changes it.
 *
 * Choices are never saved. Preview sends {@code use}, {@code model} and {@code effort} only
 * for a stage the person changed, so an untouched board leaves policy defaults — and stages
 * such as prepare — alone. A cast that does not honour a change is refused
 * ({@code model_drift}). Drag rules live in {@code canDrop} so more can be added.
 */
final class PipelineBoardUi {
    private PipelineBoardUi() {}

    static final String CSS = """
            #board{--b-bg:#12151c;--b-card:#191d26;--b-ink:#e8eaf0;--b-muted:#9aa3b2;--b-line:#2b3140;--b-accent:#8b93ff;--b-accent-ink:#0f1115;
            --b-run:#2563eb;--b-wait:#d97706;--b-ok:#059669;--b-bad:#dc2626;--b-radius:14px;display:grid;grid-template-columns:minmax(0,1fr) 300px;gap:20px;
            font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;color:var(--b-ink);padding:4px 0 120px}

            #board .b-main{display:flex;flex-direction:column;gap:18px;min-width:0}
            #board .b-card{background:var(--b-card);border:1px solid var(--b-line);border-radius:var(--b-radius);padding:18px 20px;box-shadow:0 1px 2px rgba(0,0,0,.25)}
            #board h2{font-size:13px;letter-spacing:.06em;text-transform:uppercase;color:var(--b-muted);margin:0 0 10px;font-weight:600}
            #board .b-goal textarea{width:100%;box-sizing:border-box;min-height:92px;font:inherit;font-size:17px;padding:12px 14px;border:1px solid var(--b-line);border-radius:10px;background:transparent;color:inherit;resize:vertical}
            #board .b-row{display:flex;flex-wrap:wrap;gap:12px;align-items:end;margin-top:12px}
            #board .b-row label{flex:0 1 auto;max-width:100%}#board .b-row label.b-project-field{flex:1 1 340px;max-width:560px}#board .b-row input:not([type=checkbox]){width:100%;box-sizing:border-box}
            #board #board-project{width:100%}
            #board label{display:flex;flex-direction:column;gap:4px;font-size:12px;color:var(--b-muted)}
            #board input,#board select{font:inherit;font-size:14px;color:inherit;background:var(--b-card);border:1px solid var(--b-line);border-radius:8px;padding:6px 8px;min-width:0}
            #board details summary{cursor:pointer;color:var(--b-muted);font-size:13px;margin-top:10px}
            #board .b-pipeline{display:flex;flex-wrap:wrap;gap:14px;align-items:stretch}
            #board .b-stage{flex:1 1 260px;max-width:360px;background:var(--b-card);border:1px solid var(--b-line);border-radius:var(--b-radius);padding:14px;display:flex;flex-direction:column;gap:10px;position:relative}
            #board .b-stage.b-check{flex:0 1 150px;justify-content:center;align-items:flex-start;background:transparent;border-style:dashed}
            #board .b-stage.b-check h3{font-size:14px;color:var(--b-muted)}
            #board .b-stage.b-changed::after{content:"";position:absolute;top:12px;right:12px;width:8px;height:8px;border-radius:50%;background:var(--b-accent)}
            #board .b-stage.b-blocked{border-color:var(--b-wait);box-shadow:0 0 0 2px rgba(217,119,6,.15)}
            #board .b-stage h3{margin:0;font-size:16px}
            #board .b-cap{font-size:12px;color:var(--b-muted)}
            #board .b-slot{border:1px solid var(--b-line);border-radius:10px;padding:10px;display:flex;flex-direction:column;gap:8px;background:var(--b-bg)}
            #board .b-slot.b-primary{border-color:var(--b-accent);background:transparent}
            #board .b-slot[draggable=true]{cursor:grab}
            #board .b-slot.b-over{outline:2px dashed var(--b-accent);outline-offset:2px}
            #board .b-slot.b-nodrop{opacity:.45}
            #board .b-who{display:flex;align-items:center;gap:8px;font-weight:600;font-size:14px;min-width:0}
            #board .b-who span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
            #board .b-vendor{flex:none;font-size:11px;font-weight:700;padding:2px 7px;border-radius:999px;color:#fff}
            #board .b-badges{display:flex;flex-wrap:wrap;gap:6px}
            #board .b-badge{font-size:11px;padding:1px 7px;border-radius:999px;background:var(--b-line);color:var(--b-muted)}
            #board .b-badge.b-warn{background:rgba(217,119,6,.15);color:var(--b-wait)}
            #board .b-badge.b-err{background:rgba(220,38,38,.12);color:var(--b-bad)}
            #board .b-fields{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:8px}
            #board .b-fallbacks{display:flex;flex-direction:column;gap:6px}
            #board .b-fallbacks .b-slot{padding:7px 9px}
            #board .b-fallbacks .b-who{font-weight:500;font-size:13px}
            #board .b-gates{flex-basis:100%;border:1px solid var(--b-accent);background:none;color:var(--b-accent);border-radius:999px;font:inherit;font-size:12px;padding:2px 10px;cursor:pointer}
            #board .b-gates:disabled{opacity:.5;cursor:default}
            #board .b-link{border:0;background:none;color:var(--b-accent);font:inherit;font-size:12px;cursor:pointer;padding:0}
            #board .b-link:disabled{opacity:.45;cursor:not-allowed;color:var(--b-muted)}
            #board .b-arrow{align-self:center;color:var(--b-muted);font-size:18px}
            #board .b-bar{position:sticky;bottom:10px;z-index:5;display:flex;flex-wrap:wrap;gap:12px;align-items:center;background:var(--b-card);border:1px solid var(--b-line);border-radius:var(--b-radius);padding:12px 16px;box-shadow:0 -8px 28px rgba(0,0,0,.55)}
            #board .b-btn{font:inherit;font-weight:600;border-radius:10px;padding:9px 18px;border:1px solid var(--b-line);background:var(--b-card);color:inherit;cursor:pointer}
            #board .b-btn.b-go{background:var(--b-accent);border-color:var(--b-accent);color:var(--b-accent-ink)}
            #board .b-btn:disabled{opacity:.5;cursor:not-allowed}
            #board .b-status{font-size:14px;color:var(--b-muted);flex:1 1 200px}
            #board .b-status.b-bad{color:var(--b-bad)}
            #board .b-result table{width:100%;border-collapse:collapse;font-size:13px}
            #board .b-result td,#board .b-result th{text-align:left;padding:6px 8px;border-bottom:1px solid var(--b-line)}
            #board .b-result code{display:block;white-space:pre-wrap;word-break:break-all;background:var(--b-bg);padding:10px;border-radius:8px;font-size:12px}
            #board .b-yes{color:var(--b-ok);font-weight:700}#board .b-no{color:var(--b-bad);font-weight:700}
            #board .b-side{display:flex;flex-direction:column;gap:12px}
            #board .b-job{display:flex;flex-wrap:wrap;align-items:center;gap:8px;padding:8px 0;border-bottom:1px solid var(--b-line);font-size:13px}
            #board .b-job b{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-weight:500}
            #board .b-pill{font-size:11px;font-weight:700;padding:2px 8px;border-radius:999px;color:#fff;background:var(--b-muted)}
            #board .b-pill.running{background:var(--b-run)}#board .b-pill.waiting{background:var(--b-wait)}
            #board .b-pill.done,#board .b-pill.landed,#board .b-pill.succeeded{background:var(--b-ok)}#board .b-pill.failed,#board .b-pill.cancelled{background:var(--b-bad)}
            #board :focus-visible{outline:2px solid var(--b-accent);outline-offset:2px}
            #board .b-sr{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0)}
            @media (max-width:1100px){#board{grid-template-columns:1fr}}
            @media (max-width:700px){#board .b-stage{max-width:none;flex-basis:100%}#board .b-arrow{display:none}#board .b-card{padding:14px}}
            """;

    static final String HTML = """
            <section id="board" aria-label="Run board">
            <div class="b-main">
            <div class="b-card b-goal"><h2>New run</h2>
            <label for="board-goal" class="b-sr">What should be done?</label>
            <textarea id="board-goal" placeholder="What should be done? e.g. Add a settings page with a dark mode switch"></textarea>
            <div class="b-row"><label class="b-project-field">Project<input id="board-project" spellcheck="false"></label></div>
            <details><summary>Options</summary><div class="b-row">
            <label>Scope<input id="board-scope" placeholder="src/**, docs/**" size="28"></label>
            <label>Risk<select id="board-risk"><option value="">auto</option><option>low</option><option>medium</option><option>high</option></select></label>
            <label><span>Work in place</span><input type="checkbox" id="board-in-place"></label>
            </div></details></div>
            <div><h2>Pipeline <span class="b-cap">changes apply to this run only</span> <button type="button" class="b-link" id="board-reset">Reset</button></h2>
            <div class="b-pipeline" id="board-pipeline" aria-live="polite"><p class="b-cap">Loading the pipeline…</p></div></div>
            <div class="b-card b-result" id="board-result" hidden><h2>Preview</h2><div id="board-result-body"></div></div>
            <div class="b-bar"><button type="button" class="b-btn" id="board-preview">Preview</button>
            <button type="button" class="b-btn b-go" id="board-start" disabled>Start run</button>
            <span class="b-status" id="board-status" role="status" aria-live="polite"></span></div>
            </div>
            <aside class="b-side"><div class="b-card"><h2>Active runs</h2><div id="board-jobs"><p class="b-cap">No runs yet.</p></div></div></aside>
            </section>
            """;

    static final String SCRIPT = """
            (()=>{const root=document.getElementById('board');if(!root)return;
            const $=id=>document.getElementById(id);
            const el=(tag,cls,text)=>{const n=document.createElement(tag);if(cls)n.className=cls;if(text!=null)n.textContent=text;return n};
            const key=(document.querySelector('meta[name=oseer-settings-token]')||{}).content||'';
            async function api(path,body){const r=await fetch(path,{method:'POST',headers:{'Content-Type':'application/json','X-Overseer-Token':key},body:JSON.stringify(body)});
            let d={};try{d=await r.json()}catch(e){}if(!r.ok){const e=new Error(d.message||d.error||('HTTP '+r.status));e.code=d.code||d.error;throw e}return d}
            const state={stages:[],chosen:{},preview:null,generation:0,jobs:null};
            const hue=s=>{let h=0;for(const c of String(s||''))h=(h*31+c.charCodeAt(0))%360;return h};
            function fresh(stage){return {order:(stage.slots||[]).map(s=>s.profile),model:{},effort:{},orderEdited:false}}
            function slotOf(stage,profile){for(const x of stage.slots||[])if(x.profile===profile)return x;return null}
            function primary(stage){const c=state.chosen[stage.stage];return c?slotOf(stage,c.order[0]):null}
            function modelFor(stage,slot){const c=state.chosen[stage.stage];return (c&&c.model[slot.profile])||slot.model||''}
            function effortFor(stage,slot){const c=state.chosen[stage.stage];return (c&&c.effort[slot.profile])||slot.effort||''}
            function effectLine(stage,chosen){const parts=[];for(const name of (chosen.order||[])){const slot=slotOf(stage,name);const model=(chosen.model&&chosen.model[name]!=null)?chosen.model[name]:(slot&&slot.model)||'';const effort=(chosen.effort&&chosen.effort[name]!=null)?chosen.effort[name]:(slot&&slot.effort)||'';parts.push(name+'='+model+'/'+effort)}return stage.stage+':'+parts.join(',')}
            function blocked(stage){const p=primary(stage);if(!p)return false;const m=modelFor(stage,p);return p.model_stale&&m===p.model}
            function changed(stage){const c=state.chosen[stage.stage];const base=fresh(stage);return c&&(c.order.join()!==base.order.join()||Object.keys(c.model).length>0||Object.keys(c.effort).length>0)}
            // Drag rules, in one place: a fallback may become its stage's primary, and reviewer
            // stages may trade primaries. Extend here (e.g. ordering fallbacks) when the run supports it.
            function canDrop(src,dst){if(!src||!dst||src.profile===dst.profile&&src.stage===dst.stage)return false;
            const a=state.stages.find(s=>s.stage===src.stage),b=state.stages.find(s=>s.stage===dst.stage);
            const srcSlot=a?slotOf(a,src.profile):null;if(srcSlot&&srcSlot.eligible===false)return false;
            if(src.stage===dst.stage)return dst.index===0&&src.index>0;
            return !!a&&!!b&&a.role==='reviewer'&&b.role==='reviewer'&&src.index===0&&dst.index===0}
            function drop(src,dst){if(!canDrop(src,dst))return;const a=state.chosen[src.stage],b=state.chosen[dst.stage];
            if(src.stage===dst.stage){const o=a.order;[o[0],o[src.index]]=[o[src.index],o[0]];a.orderEdited=true}
            else{const pa=a.order[0],pb=b.order[0];
            a.order=[pb,...a.order.slice(1).filter(p=>p!==pb)];b.order=[pa,...b.order.slice(1).filter(p=>p!==pa)];
            if(!a.order.includes(pa))a.order.push(pa);if(!b.order.includes(pb))b.order.push(pb);
            a.orderEdited=true;b.orderEdited=true;
            // A model or effort picked for a profile follows that profile to its new stage.
            for(const k of ['model','effort']){const va=a[k][pa],vb=b[k][pb];delete a[k][pa];delete b[k][pb];if(vb!==undefined)a[k][pb]=vb;if(va!==undefined)b[k][pa]=va}}
            invalidate();render()}
            let dragging=null;
            function slotView(stage,slot,index){const isPrimary=index===0;const box=el('div','b-slot'+(isPrimary?' b-primary':''));
            const ref={stage:stage.stage,profile:slot.profile,index};
            const reviewerCount=state.stages.filter(s=>s.kind==='role'&&s.role==='reviewer').length;
            const movable=isPrimary?(stage.role==='reviewer'&&reviewerCount>1&&slot.eligible!==false):(slot.eligible!==false);
            if(!slot.can_set_model&&isPrimary)ref.fixed=true;box.draggable=movable;
            box.addEventListener('dragstart',e=>{dragging=ref;e.dataTransfer.effectAllowed='move';e.dataTransfer.setData('text/plain',slot.profile);
            for(const n of root.querySelectorAll('.b-slot'))if(n!==box&&!canDrop(ref,n._ref))n.classList.add('b-nodrop')});
            box.addEventListener('dragend',()=>{dragging=null;for(const n of root.querySelectorAll('.b-slot'))n.classList.remove('b-nodrop','b-over')});
            box.addEventListener('dragover',e=>{if(canDrop(dragging,ref)){e.preventDefault();box.classList.add('b-over')}else e.dataTransfer.dropEffect='none'});
            box.addEventListener('dragleave',()=>box.classList.remove('b-over'));
            box.addEventListener('drop',e=>{e.preventDefault();box.classList.remove('b-over');drop(dragging,ref)});box._ref=ref;
            const who=el('div','b-who');const v=el('span','b-vendor',slot.vendor_label||slot.vendor_id||'?');v.style.background='hsl('+hue(slot.vendor_id)+' 55% 45%)';
            who.append(v,el('span',null,slot.profile));box.append(who);
            const badges=el('div','b-badges');if(slot.verified===false)badges.append(el('span','b-badge','unverified'));
            if(slot.eligible===false&&slot.rejected)badges.append(el('span','b-badge','not eligible: '+slot.rejected));
            if(slot.model_stale)badges.append(el('span','b-badge b-warn','saved model not listed'));
            if(slot.model_hint&&isPrimary)badges.append(el('span','b-badge',slot.model_hint));
            if(slot.catalog==='unavailable'&&isPrimary)badges.append(el('span','b-badge','model list unavailable'));
            if(slot.catalog==='cached'&&isPrimary)badges.append(el('span','b-badge','cached model list'));
            if(!slot.can_set_model&&isPrimary){const f=el('span','b-badge','model fixed');if(slot.model_note)f.title=slot.model_note;badges.append(f)}
            if(badges.childNodes.length)box.append(badges);
            if(isPrimary){const f=el('div','b-fields');const ml=el('label',null,'Model');const ms=el('select');ms.setAttribute('aria-label','Model for '+stage.label);
            const current=modelFor(stage,slot);const ids=new Set((slot.models||[]).map(m=>m.id));
            if(current&&!ids.has(current))ms.append(new Option(current+(slot.model_stale?' (not listed)':''),current));
            if(!current)ms.append(new Option('CLI default',''));
            for(const m of slot.models||[])ms.append(new Option(m.label&&m.label!==m.id?m.label+' · '+m.id:m.id,m.id));
            ms.value=current;ms.disabled=!slot.can_set_model;if(!slot.can_set_model&&slot.model_note)ms.title=slot.model_note;
            ms.addEventListener('change',()=>{const c=state.chosen[stage.stage];if(ms.value===(slot.model||''))delete c.model[slot.profile];else c.model[slot.profile]=ms.value;invalidate();render()});
            ml.append(ms);f.append(ml);
            if((slot.efforts||[]).length){const elab=el('label',null,'Effort');const es=el('select');es.setAttribute('aria-label','Effort for '+stage.label);
            const ce=effortFor(stage,slot);if(!slot.effort)es.append(new Option('default',''));for(const x of slot.efforts)es.append(new Option(x,x));es.value=ce;
            es.addEventListener('change',()=>{const c=state.chosen[stage.stage];if(es.value===(slot.effort||''))delete c.effort[slot.profile];else c.effort[slot.profile]=es.value;invalidate();render()});
            elab.append(es);f.append(elab)}box.append(f);
            if(!slot.can_set_model&&slot.model_note)box.append(el('div','b-cap',slot.model_note))}
            else{const make=el('button','b-link','Make primary');make.type='button';if(slot.eligible===false){make.disabled=true;make.title='Not eligible: '+(slot.rejected||'unavailable')}make.addEventListener('click',()=>drop(ref,{stage:stage.stage,profile:state.chosen[stage.stage].order[0],index:0}));box.append(make)}
            return box}
            function stageView(stage){if(stage.kind!=='role'){const c=el('div','b-stage b-check');c.append(el('h3',null,stage.label));
            c.append(el('div','b-cap',stage.kind==='gates'?'Checks run here':stage.kind==='browser'?'Browser scenarios':stage.kind));
            if((stage.when||[]).length)c.append(el('div','b-cap','only when '+stage.when.join(', ').replaceAll('_',' ')));return c}
            const card=el('div','b-stage'+(changed(stage)?' b-changed':'')+(blocked(stage)?' b-blocked':''));
            card.append(el('h3',null,stage.label));card.append(el('div','b-cap',(stage.role||'').replaceAll('_',' ')+(stage.strategy==='rotate'?' · rotates':'')+((stage.when||[]).length?' · only when '+stage.when.join(', ').replaceAll('_',' '):'')));
            const c=state.chosen[stage.stage];const order=c?c.order:[];
            if(!order.length){card.append(el('div','b-badge b-err','no profile can fill this stage'));return card}
            card.append(slotView(stage,slotOf(stage,order[0]),0));
            if(blocked(stage))card.append(el('div','b-badge b-warn','Pick a listed model before Preview'));
            if(order.length>1){const fb=el('div','b-fallbacks');fb.append(el('div','b-cap','Fallbacks (in order)'));
            order.slice(1).forEach((p,i)=>{const s=slotOf(stage,p);if(s)fb.append(slotView(stage,s,i+1))});card.append(fb)}
            return card}
            function render(){const box=$('board-pipeline');box.replaceChildren();state.stages.forEach((s,i)=>{if(i)box.append(el('span','b-arrow','›'));box.append(stageView(s))});
            if(!state.stages.length)box.append(el('p','b-cap','No workflow stages are configured. Open More › Roles and vendors.'))}
            function invalidate(){state.preview=null;state.generation++;$('board-start').disabled=true;$('board-result').hidden=true;status('')}
            function status(text,bad){const s=$('board-status');s.textContent=text;s.className='b-status'+(bad?' b-bad':'')}
            function params(){const p={goal:$('board-goal').value,project:$('board-project').value,use:{},model:{},effort:{}};
            if($('board-scope').value.trim())p.scope=$('board-scope').value.trim();if($('board-risk').value)p.risk=$('board-risk').value;if($('board-in-place').checked)p.in_place=true;
            // Only what the person changed. An empty use/model/effort leaves policy defaults, and prepare, untouched.
            for(const stage of state.stages){if(stage.kind!=='role')continue;const s=primary(stage);if(!s)continue;const base=fresh(stage);
            if(s.profile!==base.order[0])p.use[stage.stage]=s.profile;
            const picked=state.chosen[stage.stage]&&state.chosen[stage.stage].model[s.profile];
            if(picked&&s.can_set_model)p.model[stage.stage]=picked;
            const effort=state.chosen[stage.stage]&&state.chosen[stage.stage].effort[s.profile];
            if(effort)p.effort[stage.stage]=effort;
            // The edit was made on this slot. Pin that profile so it cannot land on another.
            if((picked&&s.can_set_model)||effort)p.use[stage.stage]=s.profile}return p}
            function showResult(d){const body=$('board-result-body');body.replaceChildren();$('board-result').hidden=false;
            if((d.command||[]).length)body.append(el('code',null,d.command.join(' ')));
            const want=params();const rows=d.cast||[];
            if(rows.length){const t=el('table');const h=el('tr');for(const x of ['Stage','Profile','Model','Effort',''])h.append(el('th',null,x));t.append(h);
            for(const r of rows){const tr=el('tr');const ok=!r.unresolved&&!r.refused&&!r.skipped&&(!want.use[r.stage]||want.use[r.stage]===r.profile)&&(!want.model[r.stage]||want.model[r.stage]===r.model)&&(!want.effort[r.stage]||want.effort[r.stage]===r.effort);
            for(const x of [r.stage,r.profile||'—',r.model||'CLI default',r.effort||'default'])tr.append(el('td',null,x));tr.append(r.skipped?el('td','b-cap','skipped'):el('td',ok?'b-yes':'b-no',ok?'✓':'✗'));t.append(tr)}body.append(t)}
            for(const m of d.model_drift||[]){let text;if(m.expected_model!=null)text=m.stage+': chose '+m.expected_model+', would run '+(m.actual_model||'the CLI default');else if(m.expected_profile!=null)text=m.stage+': chose profile '+m.expected_profile+', would run '+(m.actual_profile||'another profile');else if(m.expected_effort!=null)text=m.stage+': chose effort '+m.expected_effort+', would run '+(m.actual_effort||'none');else text=m.stage+': the dry run refused this stage';if(m.message)text+=' — '+m.message;body.append(el('p','b-no',text))}}
            $('board-preview').addEventListener('click',async()=>{invalidate();const g=state.generation;
            if(!$('board-goal').value.trim()){status('Describe what should be done first.',true);$('board-goal').focus();return}
            const stale=state.stages.filter(blocked);if(stale.length){status('Pick a listed model for: '+stale.map(s=>s.label).join(', '),true);return}
            $('board-preview').disabled=true;status('Previewing… nothing is paid for yet.');
            try{const d=await api('/api/launch/preview',{kind:'do',params:params()});if(g!==state.generation)return;showResult(d);
            const ready=!!d.preview_id&&d.dry_run_exit===0;state.preview=ready?d:null;$('board-start').disabled=!ready;
            status(ready?'Ready. Start runs exactly this cast.':'Preview refused: '+[d.dry_run_code,d.dry_run_message].filter(Boolean).join(' · '),!ready)}
            catch(e){if(g===state.generation)status(e.message,true)}finally{$('board-preview').disabled=false}});
            $('board-start').addEventListener('click',async()=>{const p=state.preview;if(!p)return;$('board-start').disabled=true;status('Starting…');
            try{const j=await api('/api/launch/start',{preview_id:p.preview_id,confirm:true});state.preview=null;status('Started.');if(window.overseerOpenRun&&j.run_id)window.overseerOpenRun(j.run_id,j.id)}
            catch(e){status(e.message,true);$('board-start').disabled=false}});
            $('board-reset').addEventListener('click',()=>{state.chosen={};for(const s of state.stages)if(s.kind==='role')state.chosen[s.stage]=fresh(s);invalidate();render()});
            for(const id of ['board-goal','board-project','board-scope','board-risk','board-in-place'])$(id).addEventListener('input',()=>{invalidate();if(id==='board-project'&&state.jobs)drawJobs(state.jobs)});
            async function load(){try{const r=await fetch('/api/pipeline',{cache:'no-store'});if(!r.ok)throw Error('HTTP '+r.status);const d=await r.json();
            // Snapshot the stages and choices this preview was built from. Reset replaces
            // choices without a saved lineup, and a later reload must still see that change.
            const previous=state.stages.slice();const choices={};
            for(const name of Object.keys(state.chosen)){const prior=state.chosen[name];choices[name]={order:(prior.order||[]).slice(),model:Object.assign({},prior.model||{}),effort:Object.assign({},prior.effort||{}),orderEdited:!!prior.orderEdited}}
            const hadChoice=Object.keys(choices).length>0;
            const prevParams=hadChoice?JSON.stringify(params()):null;
            state.stages=d.stages||[];const next={};let lineupMoved=false;
            for(const s of state.stages){if(s.kind!=='role')continue;const known=new Set((s.slots||[]).map(x=>x.profile));
            const prior=choices[s.stage];const previousStage=previous.find(p=>p.stage===s.stage);
            if(!prior){const created=fresh(s);if(hadChoice||(previousStage&&effectLine(previousStage,created)!==effectLine(s,created)))lineupMoved=true;next[s.stage]=created;continue}
            // Drop profiles the pipeline no longer offers, and append any new slot.
            // An order the person never moved follows the server, so a new default is not pinned.
            const order=(prior.order||[]).filter(p=>known.has(p));
            for(const slot of s.slots||[])if(!order.includes(slot.profile))order.push(slot.profile);
            const targetGone=!!prior.orderEdited&&!!(prior.order&&prior.order[0])&&!known.has(prior.order[0]);
            const kept=targetGone?(fresh(s).order||[]).slice():(prior.orderEdited?order:(fresh(s).order||[]).slice());
            const model={},effort={};for(const p of kept){const slot=slotOf(s,p);
            if(prior.model&&prior.model[p]!=null&&slot&&slot.can_set_model&&prior.model[p]!==(slot.model||''))model[p]=prior.model[p];
            if(prior.effort&&prior.effort[p]!=null&&slot&&prior.effort[p]!==(slot.effort||''))effort[p]=prior.effort[p]}
            const chosen=kept.length?{order:kept,model,effort,orderEdited:targetGone?false:!!prior.orderEdited}:fresh(s);
            if(previousStage&&effectLine(previousStage,prior)!==effectLine(s,chosen))lineupMoved=true;
            next[s.stage]=chosen}
            for(const name of Object.keys(state.chosen))if(!next[name])lineupMoved=true;
            state.chosen=next;
            if(hadChoice&&prevParams!==JSON.stringify(params()))lineupMoved=true;
            if(lineupMoved){state.preview=null;invalidate()}
            if(!$('board-project').value&&d.project)$('board-project').value=d.project;render();if(state.jobs)drawJobs(state.jobs)}
            catch(e){$('board-pipeline').replaceChildren(el('p','b-cap','The pipeline is unavailable: '+e.message))}}
            function pill(j){const s=String(j.state||'');if(j.waiting||s==='waiting'||s==='awaiting_decision')return {cls:'waiting',text:'needs you'};
            if(s==='running'||s==='starting')return {cls:'running',text:'running'};if(['done','landed','finished','completed','succeeded'].includes(s))return {cls:'done',text:s};
            if(s==='failed'||s==='cancelled')return {cls:'failed',text:s};return {cls:'',text:s||'unknown'}}
            function drawJobs(d){state.jobs=d;const box=$('board-jobs');box.replaceChildren();const jobs=(d&&d.jobs)||[];if(!jobs.length){box.append(el('p','b-cap','No runs yet.'));return}
            const cur=($('board-project').value||'').replace(/[\\\\/]+$/,'').toLowerCase();
            for(const j of jobs.slice(0,8)){const row=el('div','b-job');const st=pill(j);row.append(el('span','b-pill '+st.cls,st.text));
            const jp=(j.project||'').replace(/[\\\\/]+$/,'');const other=cur&&jp&&jp.toLowerCase()!==cur;
            row.append(el('b',null,j.label||j.id));if(other){const base=jp.split(/[\\\\/]/).pop();const pb=el('span','b-badge',base);pb.title=j.project;row.append(pb)}if(j.elapsed_ms!=null)row.append(el('span','b-cap',Math.round(j.elapsed_ms/60000)+' min'));
            const o=el('button','b-link','Open');o.type='button';o.addEventListener('click',()=>{if(window.overseerOpenRun&&j.run_id)window.overseerOpenRun(j.run_id,j.id)});row.append(o);
            if(j.advance_to_gates)row.append(gatesButton(j));box.append(row)}}
            function gatesButton(j){const b=el('button','b-gates','Keep code, run gates');b.type='button';
            b.title='The writer stopped only on tests that need the host desktop (screen capture), which the baseline passed. Keep its code and go straight to the machine gates and reviews, without running the writer again.';
            b.addEventListener('click',async()=>{if(!window.confirm('Keep the code the writer left and run the gates and reviews for '+j.run_id+'? Reviews can pay vendors.'))return;
            b.disabled=true;status('Sending advance-to-gates for '+j.run_id+'…');
            try{await api('/api/launch/answer',{project:j.project,run_id:j.run_id,decision:'advance-to-gates',note:'',confirm:true,expected_updated_at:j.advance_to_gates.updated_at,params:{}});status('Gates and reviews started for '+j.run_id+'.');fetchJobsOnce()}
            catch(e){status(e.message,true);b.disabled=false}});return b}
            async function fetchJobsOnce(pushed){try{drawJobs(pushed||await (await fetch('/api/launch/jobs',{cache:'no-store'})).json())}catch(e){}}
            function pollJobs(){const wait=window.oseerEvents?window.oseerEvents.wait('jobs',3000,30000):new Promise(r=>setTimeout(r,3000));wait.then(()=>fetchJobsOnce().then(pollJobs))}
            document.addEventListener('oseer:connections-changed',load);
            document.addEventListener('oseer:config-saved',load);
            load();fetchJobsOnce();pollJobs();window.oseerBoardReload=load})();
            """;
}
