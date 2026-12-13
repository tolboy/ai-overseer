package dev.oseer.dashboard;

/**
 * The dashboard's frame: a header, one tab per job (overview, runs, next run, roles,
 * analytics, connections), the overview panel and the run timeline.
 *
 * Plain HTML, CSS and script inlined into the one page the dashboard serves: nothing is
 * fetched from another origin, so it works offline and under the page's strict CSP. Without
 * script every panel stays visible, in order, as one long page. All data is written with
 * {@code textContent}; no response text is ever parsed as markup.
 */
final class DashboardShell {
    private DashboardShell() {}

    static final String CSS = """
            :root{--bg:#0f151b;--panel:#151e26;--line:#2a3945;--muted:#97a9b8;--ink:#e6eef5;--ok:#7fd8ae;--bad:#ff9d87;--warn:#f0cf8d;--idle:#7e8f9d;--accent:#9ee9c6}
            body{max-width:1440px;margin:0 auto;padding:0 28px 48px;background:var(--bg)}
            .banner-warning{background:#3d2f17;border:1px solid #a57b2c;border-radius:8px;padding:10px 14px;margin:10px 0}.banner-warning p{margin:4px 0 0}
            .topbar-side{display:flex;gap:14px;align-items:center;flex-wrap:wrap}.lang{font-size:12px;color:var(--muted);display:flex;gap:6px;align-items:center}.lang select{width:auto;padding:2px 6px}
            .topbar{position:sticky;top:0;z-index:5;background:var(--bg);border-bottom:1px solid var(--line);padding:18px 0 0;margin-bottom:8px}
            .brand{display:flex;align-items:baseline;gap:14px;flex-wrap:wrap}.brand h1{font-size:22px;margin:0;letter-spacing:.2px}
            .brand h1 span{color:var(--muted);font-weight:400}.brand #path{margin:0;font-size:12px}.brand #connection{margin-left:auto;font-size:12px}
            .tabs{display:flex;gap:4px;overflow-x:auto;margin-top:14px}.tabs button{background:none;border:0;border-bottom:2px solid transparent;border-radius:0;color:var(--muted);padding:9px 14px;font:inherit;white-space:nowrap;cursor:pointer}
            .tabs button[aria-selected=true]{color:var(--ink);border-bottom-color:var(--accent)}.tabs button:hover{color:var(--ink)}.tabs button:focus-visible{outline:2px solid var(--accent);outline-offset:-2px}
            .tabs .more{position:relative}.tabs .more summary{list-style:none;cursor:pointer;color:var(--muted);padding:9px 14px;border-bottom:2px solid transparent}.tabs .more summary::-webkit-details-marker{display:none}
            .tabs .more summary::after{content:" ▾"}.tabs .more.has-current summary{color:var(--ink);border-bottom-color:var(--accent)}
            .tabs .more-menu{position:absolute;z-index:20;top:100%;left:0;min-width:220px;display:flex;flex-direction:column;background:var(--panel,#fff);border:1px solid var(--line,#ddd);border-radius:10px;padding:6px;box-shadow:0 12px 32px rgba(0,0,0,.18)}
            .tabs .more-menu button{text-align:left;border-bottom:0;border-radius:6px}.tabs .more-menu button[aria-selected=true]{background:rgba(127,127,127,.12)}
            .tabs{overflow:visible}
            .tabs .count{display:inline-block;min-width:18px;margin-left:6px;padding:0 6px;border-radius:9px;background:#3b2a20;color:var(--warn);font-size:12px;text-align:center}
            .panel>h2:first-child,.panel>section:first-child>h2:first-of-type{margin-top:18px}
            .js .panel[hidden]{display:none}
            .kpis{display:grid;grid-template-columns:repeat(auto-fit,minmax(200px,1fr));gap:12px;margin:18px 0}
            .kpi{background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:14px 16px}.kpi b{display:block;font-size:24px;font-weight:600;margin:2px 0}.kpi small{color:var(--muted)}
            .kpi.attention{border-color:#6b4b2a}.kpi.attention b{color:var(--warn)}
            .cast{display:grid;grid-template-columns:repeat(auto-fit,minmax(250px,1fr));gap:12px}
            .cast article{background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:14px 16px;min-width:0;overflow-wrap:anywhere}
            .cast h3{margin:0 0 6px;font-size:13px;color:var(--muted);font-weight:500;text-transform:uppercase;letter-spacing:.6px}
            .cast article.skipped{opacity:.55}
            .cast .who{font-size:16px;font-weight:600}.cast .meta{color:var(--muted);font-size:13px}.cast .reserve{margin-top:8px;font-size:12px;color:var(--muted)}
            .chip{display:inline-block;border:1px solid var(--line);border-radius:999px;padding:1px 9px;font-size:12px;color:var(--muted);white-space:nowrap}
            .chip.passed,.chip.completed,.chip.verified{color:var(--ok);border-color:#2f5a4d}.chip.failed,.chip.unverified{color:var(--bad);border-color:#6a3a2f}
            .chip.running,.chip.pending{color:var(--warn);border-color:#6b5a2a}.chip.skipped,.chip.unknown,.chip.not_reached,.chip.earlier_candidate{color:var(--idle)}
            .recent{list-style:none;padding:0;margin:0;border:1px solid var(--line);border-radius:10px;overflow:hidden}
            .recent li{display:grid;grid-template-columns:minmax(0,2fr) minmax(0,1.4fr) minmax(160px,1fr) auto;gap:12px;align-items:center;padding:10px 14px;border-bottom:1px solid var(--line)}
            .recent li:last-child{border:0}.recent .id{font-weight:600;overflow-wrap:anywhere}.recent .sub{color:var(--muted);font-size:12px}
            .strip{display:flex;gap:3px;min-width:0}.strip i{flex:1;height:8px;border-radius:2px;background:var(--idle);min-width:6px}
            .strip i.passed{background:var(--ok)}.strip i.failed{background:var(--bad)}.strip i.running{background:var(--warn)}.strip i.skipped,.strip i.unknown{background:#3a4955}
            #run-detail{scroll-margin-top:120px;background:var(--panel);border:1px solid var(--line);border-radius:12px;padding:18px 20px;margin:18px 0}
            #run-detail header{display:flex;flex-wrap:wrap;gap:10px 18px;align-items:baseline}#run-detail header h3{margin:0;font-size:18px;overflow-wrap:anywhere}
            .facts{display:flex;flex-wrap:wrap;gap:8px 22px;margin:10px 0;color:var(--muted)}.facts b{color:var(--ink);font-weight:600}
            .stages{display:flex;flex-wrap:wrap;gap:6px;margin:12px 0}.note{border-left:3px solid var(--line);padding:4px 12px;color:var(--muted);margin:10px 0;white-space:pre-wrap}
            ol.tl{list-style:none;margin:14px 0 0;padding:0 0 0 22px;border-left:2px solid var(--line)}
            ol.tl>li{position:relative;padding:0 0 18px 10px}ol.tl>li::before{content:"";position:absolute;left:-31px;top:4px;width:14px;height:14px;border-radius:50%;background:var(--idle);border:3px solid var(--bg)}
            ol.tl>li.passed::before{background:var(--ok)}ol.tl>li.failed::before{background:var(--bad)}ol.tl>li.running::before{background:var(--warn)}
            .tl .head{display:flex;flex-wrap:wrap;gap:6px 12px;align-items:baseline}.tl .head strong{font-size:15px}.tl .nums{margin-left:auto;color:var(--muted);font-variant-numeric:tabular-nums}
            .tl .who{color:var(--muted);font-size:13px;overflow-wrap:anywhere}.tl .code{color:var(--bad);font-size:13px}
            .tl table{width:auto;margin:6px 0;font-size:13px}.tl td,.tl th{padding:4px 10px}.tl td:first-child{font-weight:400}
            .evidence{display:flex;flex-wrap:wrap;gap:8px;margin-top:6px;align-items:flex-start}.evidence a{font-size:13px}
            .evidence img{display:block;width:150px;height:auto;border:1px solid var(--line);border-radius:6px;background:#0b1015}
            .attr{font-size:12px;border-radius:4px;padding:1px 6px}.attr.regression{background:#4a2420;color:var(--bad)}.attr.pre_existing,.attr.flaky{background:#3b3420;color:var(--warn)}.attr.no_baseline,.attr.unknown{background:#26323c;color:var(--muted)}
            .linkish{background:none;border:0;color:var(--accent);padding:0;text-decoration:underline;cursor:pointer;font:inherit}
            .needs{margin:18px 0 8px}.decide-cards{display:grid;grid-template-columns:repeat(auto-fill,minmax(300px,1fr));gap:12px}
            .decide{background:var(--panel);border:1px solid #6b4b2a;border-left:4px solid var(--warn);border-radius:10px;padding:14px 16px;min-width:0;overflow-wrap:anywhere}
            .decide h3{margin:0 0 4px;font-size:16px}.decide p{margin:4px 0}.decide .opts{display:flex;flex-wrap:wrap;gap:6px;margin:10px 0}
            .decide .advice{background:#16324a;border-radius:8px;padding:8px 10px;color:#d6ecff}.decide .advice.unsure{background:#3a2f1a;color:#f3dfb8}
            .decide .chip.recommended{outline:2px solid #6fb7ff;font-weight:600}
            .decide .acts,#run-detail-actions{display:flex;flex-wrap:wrap;gap:14px;align-items:center}.decide form,#run-detail-actions form{margin:0}
            button.primary{background:var(--warn);color:#1b1408;border-color:var(--warn);font-weight:600}
            .run-chart{margin:8px 0 16px;background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:12px 16px}
            .run-chart figcaption{font-size:13px;margin-bottom:6px}.run-chart svg{display:block;width:100%;height:96px;overflow:visible}
            .run-chart rect.hit{fill:transparent;cursor:pointer}.run-chart rect.hit:hover+rect.bar,.run-chart rect.hit:focus+rect.bar{opacity:.75}
            .run-legend{display:flex;flex-wrap:wrap;gap:4px 16px;font-size:12px;color:var(--muted);margin-top:6px}.run-legend i{display:inline-block;width:10px;height:10px;border-radius:2px;margin-right:5px;vertical-align:-1px}
            .tabs .more-menu .group{font-size:11px;text-transform:uppercase;letter-spacing:.06em;color:var(--muted);padding:8px 14px 2px;border-top:1px solid var(--line);margin-top:4px}
            #run-detail-actions{margin:10px 0}
            #run-detail-findings{margin:12px 0}#run-detail-findings h4{margin:0 0 8px;font-size:15px}
            .finding-card{border:1px solid var(--line);border-left:4px solid var(--idle);border-radius:8px;padding:10px 14px;margin:0 0 8px;background:var(--panel)}
            .finding-card.sev-p0,.finding-card.sev-p1{border-left-color:var(--bad)}.finding-card.sev-p2{border-left-color:var(--warn)}
            .finding-card .head{display:flex;flex-wrap:wrap;gap:6px 10px;align-items:baseline;font-size:13px;color:var(--muted)}.finding-card .head b{color:var(--ink)}
            .finding-card p{margin:6px 0 0;white-space:pre-wrap;max-width:110ch}.finding-card details{margin-top:6px;font-size:13px;color:var(--muted)}
            #run-detail-plan{border:1px solid #2f5a4d;border-radius:10px;padding:14px 18px;margin:12px 0;background:#13221f}#run-detail-plan h4{margin:0 0 6px;font-size:15px}
            #run-detail-plan .goal{white-space:pre-wrap;margin:0 0 10px;max-width:110ch}
            ol.plan-steps{counter-reset:step;list-style:none;margin:8px 0;padding:0;display:grid;gap:8px}
            ol.plan-steps li{counter-increment:step;position:relative;padding:8px 12px 8px 40px;border:1px solid var(--line);border-radius:8px;background:var(--panel)}
            ol.plan-steps li::before{content:counter(step);position:absolute;left:10px;top:8px;width:20px;height:20px;border-radius:50%;background:#2f5a4d;color:var(--accent);font-size:12px;text-align:center;line-height:20px}
            ol.plan-steps .after{margin-left:8px}.plan-file{font-size:12px;color:var(--muted);overflow-wrap:anywhere;margin-top:8px}#run-detail-plan p.warn{color:#f0b35a}
            @media(max-width:760px){body{padding:0 14px 40px}.recent li{grid-template-columns:1fr}.tl .nums{margin-left:0}}
            @media(prefers-reduced-motion:no-preference){.tabs button{transition:color .15s,border-color .15s}}
            """;

    static final String HEADER = """
            <header class="topbar"><div class="brand"><h1>AI Overseer <span>{{t:shell.dashboard}}</span></h1><p id="path" class="muted"></p>
            <div class="topbar-side">
            <div id="connection" role="status">{{t:shell.connecting}}</div></div></div>
            <nav class="tabs" role="tablist" aria-label="{{t:shell.dashboard_sections}}">
            <button role="tab" id="tab-board" aria-controls="panel-board" aria-selected="true">Run</button>
            <button role="tab" id="tab-runs" aria-controls="panel-runs" aria-selected="false" tabindex="-1">{{t:dash.runs}}</button>
            <details class="more" id="tabs-more"><summary>More</summary><div class="more-menu">
            <button role="tab" id="tab-planreview" aria-controls="panel-planreview" aria-selected="false" tabindex="-1">{{t:planreview.tab}}</button>
            <button role="tab" id="tab-roles" aria-controls="panel-roles" aria-selected="false" tabindex="-1">{{t:shell.roles_and_vendors}}</button>
            <button role="tab" id="tab-connections" aria-controls="panel-connections" aria-selected="false" tabindex="-1">{{t:shell.connections}}</button>
            <button role="tab" id="tab-analytics" aria-controls="panel-analytics" aria-selected="false" tabindex="-1">{{t:shell.analytics}}</button>
            <div class="group" aria-hidden="true">Advanced</div>
            <button role="tab" id="tab-overview" aria-controls="panel-overview" aria-selected="false" tabindex="-1">{{t:shell.overview}}</button>
            <button role="tab" id="tab-launch" aria-controls="panel-launch" aria-selected="false" tabindex="-1">{{t:launch.tab}}</button>
            </div></details>
            </nav></header>
            <div id="credential-warning" class="banner-warning" role="alert" hidden><b>{{t:cred.title}}</b> <span id="credential-warning-list"></span><p>{{t:cred.fix}}</p></div>
            """;

    static final String OVERVIEW = """
            <div class="kpis" id="overview-kpis">
            <div class="kpi" id="kpi-decisions"><small>{{t:dash.awaiting_your_decision}}</small><b id="kpi-decisions-value">—</b><small id="kpi-decisions-note"></small></div>
            <div class="kpi"><small>{{t:shell.currently_running}}</small><b id="kpi-active-value">—</b><small id="kpi-active-note"></small></div>
            <div class="kpi"><small>{{t:shell.latest_run}}</small><b id="kpi-last-value">—</b><small id="kpi-last-note"></small></div>
            <div class="kpi"><small>{{t:shell.spending_across_listed_runs}}</small><b id="kpi-cost-value">—</b><small id="kpi-cost-note"></small></div>
            </div>
            <h2>{{t:shell.who_works_on_the_next}}</h2>
            <p class="muted">{{t:shell.overview_lineup_note}}</p>
            <div class="cast" id="overview-cast"></div>
            <h2>{{t:shell.recent_runs}}</h2>
            <ol class="recent" id="overview-recent"></ol><p id="overview-recent-empty" class="empty" hidden>{{t:shell.no_runs_yet_start_with}} <code>oseer run &lt;task&gt; --dry-run</code>.</p>
            """;

    static final String RUN_DETAIL = """
            <section id="run-detail" aria-labelledby="run-detail-title" hidden tabindex="-1">
            <header><h3 id="run-detail-title">{{t:shell.run}}</h3><span id="run-detail-state" class="chip"></span>
            <button type="button" class="linkish" id="run-detail-close">{{t:shell.close}}</button></header>
            <div class="facts" id="run-detail-facts"></div>
            <div class="stages" id="run-detail-stages" aria-label="{{t:shell.workflow_stages}}"></div>
            <div id="run-detail-baseline"></div>
            <div id="run-detail-plan" hidden></div>
            <div id="run-detail-findings" hidden></div>
            <div id="run-detail-actions" hidden></div>
            <p id="run-detail-next" class="note" hidden></p>
            <ol class="tl" id="run-detail-steps"></ol>
            <p id="run-detail-status" class="muted" role="status" aria-live="polite"></p>
            </section>
            """;

    static final String SCRIPT = CodeTextUi.JS + """
            (function(){const sw=document.getElementById('lang-switch');if(!sw)return;sw.value=document.documentElement.lang||'en';sw.addEventListener('change',()=>{document.cookie='oseer_lang='+encodeURIComponent(sw.value)+';path=/;max-age=31536000;samesite=strict';location.reload()})})();
            (()=>{'use strict';document.documentElement.classList.add('js');
            const el=id=>document.getElementById(id),pageToken=document.querySelector('meta[name=oseer-token]').content;
            const make=(tag,text,cls)=>{const n=document.createElement(tag);if(text!=null)n.textContent=text;if(cls)n.className=cls;return n};
            const panels=['board','runs','planreview','roles','connections','analytics','overview','launch'];
            const more=['planreview','roles','connections','analytics','overview','launch'];
            const legacy={'next-run':'board','tab-next':'board','personal-settings':'roles','analytics':'analytics','runs':'runs','model-settings':'roles','api-auth-settings':'connections'};
            function show(name,focus){if(!panels.includes(name))name='board';for(const p of panels){const on=p===name;el('panel-'+p).hidden=!on;const tab=el('tab-'+p);tab.setAttribute('aria-selected',on);tab.tabIndex=on?0:-1;if(on&&focus)tab.focus()}
            const menu=el('tabs-more');if(menu){menu.classList.toggle('has-current',more.includes(name));if(!focus)menu.open=false}
            if(name==='connections'){const d=el('api-auth-settings');if(d)d.open=true}
            document.dispatchEvent(new CustomEvent('oseer:panel-shown',{detail:name}))}
            function route(){let hash;try{hash=decodeURIComponent(location.hash.slice(1))}catch(e){show('board');return}if(hash.startsWith('run/')){show('runs');const [rid,jid]=hash.slice(4).split('@');openRun(rid,jid);return}
            if(legacy[hash]==='board'){show('board');return}if(hash.startsWith('tab-')){show(hash.slice(4));return}const target=hash&&document.getElementById(hash);
            if(legacy[hash]){show(legacy[hash]);if(target)target.scrollIntoView()}else if(target){const panel=target.closest('.panel');show(panel?panel.id.slice(6):'board');target.scrollIntoView()}else show('board')}
            for(const p of panels)el('tab-'+p).addEventListener('click',()=>{history.replaceState(null,'','#tab-'+p);show(p)});
            document.querySelector('.tabs').addEventListener('keydown',e=>{const i=panels.findIndex(p=>el('tab-'+p).getAttribute('aria-selected')==='true');
            let next=null;if(e.key==='ArrowRight')next=(i+1)%panels.length;else if(e.key==='ArrowLeft')next=(i-1+panels.length)%panels.length;else if(e.key==='Home')next=0;else if(e.key==='End')next=panels.length-1;
            if(next==null)return;e.preventDefault();history.replaceState(null,'','#tab-'+panels[next]);show(panels[next],true)});
            addEventListener('hashchange',route);
            const statusText={passed:'{{t:shell.passed}}',failed:'{{t:shell.failed}}',running:'{{t:shell.in_progress}}',skipped:'{{t:shell.skipped}}',unknown:'{{t:next.unknown}}',completed:'{{t:shell.completed}}',pending:'{{t:shell.still_open}}',not_reached:'{{t:shell.not_reached}}',earlier_candidate:'{{t:shell.earlier_candidate}}',finished:'{{t:shell.completed_2}}',stopped:'{{t:shell.stopped_without_results}}',no_summary:'{{t:shell.no_results}}',starting:'{{t:shell.starting}}',awaiting_decision:'{{t:shell.ready_for_decision}}',plan_ready:'Plan ready',controller_stopped:'{{t:dash.controller_stopped_agent_unchecked}}'};
            const roleText={implementer:'{{t:shell.implementer}}',reviewer:'{{t:shell.review}}',planner:'{{t:shell.planning}}',plan_reviewer:'{{t:shell.plan_review}}',visual_qa:'{{t:shell.visual_qa}}'};
            const money=v=>costText(v,0);
            function duration(ms){if(ms==null)return '—';if(ms<1000)return Math.round(ms)+' {{t:shell.ms}}';if(ms<10000)return (ms/1000).toFixed(1).replace('.','{{t:shell.decimal_separator}}')+' {{t:next.s}}';const s=Math.round(ms/1000);if(s<60)return s+' {{t:next.s}}';const m=Math.floor(s/60);if(m<60)return m+' {{t:shell.min}} '+(s%60)+' {{t:next.s}}';return Math.floor(m/60)+' {{t:shell.h}} '+(m%60)+' {{t:shell.min}}'}
            function stepStatus(s){return s.status??(s.ok===true?'passed':s.ok===false?'failed':'unknown')}
            function primaryOf(rows){const byStage=new Map();for(const r of rows){if(!byStage.has(r.stage))byStage.set(r.stage,[]);byStage.get(r.stage).push(r)}return byStage}
            function drawCast(){const box=el('overview-cast');box.replaceChildren();const plan=data.plan||[];
            if(!plan.length){box.append(make('p','{{t:shell.personal_policy_has_not_been}}','muted'));return}
            for(const [stage,rows] of primaryOf(plan)){const pos=rows[0].strategy==='rotate'&&rows[0].position>=0?rows[0].position%rows.length:0;const main=rows[pos]??rows[0];
            const card=make('article');const off=castSkip(rows);if(off)card.className='skipped';card.append(make('h3',stage+' · '+(roleText[main.role]??main.role)));card.append(make('div',main.profile,'who'));
            card.append(make('div',[main.vendor,main.model??(main.runner==='orca'?'{{t:shell.agent_model}}':'{{t:dash.default_model}}'),main.effort?('effort '+main.effort):null,main.runner].filter(Boolean).join(' · '),'meta'));
            const chips=make('div');chips.style.marginTop='8px';if(off){chips.append(make('span',off,'chip skipped'));card.append(chips);box.append(card);continue}chips.append(make('span',main.rejected?reason(main.rejected):main.verified?'{{t:shell.eligibility_confirmed}}':'{{t:shell.not_verified}}',!main.rejected&&main.verified?'chip verified':'chip unverified'));
            if(main.strategy==='rotate')chips.append(document.createTextNode(' '),make('span','{{t:shell.rotation}}','chip'));card.append(chips);
            const rest=rows.filter(r=>r!==main).map(r=>r.profile);if(rest.length)card.append(make('div','{{t:shell.next_in_line}} '+rest.join(', '),'reserve'));box.append(card)}}
            function drawKpis(){window.oseerProject=data.project||'';if(window.oseerReannounceJobs)window.oseerReannounceJobs();const pending=data.pending_decisions||[],runs=data.runs||[],active=(data.attempts||[]).filter(a=>a.view_state==='running');
            el('kpi-decisions-value').textContent=pending.length;el('kpi-decisions').classList.toggle('attention',pending.length>0);el('kpi-decisions-note').textContent=pending.length?'{{t:shell.list_and_buttons_further_down}}':'{{t:shell.no_open_questions}}';
            for(const badge of [el('tab-overview'),el('tab-runs')]){let count=badge.querySelector('.count');if(pending.length){if(!count){count=make('span',null,'count');badge.append(count)}count.textContent=pending.length}else if(count)count.remove()}
            const busy=activeKpi(active,runs);el('kpi-active-value').textContent=busy.value;el('kpi-active-note').textContent=busy.note;
            const last=runs[0];el('kpi-last-value').textContent=last?runLabel(last):'—';el('kpi-last-note').textContent=last?(last.task_id??last.run_id)+(last.reason?' · '+window.oseerCodeText(last.reason):''):'{{t:shell.no_runs_yet}}';
            const spend=costKpi(runs,active);el('kpi-cost-value').textContent=spend.value;el('kpi-cost-note').textContent=spend.note}
            /*kpi:start*/
            // L17: "$0.0000 · all calls priced" while a subscription call was still
            // running and had not reported anything. A call in flight is not yet priced, and $0
            // with nothing priced is "no call reported a price", not "all calls priced".
            function costKpi(runs,active){if(!runs.length)return {value:'—',note:''};let cost=0,unpriced=0,priced=0;
            for(const r of runs){const c=Number(r.total_cost_usd??0);cost+=c;unpriced+=Number(r.unpriced_calls??0);if(c>0)priced++}
            const inflight=(active||[]).length>0||runs.some(r=>r.state==='running'||r.state==='starting');
            const value=unpriced>0&&cost===0?costText(0,unpriced):inflight&&cost===0?'{{t:dash.cost_is_unknown}}':money(cost);
            const tail=unpriced?' · '+unpriced+' {{t:shell.unpriced_call_s_total_is}}':inflight?' · {{t:shell.calls_in_flight_cost_not_final}}':priced?' {{t:shell.all_calls_priced}}':' · {{t:shell.no_call_reported_a_price}}';
            return {value,note:runs.length+' {{t:shell.run_s}}'+tail}}
            // L7: during model checks and the baseline no vendor is dispatched,
            // so the card said "0 · No agents running" and the run "no results". A reserved run
            // whose process is alive is `starting`, and says so.
            function activeKpi(active,runs){active=active||[];if(active.length)return {value:active.length,note:active.map(a=>(a.stage??a.role)+' · '+(a.vendor??a.profile)).join(', ')};
            const starting=(runs||[]).filter(r=>r.state==='starting');
            return {value:0,note:starting.length?'{{t:shell.run_starting_no_agent_yet}} '+starting.map(r=>r.task_id??r.run_id).join(', '):'{{t:shell.no_agents_running}}'}}
            function runLabel(r){if(r.state==='plan_ready')return 'Plan ready';if(r.state==='running')return '{{t:shell.in_progress}}';if(r.state==='starting')return '{{t:shell.starting}}';if(r.state==='controller_stopped')return '{{t:dash.controller_stopped_agent_unchecked}}';if(r.state==='no_summary')return '{{t:shell.no_results}}';if(r.ok===true)return '{{t:shell.ready_for_decision}}';if(r.ok===false)return '{{t:shell.stopped}}';return '—'}
            // L8: a stage the newest run's task skips (visual QA not required) is
            // shown muted with why, not as a working card.
            function castSkip(rows){if(!rows.length||!rows.every(r=>r.skipped))return null;const r=rows[0];const why=String(r.skipped).replace('condition_not_met:','');
            return '{{t:shell.skipped_for_task}} '+(r.skipped_for??'—')+' · '+(why==='visual_qa_required'?'{{t:shell.visual_qa_not_required}}':why)}
            /*kpi:end*/
            function strip(steps){const s=make('div',null,'strip');s.setAttribute('aria-hidden','true');for(const step of steps||[]){const i=make('i',null,stepStatus(step));i.title=(step.stage??step.step)+' · '+(statusText[stepStatus(step)]??'');s.append(i)}return s}
            function drawRecent(){const list=el('overview-recent');list.replaceChildren();const runs=(data.runs||[]).slice(0,8);el('overview-recent-empty').hidden=runs.length>0;list.hidden=!runs.length;
            for(const r of runs){const li=make('li');const id=make('div');id.append(make('div',r.task_id??'—','id'),make('div',r.run_id,'sub'));
            const label=runLabel(r);const cls=r.state==='running'||r.state==='starting'?'chip running':r.ok===true?'chip passed':r.ok===false?'chip failed':'chip unknown';
            const verdict=make('div');verdict.append(make('span',label,cls),make('div',r.state==='running'?'{{t:shell.agent_running}}':r.state==='starting'?'{{t:shell.no_agent_dispatched_yet}}':window.oseerCodeText(r.reason??''),'sub'));
            const open=make('button','{{t:dash.timeline}}');open.type='button';open.addEventListener('click',()=>{if(r.job&&window.overseerOpenRun)window.overseerOpenRun(r.run_id,r.job);else location.hash='run/'+encodeURIComponent(r.run_id)});
            li.append(id,verdict,strip(r.steps),open);list.append(li)}}
            // The Runs tab: one card per run, newest first, and a bar per run for cost and outcome.
            function outcomeOf(r){if(r.state==='running'||r.state==='starting')return 'running';if(r.state==='plan_ready')return 'plan';if(r.state==='controller_stopped')return 'stopped';const pending=(data.pending_decisions||[]).some(p=>p.run_id===r.run_id);if(pending)return 'waiting';return r.ok===true?'passed':r.ok===false?'failed':'unknown'}
            const outcomeText={stopped:'{{t:dash.controller_stopped_agent_unchecked}}',plan:'Plan ready',running:'{{t:shell.in_progress}}',waiting:'{{t:dash.awaiting_your_decision}}',passed:'{{t:shell.ready_for_decision}}',failed:'{{t:shell.stopped}}',unknown:'—'};
            const outcomeColor={stopped:'var(--bad)',plan:'#7fb8d8',running:'var(--warn)',waiting:'#e0a040',passed:'var(--ok)',failed:'var(--bad)',unknown:'var(--idle)'};
            function runCost(r){const c=r.chain||{};return {usd:c.cost_usd??r.total_cost_usd,unpriced:c.unpriced_calls??r.unpriced_calls}}
            function drawRunCards(){const list=el('run-cards');if(!list)return;list.replaceChildren();
            // A run just started from the board has no record yet while its pre-run checks run;
            // show it as starting instead of "No runs yet" (PR #70 live review L6).
            const known=new Set((data.runs||[]).map(r=>r.run_id));const starting=Object.values(window.oseerStartingRuns||{}).filter(r=>!known.has(r.run_id)&&Date.now()-Date.parse(r.started_at)<600000);
            const runs=starting.concat(data.runs||[]).slice(0,30);el('run-cards-empty').hidden=runs.length>0;list.hidden=!runs.length;
            for(const r of runs){const li=make('li');const id=make('div');const open=make('button',r.task_id??r.run_id,'linkish id');open.type='button';open.addEventListener('click',()=>{if(r.job&&window.overseerOpenRun)window.overseerOpenRun(r.run_id,r.job);else location.hash='run/'+encodeURIComponent(r.run_id)});
            id.append(open,make('div',r.run_id+(r.started_at?' · '+new Date(r.started_at).toLocaleString():''),'sub'));
            const o=outcomeOf(r);const verdict=make('div');verdict.append(make('span',outcomeText[o],'chip '+(o==='waiting'?'pending':o==='plan'?'passed':o==='stopped'?'failed':o)),make('div',r.state==='running'?'{{t:shell.agent_running}}':r.state==='starting'?'{{t:shell.no_agent_dispatched_yet}}':window.oseerCodeText(r.reason??''),'sub'));
            const c=runCost(r);const nums=make('div',[costText(c.usd,c.unpriced),(r.chain?.role_runs??r.role_runs)!=null?(r.chain?.role_runs??r.role_runs)+' {{t:shell.role_calls}}':null,r.open_blocking_findings?r.open_blocking_findings+' {{t:dash.blockers}}':null].filter(Boolean).join(' · '),'sub');
            const mid=make('div');mid.append(strip(r.steps),nums);li.append(id,verdict,mid);
            const act=make('div');if(o==='waiting'&&window.overseerDecideForm){const f=overseerDecideForm(r.run_id);if(f)act.append(f)}li.append(act);list.append(li)}}
            const SVG='http://www.w3.org/2000/svg';const svg=(tag,attrs)=>{const n=document.createElementNS(SVG,tag);for(const k in attrs)n.setAttribute(k,attrs[k]);return n};
            function drawRunChart(){const fig=el('run-chart');if(!fig)return;const runs=(data.runs||[]).slice(0,30).reverse();fig.hidden=runs.length<2;if(fig.hidden)return;
            const plot=el('run-chart-plot');plot.replaceChildren();const W=600,H=96,gap=2,bw=Math.min(56,(W-gap*(runs.length-1))/runs.length);
            const costs=runs.map(r=>Number(runCost(r).usd||0));const max=Math.max(...costs,0.0001);const g=svg('svg',{viewBox:'0 0 '+W+' '+H,preserveAspectRatio:'none',role:'img','aria-label':'{{t:dash.cost}}'});
            g.append(svg('line',{x1:0,x2:W,y1:H-0.5,y2:H-0.5,stroke:'var(--line)','stroke-width':1}));
            runs.forEach((r,i)=>{const x=i*(bw+gap);const c=runCost(r);const v=Number(c.usd||0);const h=Math.max(4,(v/max)*(H-8));const o=outcomeOf(r);
            const tip=svg('title',{});tip.textContent=(r.task_id??r.run_id)+' · '+outcomeText[o]+' · '+costText(c.usd,c.unpriced);
            const hit=svg('rect',{class:'hit',x,y:0,width:bw,height:H,tabindex:0});hit.append(tip);hit.addEventListener('click',()=>{location.hash='run/'+encodeURIComponent(r.run_id)});
            hit.addEventListener('keydown',e=>{if(e.key==='Enter')location.hash='run/'+encodeURIComponent(r.run_id)});
            const bar=svg('rect',{class:'bar',x,y:H-h,width:bw,height:h,rx:Math.min(4,bw/2),fill:outcomeColor[o],'pointer-events':'none'});
            if(!v&&c.unpriced)bar.setAttribute('fill-opacity','.35');g.append(hit,bar)});plot.append(g);
            const total=costs.reduce((a,b)=>a+b,0),unpriced=runs.reduce((a,r)=>a+Number(runCost(r).unpriced||0),0),passed=runs.filter(r=>r.ok===true).length,done=runs.filter(r=>r.ok===true||r.ok===false).length;
            el('run-chart-caption').textContent=runs.length+' {{t:shell.run_s}} · '+costText(total,unpriced)+(done?' · '+passed+' of '+done+' finished runs passed review':'')+' · bar height is cost';
            const legend=el('run-chart-legend');legend.replaceChildren();for(const o of ['passed','plan','failed','stopped','waiting','running']){if(!runs.some(r=>outcomeOf(r)===o))continue;const s=make('span',outcomeText[o]);const i=make('i');i.style.background=outcomeColor[o];s.prepend(i);legend.append(s)}}
            let detailRun=null,detailJob=null,detailTimer=null,detailGeneration=0;
            function evidenceLink(dir,file){return '/evidence/'+encodeURIComponent(detailRun)+'/'+encodeURIComponent(dir)+'/'+file.path.split('/').map(encodeURIComponent).join('/')+'?t='+encodeURIComponent(pageToken)+(detailJob?'&job='+encodeURIComponent(detailJob):'')}
            const evidenceText={prompt:'{{t:shell.prompt}}',stdout:'{{t:shell.agent_output}}',stderr:'stderr',artifact:'{{t:shell.artifact}}',report:'{{t:shell.report}}',log:'{{t:shell.log}}',screenshot:'{{t:shell.screenshot}}'};
            function drawEvidence(parent,dir,files){if(!dir||!files||!files.length)return;const box=make('div',null,'evidence');let shots=0;
            for(const f of files){const a=make('a');a.href=evidenceLink(dir,f);a.target='_blank';a.rel='noopener';
            if(f.kind==='screenshot'&&shots<6){shots++;const img=make('img');img.loading='lazy';img.src=a.href;img.alt='{{t:shell.screenshot_2}} '+f.path.split('/').pop();a.append(img)}
            else a.textContent=(evidenceText[f.kind]??f.kind)+': '+f.path.split('/').pop();box.append(a)}parent.append(box)}
            function commandsTable(parent,commands){if(!commands||!commands.length)return;const t=make('table');const head=make('tr');for(const h of ['{{t:shell.command}}','{{t:shell.code}}','{{t:dash.time}}','{{t:shell.reason}}'])head.append(make('th',h));t.append(head);
            const attr={regression:'{{t:shell.regression_passed_before_the_task}}',pre_existing:'{{t:shell.failed_before_the_task}}',no_baseline:'{{t:shell.no_pre_task_record}}',flaky:'{{t:shell.unstable_check_still_blocks}}',unknown:'{{t:shell.check_attribution_unknown}}'};
            for(const c of commands){const tr=make('tr');tr.append(make('td',c.command??'—'),make('td',c.timed_out?'timeout':String(c.exit_code??'—')),make('td',duration(c.duration_ms)));
            const td=make('td');if(c.attribution)td.append(make('span',attr[c.attribution]??c.attribution,'attr '+c.attribution));else td.textContent=c.ok?'ok':'—';
            if(c.failed_tests?.length)td.append(make('div','{{t:shell.failed_test_ids}} '+c.failed_tests.join(', '),'muted'));
            if(c.new_failed_tests?.length)td.append(make('div','{{t:shell.new_failed_test_ids}} '+c.new_failed_tests.join(', '),'muted'));
            tr.append(td);t.append(tr)}parent.append(t)}
            function drawDetail(d){el('run-detail-title').textContent=(d.task_id??'—')+' · '+d.run_id;const state=el('run-detail-state');
            const causes=(d.stop_causes||[]).map(c=>[c.stage,c.profile,c.http_status?'HTTP '+c.http_status:null,c.code?window.oseerCodeText(c.code):null,c.detail].filter(Boolean).join(' · ')).join(' → ');
            const nFindings=(d.findings||[]).length;const reviewDone=d.mode==='review'&&(d.state==='finished'||d.state==='awaiting_decision')&&(d.ok===true||nFindings>0);
            const verdict=reviewDone?('Review done · '+(nFindings?nFindings+(nFindings===1?' finding':' findings'):'no findings')):(d.state==='finished'||d.state==='awaiting_decision')?(d.ok===true?'{{t:shell.ready_for_decision}}':'{{t:shell.stopped}}: '+(causes||(d.reason?window.oseerCodeText(d.reason):'—'))):statusText[d.state]??d.state;state.textContent=verdict;state.className='chip '+(d.state==='running'||d.state==='starting'?'running':d.ok===true?'passed':d.ok===false?'failed':'unknown');
            const facts=el('run-detail-facts');facts.replaceChildren();const fact=(k,v)=>{const s=make('span',k+' ');s.append(make('b',v));facts.append(s)};const t=d.totals||{};
            // A live run's steps have no duration until they end; show the wall clock since it started.
            const seen=Date.parse(d.observed_at),since=v=>{const x=Date.parse(v);return isNaN(x)||isNaN(seen)?null:Math.max(0,seen-x)};
            const wall=unsettled(d)&&d.started_at?since(d.started_at):null;
            fact('{{t:dash.time}}',wall!=null?duration(Math.max(wall,t.duration_ms||0))+' · {{t:shell.in_progress}}':(t.duration_ms?duration(t.duration_ms)+(t.duration_complete?'':' {{t:shell.incomplete}}'):'—'));fact('{{t:dash.cost}}',costText(t.cost_usd_known,t.unpriced_calls??t.unpriced_steps)+(t.may_be_billed?' · {{t:dash.may_be_billed}}':''));
            if(d.mode)fact('{{t:next.mode}}',d.mode);if(d.risk)fact('{{t:dash.risk}}',d.risk);if(d.role_runs!=null)fact('{{t:shell.role_calls}}',String(d.role_runs));if(d.open_blocking_findings!=null)fact('{{t:dash.blockers}}',String(d.open_blocking_findings));if(Array.isArray(d.unverified_findings)&&d.unverified_findings.length)fact('{{t:shell.unverified_findings}}',String(d.unverified_findings.length));
            const dr=d.decision_record;if(dr)fact('{{t:dash.decision}}',(dr.state==='superseded'?'{{t:dash.decision_superseded}}':(dr.state??'—'))+(dr.decision?' · '+dr.decision:'')+(dr.actor?' · '+dr.actor:''));
            const stages=el('run-detail-stages');stages.replaceChildren();for(const s of d.workflow||[]){const c=make('span',s.stage+(s.state?' · '+(statusText[s.state]??s.state):''),'chip '+(s.state??''));if(s.reason)c.title=s.reason;stages.append(c)}
            const base=el('run-detail-baseline');base.replaceChildren();const b=d.baseline||{};
            if(b.required){const p=make('p',null,'note');p.textContent='{{t:shell.pre_task_baseline}} '+(b.baseline_ok===true?'{{t:shell.passing}}':b.baseline_ok===false?'{{t:shell.failing_no_vendors_were_called}}':'{{t:shell.not_recorded}}')+(b.baseline_reused_from?' {{t:shell.reused_from}} '+b.baseline_reused_from+')':'')+(b.declared?' · '+b.declared.join(', '):'')+'{{t:shell.a_failing_check_that_passed}}';base.append(p)}
            else if(d.state==='finished'||d.state==='awaiting_decision'){base.append(make('p','{{t:shell.no_baseline_declared_defaults_baseline}}','note'))}
            drawPlan(d);drawFindings(d);
            lastDetail=d;drawDetailActions();
            const next=el('run-detail-next');next.hidden=!d.next_step;next.textContent=d.next_step?'{{t:shell.next_step}} '+d.next_step:'';
            const list=el('run-detail-steps');list.replaceChildren();
            for(const s of d.steps||[]){const st=stepStatus(s);const li=make('li',null,st);const head=make('div',null,'head');head.append(make('strong',s.stage??s.step??'—'),make('span',s.kind==='gate'?'{{t:shell.check}}':'{{t:shell.role}}','chip'),make('span',statusText[st]??st,'chip '+st));
            if(s.reused)head.append(make('span','{{t:shell.verdict_reused_from}} '+s.reused_from,'chip'));
            if(s.audit)head.append(make('span','{{t:shell.audit}}','chip'));
            if(s.subtask)head.append(make('span','{{t:shell.subtask}} '+s.subtask_index+'/'+s.subtasks_total+' · '+s.subtask,'chip'));
            const cost=s.cost_usd!=null||s.unpriced_calls?costText(s.cost_usd,s.unpriced_calls):'';head.append(make('span',[st==='running'&&s.duration_ms==null&&s.started_at?duration(since(s.started_at)):duration(s.duration_ms),cost,s.vendor_attempts>1?s.vendor_attempts+' {{t:shell.attempts}}':''].filter(Boolean).join(' · '),'nums'));li.append(head);
            const who=[s.role?roleText[s.role]??s.role:null,s.profile,s.vendor,s.model,s.effort?('effort '+s.effort):null,s.runner].filter(Boolean);if(who.length)li.append(make('div',who.join(' · '),'who'));
            if(s.tokens)li.append(make('div','{{t:shell.tokens}} '+(s.tokens.input??'—')+' in · '+(s.tokens.output??'—')+' out','who'));
            if(st==='failed'&&s.code&&s.code!=='ok')li.append(make('div','{{t:shell.code_2}} '+s.code+(s.http_status?' · HTTP '+s.http_status:''),'code'));for(const f of s.failed_attempts||[])li.append(make('div','{{t:timeline.attempt_failed}} '+[f.profile,f.vendor,f.http_status?'HTTP '+f.http_status:null,f.code,f.failure_phase,f.duration_ms!=null?duration(f.duration_ms):null,f.may_be_billed?'{{t:dash.may_be_billed}}':null].filter(Boolean).join(' · '),'code'));for(const f of s.failovers||[])li.append(make('div','{{t:timeline.switched}} '+(f.from_profile||'?')+' → '+(f.to_profile||'?')+(f.cause?' · '+f.cause:'')+(f.authorized_by?' · '+f.authorized_by:''),'muted'));if(s.blocking_findings)li.append(make('div','{{t:shell.blocking_findings}} '+s.blocking_findings,'code'));
            if(s.scope_violations)li.append(make('div','{{t:shell.scope_violations}} '+s.scope_violations,'code'));commandsTable(li,s.commands);drawEvidence(li,s.evidence_dir,s.evidence);list.append(li)}
            if(!(d.steps||[]).length)list.append(make('li','{{t:shell.no_steps_yet}}','unknown'));
            el('run-detail-status').textContent=(unsettled(d)?'{{t:shell.refreshes_every_2_seconds}} ':'')+'{{t:next.read}} '+new Date(d.observed_at).toLocaleTimeString()}
            // The decision button depends on /api/state, which may arrive after the run itself.
            let lastDetail=null;
            function drawDetailActions(){const d=lastDetail,acts=el('run-detail-actions');if(!d||d.run_id!==detailRun){acts.hidden=true;return}
            const waiting=typeof data==='object'&&data&&(data.pending_decisions||[]).some(p=>p.run_id===d.run_id);
            const shown=acts.firstChild&&acts.firstChild.dataset.run;if(shown===d.run_id&&(waiting||(unsettled(d)&&acts.firstChild.dataset.kind==='stop')))return;acts.replaceChildren();
            if(waiting&&window.overseerDecideForm){const f=overseerDecideForm(d.run_id);if(f){f.dataset.run=d.run_id;acts.append(f)}}
            // A run still working can be stopped from its own panel, with the same Stop as the board's list.
            const job=unsettled(d)&&(detailJob||(window.oseerJobForRun&&window.oseerJobForRun(d.run_id)));
            if(job&&window.oseerStopJob){const wrap=make('span');wrap.dataset.run=d.run_id;wrap.dataset.kind='stop';const b=make('button','{{t:shell.stop_run}}');b.type='button';wrap.append(b);
            b.addEventListener('click',()=>{b.hidden=true;const yes=make('button','{{t:shell.stop_it}}','primary');yes.type='button';const no=make('button','{{t:shell.keep_running}}');no.type='button';wrap.append(yes,' ',no);
            no.addEventListener('click',()=>{yes.remove();no.remove();b.hidden=false});
            yes.addEventListener('click',async()=>{if(detailRun!==d.run_id){wrap.remove();return}yes.disabled=true;no.disabled=true;try{detailJob=job;await window.oseerStopJob(job,d.run_id)}catch(e){wrap.append(make('span',e.message,'bad'));b.hidden=false;yes.remove();no.remove()}})});acts.append(wrap)}
            acts.hidden=!acts.childNodes.length}
            window.overseerShellRefreshRun=()=>{if(detailRun)setTimeout(loadRun,500)};
            const categoryText={contract_gap:'gap in the task checks',product_defect:'defect',security:'security',regression:'regression',scope:'scope',test_gap:'missing test'};
            function drawFindings(d){const box=el('run-detail-findings');box.replaceChildren();const rows=d.findings||[];box.hidden=!rows.length;if(!rows.length)return;
            box.append(make('h4','Findings · '+rows.length));
            if(rows.some(f=>f.category==='contract_gap'))box.append(make('p','A gap in the task checks: nothing the run executes tests this change. Add the command that does (for example a test script the writer added) to acceptance: in the task file named in Next step, or under checks: in .oseer/project.yaml, then answer Continue. Or accept the gap once you have checked the change yourself.','note'));
            for(const f of rows){const sev=String(f.severity||'').toLowerCase();const card=make('div',null,'finding-card sev-'+sev);const head=make('div',null,'head');
            head.append(make('b',f.severity||'—'),make('span',categoryText[f.category]??String(f.category||'').replaceAll('_',' ')),make('span',f.stage||''));if(f.file)head.append(make('code',f.file+(f.line?':'+f.line:'')));if(f.unverified)head.append(make('span','{{t:shell.unverified_findings}}','chip'));
            card.append(head,make('p',f.message||''));const more=['expected','actual','suggestion'].filter(k=>f[k]);
            if(more.length){const dd=make('details');dd.append(make('summary','Expected, actual, suggestion'));for(const k of more){const p=make('p');p.append(make('b',k+': '),document.createTextNode(f[k]));dd.append(p)}card.append(dd)}
            box.append(card)}}
            const settingsKey=(document.querySelector('meta[name=oseer-settings-token]')||{}).content||'';
            async function launch(path,body){const r=await fetch(path,{method:'POST',headers:{'Content-Type':'application/json','X-Overseer-Token':settingsKey},body:JSON.stringify(body)});
            let d={};try{d=await r.json()}catch(e){}if(!r.ok)throw Error(d.message||d.error||('HTTP '+r.status));return d}
            // A plan-only run's result: the reviewed contract, and one button that builds it where it was drafted.
            function drawPlan(d){const box=el('run-detail-plan');box.replaceChildren();const p=d.plan;box.hidden=!p;if(!p)return;
            box.append(make('h4','Plan · '+p.task_id),make('p',p.goal,'goal'));
            const ol=make('ol',null,'plan-steps');for(const st of p.subtasks||[]){const li=make('li');li.append(make('b',st.id));if((st.depends_on||[]).length)li.append(make('span','after '+st.depends_on.join(', '),'chip after'));li.append(make('div',st.goal));ol.append(li)}
            if(ol.childNodes.length)box.append(ol);
            if((p.non_goals||[]).length){const nd=make('details');nd.append(make('summary','Not in this plan ('+p.non_goals.length+')'));const ul=make('ul');for(const n of p.non_goals)ul.append(make('li',n));nd.append(ul);box.append(nd)}
            if(p.changed_since_review)box.append(make('p','The task file changed after this plan was reviewed (a later replan or an edit). Build uses the file as it is now, not the plan shown here.','warn'));
            const build=make('button',p.changed_since_review?'Build the changed plan':'Build this plan','primary');build.type='button';const note=make('span',null,'muted');
            const trustLabel=make('label',null,'muted');trustLabel.style.cssText='display:inline-flex;gap:6px;align-items:center';const trust=document.createElement('input');trust.type='checkbox';
            trustLabel.title='At your own risk: the coordinator answers the decisions of this build itself (accepts what the reviewers passed, sends must-fix findings back, retries, switches vendors). Accepting a gap in the agreed checks stays your decision. It never lands or pushes.';
            trustLabel.append(trust,document.createTextNode('Trust the coordinator'));
            build.addEventListener('click',async()=>{if(detailRun!==d.run_id)return;const forRun=detailRun,generation=detailGeneration;build.disabled=true;trust.disabled=true;note.textContent='{{t:shell.plan_checking_cast}}';
            const done=()=>{build.disabled=false;trust.disabled=false};
            try{const pv=await launch('/api/launch/preview',{kind:'run',params:{task:p.task_id,project:p.project,in_place:true}});
            // The answer belongs to the panel that asked: a slow preview must not draw into another plan.
            if(generation!==detailGeneration||forRun!==detailRun)return;
            if(!pv.preview_id||pv.dry_run_exit!==0)throw Error('{{t:shell.plan_dry_run_refused}} '+[pv.dry_run_code,pv.dry_run_message].filter(Boolean).join(' · '));
            // Asked on the page, not in a browser dialog. Trust is read once and the checkbox is held
            // while the question is open, so what is shown is what is sent (PR #71 review).
            const trusted=trust.checked;const confirmBox=make('div',null,'plan-confirm');confirmBox.id='run-detail-plan-confirm';
            if(p.changed_since_review)confirmBox.append(make('p','{{t:shell.plan_changed_since_review}}','warn'));
            confirmBox.append(make('p','{{t:shell.plan_build_with}} '+p.task_id));
            const ul=make('ul');for(const r of (pv.cast||[]).filter(r=>r.profile&&!r.skipped))ul.append(make('li',r.stage+': '+r.profile+(r.model?' ('+r.model+')':'')+(r.effort?' · '+r.effort:'')));confirmBox.append(ul);
            for(const w of pv.check_warnings||[])confirmBox.append(make('p',w.stage+': '+(w.fallback?'{{t:shell.fallback}} ':'')+w.profile+' — {{t:shell.last_check_failed}} '+window.oseerCodeText(w.code),'warn'));
            if(trusted)confirmBox.append(make('p','{{t:shell.plan_trust_on}}','warn'));
            const go=make('button','{{t:shell.plan_start_build}}','primary');go.type='button';const cancel=make('button','{{t:shell.cancel}}');cancel.type='button';
            const acts=make('div',null,'acts');acts.style.cssText='display:flex;gap:10px;margin-top:8px';acts.append(go,cancel);confirmBox.append(acts);
            const prior=el('run-detail-plan-confirm');if(prior)prior.remove();box.append(confirmBox);note.textContent='';
            cancel.addEventListener('click',()=>{confirmBox.remove();done()});
            go.addEventListener('click',async()=>{if(generation!==detailGeneration||forRun!==detailRun){confirmBox.remove();return}go.disabled=true;cancel.disabled=true;try{const j=await launch('/api/launch/start',{preview_id:pv.preview_id,confirm:true,trust_coordinator:trusted});
            confirmBox.remove();note.textContent='{{t:shell.started}}';if(j.run_id)window.overseerOpenRun(j.run_id,j.id)}
            // A refused start used up its preview: ask for a fresh one instead of offering the same button again.
            catch(e){confirmBox.remove();note.textContent='{{t:shell.could_not_start}} '+e.message+' {{t:shell.plan_preview_again}}'}finally{done()}});
            return}
            catch(e){note.textContent='{{t:shell.could_not_start}} '+e.message;done()}});
            const row=make('div',null,'acts');row.style.cssText='display:flex;gap:14px;align-items:center;margin-top:12px';row.append(build,trustLabel,note);box.append(row,make('div',p.file,'plan-file'))}
            const unsettled=d=>d.state==='running'||d.state==='starting'||d.state==='no_summary';
            async function loadRun(){const generation=detailGeneration,id=detailRun;if(!id)return;
            try{const r=await fetch('/api/runs/'+encodeURIComponent(id)+(detailJob?'?job='+encodeURIComponent(detailJob):''),{cache:'no-store'});if(generation!==detailGeneration)return;if(!r.ok){el('run-detail-status').textContent=r.status===404?'{{t:shell.run_not_found}}':'{{t:shell.run_data_unavailable}}';return}
            const d=await r.json();if(generation!==detailGeneration)return;drawDetail(d);if(unsettled(d))waitFor('changed',2000,10000).then(()=>{if(generation===detailGeneration)loadRun()})}
            catch(e){if(generation===detailGeneration){el('run-detail-status').textContent='{{t:shell.cannot_reach_the_dashboard}}';detailTimer=setTimeout(()=>whenVisible().then(loadRun),4000)}}}
            const whenVisible=()=>typeof oseerWhenVisible==='function'?oseerWhenVisible():Promise.resolve();
            const waitFor=(kind,pollMs,liveMs)=>typeof oseerEvents==='object'?oseerEvents.wait(kind,pollMs,liveMs):whenVisible().then(()=>new Promise(r=>setTimeout(r,pollMs)));
            function openRun(id,job){if(!id)return;clearTimeout(detailTimer);detailGeneration++;detailRun=id;detailJob=job||null;const box=el('run-detail');box.hidden=false;el('run-detail-steps').replaceChildren();
            // The previous run's controls go with it: a Build or Stop left on screen must not act on the next run.
            el('run-detail-actions').replaceChildren();el('run-detail-actions').hidden=true;lastDetail=null;const planBox=el('run-detail-plan');if(planBox){planBox.replaceChildren();planBox.hidden=true}
            // Nor do its title, state, facts and findings stay up while the next run loads.
            el('run-detail-title').textContent=id;el('run-detail-state').textContent='';el('run-detail-facts').replaceChildren();el('run-detail-findings').replaceChildren();el('run-detail-findings').hidden=true;el('run-detail-stages').replaceChildren();el('run-detail-next').textContent='';el('run-detail-status').textContent='{{t:shell.loading}}';loadRun();box.focus({preventScroll:true});box.scrollIntoView({block:'start'})}
            el('run-detail-close').addEventListener('click',()=>{clearTimeout(detailTimer);detailGeneration++;detailRun=null;el('run-detail').hidden=true;history.replaceState(null,'','#tab-runs')});
            window.overseerOpenRun=(id,job)=>{location.hash='run/'+encodeURIComponent(id)+(job?'@'+encodeURIComponent(job):'')};
            function drawCredentialWarning(){const box=document.getElementById('credential-warning');const rows=data.credential_warnings||[];box.hidden=!rows.length;document.getElementById('credential-warning-list').textContent=rows.map(r=>r.credential_ref+' ('+r.connection+' · '+r.state+' · '+(r.profiles||[]).join(', ')+')').join('; ')}
            window.overseerShellDraw=()=>{if(!data)return;drawCredentialWarning();drawKpis();drawCast();drawRecent();drawRunCards();drawRunChart();drawDetailActions()};
            route()})();
            """;
}
