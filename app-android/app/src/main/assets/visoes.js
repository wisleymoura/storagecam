'use strict';
{
/* ---------- dados: o cadastro das câmeras e as visões guardadas no celular que grava ---------- */
const DADOS=JSON.parse(document.getElementById('dados').textContent);
const CAMERAS=DADOS.cameras,POR=new Map(CAMERAS.map(c=>[c.id,c]));
const COL={p:24,l:48},MIN={p:4,l:6},ONDE='storagecam.visao';
const $=q=>document.querySelector(q),app=$('#app'),quadro=$('#quadro'),mesa=$('#mesa'),barra=$('#barra'),pe=$('#pe'),veu=$('#veu'),foco=$('#foco'),aviso=$('#aviso');
const el=(t,p={},...f)=>{const e=document.createElement(t);for(const[k,v]of Object.entries(p))k==='on'?Object.entries(v).forEach(([a,b])=>e.addEventListener(a,b)):k in e&&k!=='list'?e[k]=v:e.setAttribute(k,v);e.append(...f);return e};
const D={salva:'M12 4v11M7 11l5 5 5-5M5 20h14',mais:'M12 5v14M5 12h14',menos:'M5 12h14',x:'M6 6l12 12M18 6L6 18',monta:'M4 5h9v7H4zM16 5h4v7h-4zM4 15h4v4H4zM11 15h9v4h-9z',cam:'M4 7h11v10H4zM15 11l5-3v8l-5-3',volta:'M9 7L4 12l5 5M4 12h10a5 5 0 0 1 0 10h-2',lixo:'M5 7h14M10 7V4h4v3M7 7l1 13h8l1-13',cheia:'M4 9V5h4M20 9V5h-4M4 15v4h4M20 15v4h-4',copia:'M9 9h11v11H9zM5 15H4V4h11v1',ant:'M15 5l-7 7 7 7',prox:'M9 5l7 7-7 7',casa:'M4 11.500 12 5l8 6.500V19a1 1 0 0 1-1 1h-4v-5.500H9V20H5a1 1 0 0 1-1-1z',pontos:'M5 12h.010M12 12h.010M19 12h.010',foca:'M4 8V4h4M16 4h4v4M20 16v4h-4M8 20H4v-4M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6',som:'M4 9v6h4l5 4V5L8 9zM17 9a4 4 0 0 1 0 6',mudo:'M4 9v6h4l5 4V5L8 9zM17 10l4 4M21 10l-4 4',ajuste:'M4 8h8M18 8h2M4 16h2M12 16h8M15 5.500a2.500 2.500 0 1 0 0 5a2.500 2.500 0 1 0 0-5M9 13.500a2.500 2.500 0 1 0 0 5a2.500 2.500 0 1 0 0-5',play:'M8 5l11 7-11 7z',pausa:'M8 5v14M16 5v14',antmov:'M18 6l-8 6 8 6zM7 6v12',proxmov:'M6 6l8 6-8 6zM17 6v12',relogio:'M12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16M12 8v4.500l3 2',video:'M3 6h18v12H3zM10 9.500v5l4.500-2.500z'};
const ic=n=>{const s=document.createElementNS('http://www.w3.org/2000/svg','svg');s.setAttribute('viewBox','0 0 24 24');s.setAttribute('aria-hidden','true');const p=document.createElementNS(s.namespaceURI,'path');p.setAttribute('d',D[n]);if(n==='pontos')p.setAttribute('stroke-width','4');s.append(p);return s};
const plural=n=>n+(n===1?' câmera':' câmeras');

/* ---------- mosaico. Cada quadro tem largura (w) e altura (h) livres. A célula é 16:9, então w igual a h mostra o vídeo inteiro ---------- */
const cam=c=>POR.get(parseInt(c));
let ori='p',cw=16,ch=9;
const mede=()=>{ori=quadro.clientWidth>quadro.clientHeight?'l':'p';cw=quadro.clientWidth/COL[ori];ch=cw*9/16;mesa.style.setProperty('--px',cw*2+'px');mesa.style.setProperty('--py',ch*2+'px')};
const linhas=()=>Math.floor(quadro.clientHeight/ch+.02);
const bate=(a,b)=>a!==b&&a.x<b.x+b.w&&b.x<a.x+a.w&&a.y<b.y+b.h&&b.y<a.y+a.h;
const ordem=(a,b)=>a.y-b.y||a.x-b.x;
const sobe=L=>{const ok=[];for(const i of[...L].sort(ordem)){while(i.y>0){i.y--;if(ok.some(o=>bate(i,o))){i.y++;break}}ok.push(i)}return L};
const resolve=(base,c,x,y,w,h)=>{
  const L=base.map(i=>({...i})),a=L.find(i=>i.c===c),o0=base.find(i=>i.c===c),col=COL[ori];
  a.w=w;a.h=h;a.x=Math.max(0,Math.min(col-w,x));a.y=Math.max(0,y);
  if(w===o0.w&&h===o0.h){const cx=a.x+w/2,cy=a.y+h/2,t=L.find(i=>i!==a&&i.w===w&&i.h===h&&cx>i.x&&cx<i.x+w&&cy>i.y&&cy<i.y+h);
    if(t){[a.x,a.y]=[t.x,t.y];[t.x,t.y]=[o0.x,o0.y]}}
  const ok=[a];
  for(const i of L.filter(i=>i!==a).sort(ordem)){while(ok.some(o=>bate(i,o)))i.y++;ok.push(i)}
  return sobe(L);
};
const fileira=(cs,w)=>{const col=COL[ori],n=Math.max(1,Math.floor(col/w));return cs.map((c,k)=>{const r=Math.floor(k/n),na=Math.min(n,cs.length-r*n),sobra=ori==='l'?Math.floor((col-Math.min(n,cs.length)*w)/2):0;return{c,w,h:w,x:sobra+(k%n)*w,y:r*w}})};
const cabe=cs=>{const col=COL[ori],vis=linhas(),n=cs.length,op=ori==='p'?[24,12,8,6,4]:Array.from({length:43},(_,k)=>48-k);
  for(const w of op)if(Math.ceil(n/Math.floor(col/w))*w<=vis)return fileira(cs,w);return fileira(cs,op.at(-1))};
const destaque=cs=>{const col=COL[ori],r=cs.slice(1);if(!r.length)return cabe(cs);
  if(ori==='l'){const w=Math.min(32,linhas()),lado=col-w,m=[lado,Math.floor(lado/2),Math.floor(lado/3)].find(m=>m>=6&&Math.ceil(r.length/Math.floor(lado/m))*m<=linhas())??Math.max(6,Math.floor(lado/3)),n=Math.floor(lado/m);return[{c:cs[0],x:0,y:0,w,h:w},...r.map((c,k)=>({c,w:m,h:m,x:w+(k%n)*m,y:Math.floor(k/n)*m}))]}
  const m=[12,8,6,4].find(m=>Math.ceil(r.length/(col/m))*m+col<=linhas())??4;return[{c:cs[0],x:0,y:0,w:col,h:col},...fileira(r,m).map(i=>({...i,y:i.y+col}))]};
const enche=cs=>{const col=COL[ori],vis=Math.max(MIN[ori],linhas()),n=cs.length;let k=1,nota=1e9;
  for(let q=1;q<=Math.min(n,Math.floor(col/MIN[ori]));q++){const l=Math.ceil(n/q),d=Math.abs(Math.log((col/q)/(vis/l)))+(vis/l<MIN[ori]?9:0)+(n%q?.12:0);if(d<nota){nota=d;k=q}}
  const l=Math.ceil(n/k),alto=Math.max(vis,l*MIN[ori]);return cs.map((c,i)=>{const f=Math.floor(i/k),m=f===l-1?n-f*k:k,p=i%k,x=Math.round(p*col/m),y=Math.round(f*alto/l);return{c,x,y,w:Math.round((p+1)*col/m)-x,h:Math.round((f+1)*alto/l)-y}})};
const MODELOS=[['Vídeos inteiros',cabe],['Preencher a tela',enche],['Uma em destaque',destaque],['1 por linha',cs=>fileira(cs,COL[ori])],['2 por linha',cs=>fileira(cs,COL[ori]/2)],['3 por linha',cs=>fileira(cs,COL[ori]/3)]];

/* ---------- estado ---------- */
const novoId=()=>Date.now().toString(36)+Math.random().toString(36).slice(2,6);
const todas=()=>CAMERAS.map(c=>''+c.id);
/* "auto": enquanto ninguém mexe nela, a visão Todas acompanha o cadastro */
const S={ativa:(()=>{try{return localStorage.getItem(ONDE)}catch{}})(),v:Array.isArray(DADOS.visoes?.v)?DADOS.visoes.v:[]};
let enviado=JSON.stringify(S.v),fila;
const manda=()=>{clearTimeout(fila);const v=JSON.stringify(S.v);if(v===enviado)return;const antes=enviado;enviado=v;
  fetch('/visoes',{method:'POST',keepalive:v.length<50000,body:new URLSearchParams({csrf:DADOS.csrf,dados:'{"v":'+v+'}'})}).then(r=>{if(r.status===401)location.href='/entrar';else if(!r.ok)throw 0}).catch(()=>{enviado=antes;avisa('Não consegui salvar. Confira o Wi-Fi e toque em Salvar de novo')})};
const salva=()=>{try{localStorage.setItem(ONDE,S.ativa)}catch{}clearTimeout(fila);fila=setTimeout(manda,300)};
const visao=()=>S.v.find(v=>v.id===S.ativa)??S.v[0];
const lay=(v=visao())=>v.L[ori]??=cabe(v.cams);
let editando=false,enq=false,sel=null,antes=null,hist=[];
const marca=()=>{hist.push(JSON.stringify(visao()));if(hist.length>40)hist.shift()};
const troca=o=>{S.v[S.v.findIndex(v=>v.id===S.ativa)]=o};

/* ---------- vídeo. Todas as câmeras da visão chegam por uma conexão só. Cada câmera tem um <video>;
   quadros repetidos, a tira e a tela cheia são cópias desenhadas a partir dele ---------- */
const MS=window.ManagedMediaSource||window.MediaSource;
const videos=new Map(),fotos=new Map();
const player=id=>{let p=videos.get(id);if(p)return p;
  const v=el('video',{muted:true,autoplay:true,playsInline:true,poster:'/foto/'+id});v.disableRemotePlayback=true;v.setAttribute('aria-hidden','true');v.tabIndex=-1;
  p={id,v,ms:null,sb:null,fila:[],serie:0,n:0,dur:2,fim:0,estado:'',som:false};videos.set(id,p);return p};
const solte=p=>{videos.delete(p.id);p.sb=null;p.fila=[];if(p.v.src)URL.revokeObjectURL(p.v.src);p.v.removeAttribute('src');p.v.load()};
const estado=(p,e)=>{if(p.estado===e)return;p.estado=e;for(const[c,x]of pecas)if(parseInt(c)===p.id){x.classList.toggle('parada',e!=='ok');const s=x.querySelector('span');if(s)s.textContent=rotulo(cam(c))}const f=$('#focoEstado');if(f&&+f.dataset.c===p.id)f.textContent=situacao(p.id)};
const situacao=id=>{const e=videos.get(id)?.estado;return e==='ok'?(gravando?'Gravação':'Ao vivo'):e?e:'Conectando'};
const rotulo=k=>{const e=videos.get(k.id)?.estado;return e&&e!=='ok'?k.nome+', '+e.toLowerCase():k.nome};
const comeca=(p,codecs)=>{
  const tipo='video/mp4; codecs="'+codecs+'"';p.sb=null;p.fila=[];p.fim=0;p.som=codecs.includes('mp4a');
  if(!MS||!MS.isTypeSupported(tipo)){estado(p,'Este navegador não mostra esta câmera');return}
  const ms=p.ms=new MS(),velho=p.v.src;p.v.src=URL.createObjectURL(ms);if(velho)URL.revokeObjectURL(velho);
  ms.addEventListener('sourceopen',()=>{if(p.ms!==ms)return;p.sb=ms.addSourceBuffer(tipo);p.sb.addEventListener('updateend',()=>anda(p));anda(p)},{once:true})};
const anda=p=>{const sb=p.sb,v=p.v;if(!sb||sb.updating||p.ms.readyState!=='open')return;
  try{const b=sb.buffered;
    if(b.length){const ini=b.start(b.length-1),fim=b.end(b.length-1);
      if(fim>p.fim+.05){if(p.fim)p.dur=Math.min(6,fim-p.fim);p.fim=fim}
      /* fica perto do ao vivo sem deixar o vídeo engasgar entre um pedaço e outro */
      if(v.currentTime<ini||fim-v.currentTime>p.dur*2.5+1.5)v.currentTime=Math.max(ini,fim-p.dur-.4);
      if(v.paused&&v.isConnected)v.play().catch(()=>{});
      if(!p.fila.length&&v.currentTime-b.start(0)>20){sb.remove(0,v.currentTime-8);return}}
    if(p.fila.length)sb.appendBuffer(p.fila.shift())}
  catch{p.serie=0;p.sb=null;reabre()}};
const LE=new TextDecoder();
const chegou=(tipo,id,n,d)=>{const p=videos.get(id);if(!p||gravando)return;
  if(tipo===0){p.serie=n;p.n=-1;comeca(p,LE.decode(d))}
  else if(tipo===3){p.serie=0;estado(p,LE.decode(d))}
  else if(p.serie){if(tipo===2){p.n=n;estado(p,'ok')}p.fila.push(d);if(p.fila.length>12)p.fila.splice(1,p.fila.length-6);anda(p)}};
let corrente=null,ouvindo='',religa;
const reabre=()=>{ouvindo='';clearTimeout(religa);religa=setTimeout(assiste,500)};
const assiste=async()=>{
  const ids=document.hidden||gravando?[]:[...new Set([...pecas].filter(([c,e])=>e.perto!==false).map(([c])=>parseInt(c)))].sort((a,b)=>a-b),k=ids.join();
  if(gravando){for(const p of[...videos.values()])if(!naTela().includes(p.id))solte(p);return}
  if(k===ouvindo&&corrente)return;ouvindo=k;corrente?.abort();corrente=null;
  const usa=new Set([...pecas.keys()].map(c=>parseInt(c)));for(const p of[...videos.values()])if(!usa.has(p.id))solte(p);
  if(!ids.length)return;
  const a=corrente=new AbortController();
  try{
    const r=await fetch('/fluxo?c='+ids.map(i=>{const p=player(i);return[i,p.serie,p.n].join('.')}).join(),{signal:a.signal,cache:'no-store'});
    if(r.status===401){location.href='/entrar';return}
    if(!r.ok||!r.body)throw 0;
    const l=r.body.getReader();let b=new Uint8Array(0),partes=[],falta=13,tem=0;
    for(;;){const{done,value}=await l.read();if(done)throw 0;partes.push(value);tem+=value.length;if(tem<falta)continue;
      const j=new Uint8Array(tem);let o=0;for(const x of partes){j.set(x,o);o+=x.length}b=j;o=0;
      for(;;){if(b.length-o<13){falta=13;break}const d=new DataView(b.buffer,o,13),t=d.getUint32(9);if(b.length-o<13+t){falta=13+t;break}
        chegou(d.getUint8(0),d.getUint32(1),d.getInt32(5),b.slice(o+13,o+13+t));o+=13+t}
      const resto=b.slice(o);partes=resto.length?[resto]:[];tem=resto.length}
  }catch{if(corrente!==a)return;corrente=null;for(const p of videos.values())if(p.estado==='ok')estado(p,'Sem contato com o celular');clearTimeout(religa);religa=setTimeout(()=>{ouvindo='';assiste()},2000)}};
let prazo;const quando=()=>{clearTimeout(prazo);prazo=setTimeout(assiste,150)};
document.addEventListener('visibilitychange',()=>{if(document.hidden)manda();quando()});
addEventListener('pagehide',manda);
/* câmera fora da parte visível da tela não gasta rede nem bateria */
const olho=new IntersectionObserver(l=>{for(const x of l)x.target.perto=x.isIntersecting;quando()},{root:quadro,rootMargin:'40% 0px'});
const foto=id=>{let f=fotos.get(id);if(!f){f=new Image();f.src='/foto/'+id;f.onload=()=>{for(const c of telas)if(c.cam.id===id)desenha(c)};fotos.set(id,f)}return f};
const desenha=cv=>{const g=cv.getContext('2d'),W=cv.width,H=cv.height,u=W/160,p=videos.get(cv.cam.id);
  if(!cv.quieta&&p?.v.readyState>=2){g.drawImage(p.v,0,0,W,H);return}
  const f=foto(cv.cam.id);if(f.complete&&f.naturalWidth){g.drawImage(f,0,0,W,H);return}
  g.fillStyle='#0A2A34';g.fillRect(0,0,W,H);g.strokeStyle='#5F8A92';g.lineWidth=3*u;g.lineJoin=g.lineCap='round';g.strokeRect(60*u,36*u,28*u,20*u);g.beginPath();g.moveTo(88*u,43*u);g.lineTo(100*u,38*u);g.lineTo(100*u,54*u);g.lineTo(88*u,49*u);g.stroke()};
const telas=new Set();let ult=0,rodando=false;
const tela=(cam,w=320)=>{const c=el('canvas',{width:w,height:w*9/16});c.setAttribute('aria-hidden','true');c.cam=cam;telas.add(c);desenha(c);acorda();return c};
/* as cópias são redesenhadas 15 vezes por segundo, e só enquanto existir alguma na tela */
const roda=ms=>{let viva=false;if(ms-ult>=64&&!document.hidden){ult=ms;for(const c of telas){if(!c.isConnected){if(c.visto)telas.delete(c);else viva=c.visto=true;continue}c.visto=true;if(!c.quieta){viva=true;desenha(c)}}}else viva=true;
  if(viva)requestAnimationFrame(roda);else rodando=false};
const acorda=()=>{if(!rodando){rodando=true;requestAnimationFrame(roda)}};
/* o <video> de cada câmera ocupa o primeiro quadro dela */
const liga=()=>{for(const[c,e]of pecas){const p=player(parseInt(c));if(p.v.isConnected)continue;const cv=e.querySelector('.video canvas');if(!cv)continue;p.v.style.cssText=cv.style.cssText;telas.delete(cv);cv.replaceWith(p.v);if(p.ms&&!gravando)p.v.play().catch(()=>{})}acorda();quando()};

/* ---------- desenho da tela ---------- */
const pecas=new Map();const vaga=el('div',{className:'vaga'});let g=null;
const corte=c=>visao().R[c]??={z:1,x:.5,y:.5};
const imagem=(c,W,H)=>{const q=corte(c),w=Math.max(W,H*16/9)*q.z,h=w*9/16,l=Math.min(0,Math.max(W-w,W/2-q.x*w)),t=Math.min(0,Math.max(H-h,H/2-q.y*h));return{w,h,l,t}};
/* encaixa a imagem no quadro sem deformar: cobre o espaço e respeita o zoom e o ponto escolhidos */
const encaixa=(e,W,H)=>{const m=imagem(e.dataset.c,W-4,H-2.25);for(const c of e.querySelectorAll('canvas,video')){c.style.width=m.w+'px';c.style.height=m.h+'px';c.style.transform=`translate(${m.l}px,${m.t}px)`;if(c.tagName==='VIDEO')continue;const q=Math.min(1280,Math.max(160,Math.ceil(m.w*Math.min(2,devicePixelRatio)/160)*160));if(c.width!==q){c.width=q;c.height=q*9/16;desenha(c)}}};
const poe=(e,i)=>{e.style.width=i.w*cw+'px';e.style.height=i.h*ch+'px';e.style.transform=`translate(${i.x*cw}px,${i.y*ch}px)`;if(e.dataset.c)encaixa(e,i.w*cw,i.h*ch)};
const mostra=(L=lay())=>{
  const vis=new Set(L.map(i=>i.c));
  for(const[c,e]of pecas)if(!vis.has(c)){olho.unobserve(e);e.remove();pecas.delete(c)}
  let alt=0;
  for(const i of L){
    let e=pecas.get(i.c);
    if(!e){const k=cam(i.c);e=el('div',{className:'cam',tabIndex:0});e.setAttribute('role','button');e.dataset.c=i.c;e.classList.toggle('parada',!['ok','',undefined].includes(videos.get(k.id)?.estado));
      const v=el('div',{className:'video'},tela(k,160),el('span',{textContent:rotulo(k)}));e.append(v);
      for(const h of['-1,-1','1,-1','-1,1','1,1']){const a=el('div',{className:'al'});a.dataset.h=h;e.append(a)}
      e.style.transition='none';mesa.append(e);pecas.set(i.c,e);olho.observe(e);poe(e,i);e.offsetWidth;e.style.transition=''}
    e.setAttribute('aria-label',cam(i.c).nome+(editando?', use as setas para mover, Shift e setas para o tamanho':', abrir em tela cheia'));
    e.classList.toggle('sel',editando&&sel===i.c);
    if(g?.c!==i.c||!g.vivo)poe(e,i);
    alt=Math.max(alt,(i.y+i.h)*ch);
  }
  liga();
  mesa.style.height=alt+(editando?48:0)+'px';
  mesa.querySelector('.vazio')?.remove();
  if(!L.length)mesa.append(el('div',{className:'vazio'},el('p',{textContent:'Nenhuma câmera nesta visão'}),el('button',{className:'txt ok',textContent:'Escolher câmeras',on:{click:()=>{if(!editando)edita();escolhe()}}})));
};
const barras=()=>{
  app.classList.toggle('edita',editando);
  if(gravando?.cena){painelCena();return}
  if(!editando){
    cantos();
    const ab=el('div',{className:'abas'});ab.setAttribute('role','tablist');
    for(const v of S.v){const b=el('button',{textContent:v.nome,on:{click:()=>abre(v.id)}});b.setAttribute('role','tab');b.setAttribute('aria-selected',v.id===S.ativa);ab.append(b)}
    const m=el('button',{className:'ico',hidden:!!gravando,title:'Nova visão',on:{click:cria}},ic('mais'));m.setAttribute('aria-label','Criar nova visão');
    barra.replaceChildren(ab,...(gravando?[el('strong',{id:'agora'}),el('button',{className:'txt vivo',textContent:'Salvar cena',on:{click:entraCena}})]:[m]));
    const at=ab.querySelector('[aria-selected=true]');if(at)ab.scrollLeft=at.offsetLeft-ab.offsetLeft-60;
    if(gravando){painel();return}
    const vai=(n,r,h)=>{const a=el('a',{className:'ico',href:h},ic(n));a.setAttribute('aria-label',r);return a};
    pe.replaceChildren(vai('casa','Início','/'),el('button',{className:'largo',on:{click:()=>edita()}},ic('monta'),'Montar'),el('button',{className:'largo',on:{click:entraGrav}},ic('relogio'),'Gravações'),vai('ajuste','Configurações','/config'));
    return;
  }
  const n=el('input',{className:'nome',value:visao().nome,maxLength:24});n.setAttribute('aria-label','Nome da visão');
  n.addEventListener('input',()=>{visao().nome=n.value.trim()||'Sem nome'});n.addEventListener('keydown',e=>{if(e.key==='Enter')n.blur()});
  barra.replaceChildren(el('button',{className:'txt',textContent:'Cancelar',on:{click:larga_tudo}}),n,el('button',{className:'txt ok',textContent:'Salvar',on:{click:conclui}}));
  ferramentas();
};
const bt=(n,r,f,cl='ferr')=>{const b=el('button',{className:cl,on:{click:f}},ic(n));if(cl==='ferr')b.append(r);else b.setAttribute('aria-label',r);return b};
/* no app, os cantos do quadro escolhido ficam livres do gesto Voltar do Android */
const cantos=()=>{const r=editando&&!enq&&pecas.get(sel)?.getBoundingClientRect();window.Celular?.cantos(r?r.top:-1,r?r.bottom:-1)};
const ferramentas=()=>{
  cantos();
  if(!editando)return;
  if(enq){
    const z=el('input',{type:'range',min:1,max:6,step:.01,value:corte(sel).z,id:'zoom'});z.setAttribute('aria-label','Aproximar a imagem');
    z.addEventListener('input',()=>{const i=lay().find(i=>i.c===sel);aproxima(+z.value/corte(sel).z,(i.w*cw-4)/2,(i.h*ch-2.25)/2,0,0,true)});
    const v=bt('volta','Voltar ao início',()=>{visao().R[sel]={z:1,x:.5,y:.5};z.value=1;mostra()},'ico');
    pe.replaceChildren(v,el('div',{className:'zoom'},ic('menos'),z,ic('mais')),el('button',{className:'txt ok',textContent:'Pronto',on:{click:saiEnq}}));return;
  }
  if(sel!==null&&lay().some(i=>i.c===sel)){
    pe.replaceChildren(bt('foca','Enquadrar',()=>entraEnq(sel)),bt('video','Vídeo inteiro',inteiro),bt('copia','Repetir',repete),bt('lixo','Tirar',tira));
    return;
  }
  const d=bt('volta','Desfazer',desfaz);d.disabled=!hist.length;d.style.opacity=hist.length?1:.4;
  pe.replaceChildren(bt('monta','Modelos',modelos),bt('cam','Câmeras',escolhe),d,bt('pontos','Mais',mais));
};
const tudo=()=>{mede();barras();mostra()};
const teto=()=>Math.max(MIN[ori],linhas());

/* ---------- ações ---------- */
const abre=id=>{if(!S.v.some(v=>v.id===id))id=S.v[0].id;aviso.hidden=true;S.ativa=id;sel=null;enq=false;app.classList.remove('enq');quadro.scrollTop=0;salva();for(const e of pecas.values()){olho.unobserve(e);e.remove()}pecas.clear();tudo()};
const edita=c=>{if(editando)return;editando=true;if(passo)passo=false;else history.pushState({},'');antes=JSON.stringify(visao());hist=[];sel=c??null;barras();mostra()};
const conclui=()=>{aviso.hidden=true;saiEnq();editando=false;sel=null;if(antes==='nova'||antes!==JSON.stringify(visao()))delete visao().auto;ignora=true;history.back();salva();barras();mostra()};
let ignora=false;
addEventListener('popstate',()=>{if(ignora){ignora=false;return}
  if(!foco.hidden){fechaTela();return}
  if(gravando?.cena&&!passo){saiCena();return}
  if(gravando&&!passo){saiGrav();return}
  if(!editando){passo=false;some();return}
  if(!veu.hidden){fecha();history.pushState({},'');return}
  if(enq){saiEnq();history.pushState({},'');return}
  if(antes==='nova'||antes!==JSON.stringify(visao())){history.pushState({},'');avisa('Suas mudanças ainda não foram salvas',larga_tudo,'Descartar');return}
  cancela()});
const larga_tudo=()=>{ignora=true;history.back();cancela()};
const cancela=()=>{aviso.hidden=true;saiEnq();if(antes==='nova'){S.v=S.v.filter(v=>v.id!==S.ativa);S.ativa=S.v[0].id;editando=false;abre(S.ativa);return}troca(JSON.parse(antes));editando=false;sel=null;barras();mostra()};
const desfaz=()=>{saiEnq();if(!hist.length)return;troca(JSON.parse(hist.pop()));sel=null;barras();mostra()};
const aplica=L=>{visao().L[ori]=L;mostra();ferramentas()};
const tamanho=(w,h)=>{const i=lay().find(i=>i.c===sel);if(!i)return;w=Math.max(MIN[ori],Math.min(COL[ori],w));h=Math.max(MIN[ori],Math.min(teto(),h));if(w===i.w&&h===i.h)return;marca();aplica(resolve(lay(),sel,i.x,i.y,w,h))};
const inteiro=()=>{const i=lay().find(i=>i.c===sel),w=Math.min(i.w,teto());marca();visao().R[sel]={z:1,x:.5,y:.5};aplica(resolve(lay(),sel,i.x,i.y,w,w))};
const repete=()=>{marca();const v=visao(),b=parseInt(sel);let n=1;while(v.cams.includes(b+'.'+n))n++;const k=b+'.'+n;v.R[k]={...corte(sel)};ajusta(v,[...v.cams,k]);sel=k;mostra();ferramentas();pecas.get(k)?.scrollIntoView({block:'nearest',behavior:'smooth'});avisa('Mesma câmera, outro quadro. Toque em Enquadrar para focar outra parte')};
/* enquadrar: a imagem se move e se aproxima dentro do quadro */
const entraEnq=c=>{if(enq)return;marca();enq=true;sel=c;app.classList.add('enq');const e=pecas.get(c);e.prepend(el('div',{className:'sombra'},tela(cam(c),160)));mostra();ferramentas();e.scrollIntoView({block:'nearest'})};
const saiEnq=()=>{if(!enq)return;enq=false;app.classList.remove('enq');for(const x of mesa.querySelectorAll('.sombra'))x.remove();if(hist.at(-1)===JSON.stringify(visao()))hist.pop();mostra();ferramentas()};
const aproxima=(f,px,py,dx,dy,quieto)=>{const i=lay().find(i=>i.c===sel),W=i.w*cw-4,H=i.h*ch-2.25,q=corte(sel),m=imagem(sel,W,H),u=(px-m.l)/m.w,v=(py-m.t)/m.h;
  q.z=Math.max(1,Math.min(6,q.z*f));const w=Math.max(W,H*16/9)*q.z,h=w*9/16;q.x=(W/2-Math.min(0,Math.max(W-w,px+dx-u*w)))/w;q.y=(H/2-Math.min(0,Math.max(H-h,py+dy-v*h)))/h;
  encaixa(pecas.get(sel),i.w*cw,i.h*ch);if(!quieto){const z=$('#zoom');if(z)z.value=q.z}};
const tira=()=>{marca();const v=visao(),c=sel;v.cams=v.cams.filter(x=>x!==c);for(const o in v.L)v.L[o]=sobe(v.L[o].filter(i=>i.c!==c));sel=null;mostra();ferramentas();avisa(cam(c).nome+' saiu da visão',desfaz)};
const ajusta=(v,cs)=>{v.cams=cs;for(const o in v.L){const L=v.L[o].filter(i=>cs.includes(i.c)),col=COL[o],w=L.length?Math.min(...L.map(i=>i.w)):col/2;
  sobe(L);for(const c of cs)if(!L.some(i=>i.c===c)){const n={c,w,h:w,x:0,y:0};busca:for(n.y=0;;n.y++)for(n.x=0;n.x<=col-w;n.x++)if(!L.some(i=>bate(n,i)))break busca;L.push(n)}v.L[o]=L}};
let relogio;const avisa=(t,f,r='Desfazer')=>{clearTimeout(relogio);aviso.replaceChildren(el('span',{textContent:t}));if(f)aviso.append(el('button',{textContent:r,on:{click:()=>{aviso.hidden=true;f()}}}));aviso.hidden=false;relogio=setTimeout(()=>{aviso.hidden=true},5000)};

/* ---------- folhas ---------- */
let volta,passo=false;const some=()=>{veu.hidden=true;veu.replaceChildren();volta?.isConnected&&volta.focus()};
/* a folha aberta fora da montagem conta como um passo do botão Voltar */
const fecha=()=>{if(passo){passo=false;ignora=true;history.back()}some()};
const folha=(t,corpo,rod)=>{if(!editando&&!passo){passo=true;history.pushState({},'')}volta=document.activeElement;const h=el('h2',{textContent:t}),f=el('section',{className:'folha'},el('header',{},h,bt('x','Fechar',fecha,'ico')),el('div',{className:'corpo'},...corpo));f.setAttribute('role','dialog');f.setAttribute('aria-modal','true');f.setAttribute('aria-label',t);if(rod)f.append(el('footer',{},rod));veu.replaceChildren(f);veu.hidden=false;f.querySelector('.ico').focus({preventScroll:true})};
veu.addEventListener('click',e=>{if(e.target===veu)fecha()});
const seletor=(marcadas,muda)=>{
  const s=new Set(marcadas.map(c=>parseInt(c))),lista=el('div',{className:'lista'}),cont=el('span'),todas=el('button',{type:'button'});
  const at=()=>{cont.textContent=s.size?plural(s.size):'Escolha as câmeras';todas.textContent=s.size===CAMERAS.length?'Limpar':'Todas';for(const b of lista.children)b.setAttribute('aria-pressed',s.has(+b.dataset.c));muda([...s])};
  for(const cam of CAMERAS){const c=tela(cam,160);c.quieta=true;desenha(c);const b=el('button',{type:'button',on:{click:()=>{s.has(cam.id)?s.delete(cam.id):s.add(cam.id);at()}}},el('span',{className:'mini'},c),cam.nome);b.dataset.c=cam.id;lista.append(b)}
  todas.addEventListener('click',()=>{if(s.size===CAMERAS.length)s.clear();else CAMERAS.forEach(c=>s.add(c.id));at()});
  return{nos:[el('div',{className:'linha'},cont,todas),lista],at};
};
const cria=()=>{
  let cs=[];const n=el('input',{maxLength:24,placeholder:'Noite, Viagem, Loja',autocomplete:'off'}),b=el('button',{type:'button',on:{click:()=>{const v={id:novoId(),nome:n.value.trim()||'Visão '+(S.v.length+1),cams:cs.map(String),L:{},R:{}};S.v.push(v);S.ativa=v.id;some();abre(v.id);edita();antes='nova';delete v.auto}}});
  const s=seletor([],l=>{cs=l;b.disabled=!l.length;b.textContent=l.length?'Montar com '+plural(l.length):'Escolha pelo menos uma'});
  folha('Nova visão',[el('label',{},'Nome',n),...s.nos],b);s.at();
};
const escolhe=()=>{let cs;const b=el('button',{type:'button',textContent:'Usar estas câmeras',on:{click:()=>{marca();const v=visao(),fica=v.cams.filter(k=>cs.includes(parseInt(k)));ajusta(v,[...fica,...cs.filter(c=>!fica.some(k=>parseInt(k)===c)).map(String)]);sel=null;fecha();mostra();ferramentas()}}});const s=seletor(visao().cams,l=>{cs=l});folha('Câmeras da visão',s.nos,b);s.at()};
const modelos=()=>{const m=el('div',{className:'modelos'});
  for(const[t,f]of MODELOS){const L=f(visao().cams),i=el('i'),e=ori==='p'?54/24:78/48;if(ori==='l'){i.style.width='78px';i.style.height='40px'}for(const p of L)i.append(el('b',{style:`left:${p.x*e+.5}px;top:${p.y*e*.5625+.5}px;width:${p.w*e-1}px;height:${p.h*e*.5625-1}px`}));
    m.append(el('button',{type:'button',on:{click:()=>{marca();fecha();quadro.scrollTop=0;aplica(f(visao().cams))}}},i,t))}
  folha('Modelos',[m]);};
const sai=()=>{if(editando){editando=false;ignora=true;history.back()}};
const mais=()=>folha(visao().nome,[
  el('button',{className:'acao',type:'button',on:{click:()=>{const v=JSON.parse(JSON.stringify(visao()));v.id=novoId();v.nome=(v.nome+' cópia').slice(0,24);S.v.push(v);fecha();delete v.auto;sai();abre(v.id);avisa('Visão duplicada')}}},ic('copia'),'Duplicar visão'),
  el('button',{className:'acao',type:'button',on:{click:()=>{fecha();if(S.v.length===1){avisa('Esta é a sua única visão');return}const p=S.v.findIndex(v=>v.id===S.ativa),[v]=S.v.splice(p,1);sai();abre(S.v[Math.max(0,p-1)].id);avisa(v.nome+' foi excluída',()=>{S.v.splice(p,0,v);abre(v.id)})}}},ic('lixo'),'Excluir visão')]);

/* ---------- tela cheia ---------- */
let fechaTela=()=>{};
const amplia=c=>{
  c=parseInt(c);const cs=[...new Set([...lay()].sort(ordem).map(i=>parseInt(i.c)))],p=cs.indexOf(c),ir=d=>amplia(cs[(p+d+cs.length)%cs.length]),cam=POR.get(c),novo=foco.hidden;
  const tv=el('div',{className:'tv'},tela(cam,960));let x0=null;
  tv.addEventListener('pointerdown',e=>{x0=e.clientX});tv.addEventListener('pointerup',e=>{const d=e.clientX-x0;if(x0!==null&&Math.abs(d)>50&&cs.length>1)ir(d<0?1:-1);x0=null});
  const tira=el('div',{className:'tira'});for(const k of cs){const b=el('button',{on:{click:()=>amplia(k)}},tela(POR.get(k),160));b.setAttribute('aria-label',POR.get(k).nome);b.setAttribute('aria-current',k===c);tira.append(b)}
  const ant=bt('ant','Câmera anterior',()=>ir(-1),'ico'),pro=bt('prox','Próxima câmera',()=>ir(1),'ico');ant.hidden=pro.hidden=cs.length<2;
  for(const p of videos.values())p.v.muted=true;
  const som=bt('mudo','Ligar o som',()=>{const v=player(c).v;v.muted=!v.muted;som.replaceChildren(ic(v.muted?'mudo':'som'));som.setAttribute('aria-label',v.muted?'Ligar o som':'Desligar o som')},'ico');som.hidden=!videos.get(c)?.som;
  fechaTela=()=>{for(const p of videos.values())p.v.muted=true;foco.hidden=true;foco.replaceChildren();pecas.get(''+c)?.focus({preventScroll:true})};
  const f=bt('x','Fechar',()=>history.back(),'ico');f.id='fechaFoco';
  foco.replaceChildren(el('div',{className:'barra'},el('strong',{},cam.nome,Object.assign(el('small',{id:'focoEstado',textContent:situacao(c)}),{})),som,ant,pro,f),tv,tira);$('#focoEstado').dataset.c=c;foco.hidden=false;if(novo)history.pushState({},'');f.focus({preventScroll:true});
  const at=tira.querySelector('[aria-current=true]');if(at)tira.scrollLeft=at.offsetLeft-tira.clientWidth/2+56;
};

/* ---------- gestos ---------- */
const dedos=new Map();let espera;
const pos=e=>{const r=mesa.getBoundingClientRect();return[e.clientX-r.left,e.clientY-r.top]};
const solta=(tipo,c,e,h)=>{ /* começa a mover ou a mudar o tamanho */
  const i=lay().find(i=>i.c===c),[x,y]=pos(e);
  g={tipo,c,h,id:e.pointerId,base:lay().map(i=>({...i})),i0:{...i},x0:x,y0:y,L:null,vivo:true,cx:e.clientX,cy:e.clientY};
  sel=c;const p=pecas.get(c);p.classList.add('ativa');for(const q of pecas.values())q.classList.toggle('sel',q===p);
  poe(vaga,i);mesa.append(vaga);ferramentas();
};
const segue=()=>{
  const r=mesa.getBoundingClientRect(),x=g.cx-r.left,y=g.cy-r.top,p=pecas.get(g.c),i=g.i0,col=COL[ori];let a;
  if(g.tipo==='move'){
    const px=Math.max(-20,Math.min((col-i.w)*cw+20,i.x*cw+x-g.x0)),py=Math.max(-10,i.y*ch+y-g.y0);
    p.style.transform=`translate(${px}px,${py}px)`;a=[Math.round(px/cw),Math.round(py/ch),i.w,i.h];
  }else{
    const[sx,sy]=g.h,lim=(v,a,b)=>Math.max(a,Math.min(b,v)),m=MIN[ori];
    let lp=lim(i.w*cw+(x-g.x0)*sx,m*cw,(sx>0?col-i.x:i.x+i.w)*cw),ap=lim(i.h*ch+(y-g.y0)*sy,m*ch,teto()*ch),w=Math.round(lp/cw),h=Math.round(ap/ch);
    if(corte(g.c).z===1&&Math.abs(w-h)<=1&&w<=teto()){h=w;ap=lp*9/16} /* ímã no formato do vídeo inteiro */
    const ox=sx>0?i.x*cw:(i.x+i.w)*cw-lp,oy=sy>0?i.y*ch:(i.y+i.h)*ch-ap;
    p.style.width=lp+'px';p.style.height=ap+'px';p.style.transform=`translate(${ox}px,${oy}px)`;encaixa(p,lp,ap);
    a=[sx>0?i.x:i.x+i.w-w,sy>0?i.y:Math.max(0,i.y+i.h-h),w,h];
  }
  const k=a.join();if(k!==g.k){g.k=k;g.L=resolve(g.base,g.c,...a);mostra(g.L);poe(vaga,g.L.find(i=>i.c===g.c))}
};
const rola=()=>{if(g?.vivo&&g.tipo==='move'){const r=quadro.getBoundingClientRect(),d=g.cy<r.top+44?-7:g.cy>r.bottom-44?7:0;if(d){const s=quadro.scrollTop;quadro.scrollTop+=d;if(s!==quadro.scrollTop)segue()}}requestAnimationFrame(rola)};requestAnimationFrame(rola);
const larga=ok=>{if(!g)return;const q=g;g=null;pecas.get(q.c)?.classList.remove('ativa');vaga.remove();
  if(ok&&q.L&&JSON.stringify(q.L)!==JSON.stringify(q.base)){marca();visao().L[ori]=q.L}mostra();ferramentas()};
mesa.addEventListener('pointerdown',e=>{
  if(e.button)return;dedos.set(e.pointerId,{x:e.clientX,y:e.clientY});
  const p=e.target.closest('.cam');
  if(enq)return;
  if(dedos.size===2&&editando&&(g||toque)){const c=g?.c??toque.c;larga(false);toque=null;if(c!==null)entraEnq(c);return} /* dois dedos aproximam a imagem */
  if(dedos.size>1)return;
  const al=e.target.closest('.al');
  if(editando&&al){try{mesa.setPointerCapture(e.pointerId)}catch{}solta('tam',p.dataset.c,e,al.dataset.h.split(',').map(Number));return}
  const t={c:p?p.dataset.c:null,x:e.clientX,y:e.clientY,e};toque=t;
  if(p&&!editando&&!gravando)espera=setTimeout(()=>{if(toque!==t)return;toque=null;edita(t.c);navigator.vibrate?.(12);solta('move',t.c,t.e)},380);
});
let toque=null,dupla={c:null,t:0};
mesa.addEventListener('wheel',e=>{if(!enq)return;e.preventDefault();const r=pecas.get(sel).querySelector('.video').getBoundingClientRect();aproxima(Math.exp(-e.deltaY*.002),e.clientX-r.left,e.clientY-r.top,0,0)},{passive:false});
addEventListener('pointermove',e=>{
  if(!dedos.has(e.pointerId))return;
  if(enq){const m=()=>{const d=[...dedos.values()],a=d[0],b=d[1]??a;return[(a.x+b.x)/2,(a.y+b.y)/2,Math.hypot(a.x-b.x,a.y-b.y)]},[x0,y0,d0]=m();dedos.set(e.pointerId,{x:e.clientX,y:e.clientY});const[x,y,d]=m(),r=pecas.get(sel).querySelector('.video').getBoundingClientRect();aproxima(d0>10&&d>10?d/d0:1,x0-r.left,y0-r.top,x-x0,y-y0);return}
  dedos.set(e.pointerId,{x:e.clientX,y:e.clientY});
  if(g){if(e.pointerId===g.id){g.cx=e.clientX;g.cy=e.clientY;segue()}return}
  if(toque&&Math.hypot(e.clientX-toque.x,e.clientY-toque.y)>7){clearTimeout(espera);if(editando&&toque.c!==null){const t=toque;toque=null;solta('move',t.c,t.e);g.cx=e.clientX;g.cy=e.clientY;segue()}}
});
addEventListener('pointerup',e=>{
  if(!dedos.delete(e.pointerId))return;clearTimeout(espera);if(enq)return;
  if(g){larga(true);return}
  const t=toque;toque=null;if(!t)return;const dx=e.clientX-t.x,dy=e.clientY-t.y;
  if(Math.hypot(dx,dy)<8){if(editando){const n=performance.now();if(t.c!==null&&dupla.c===t.c&&n-dupla.t<340){dupla.c=null;entraEnq(t.c);return}dupla={c:t.c,t:n};sel=t.c;mostra();ferramentas()}else if(t.c!==null)gravando?.cena?querCam(t.c):amplia(t.c)}
  else if(!editando&&!gravando?.cena&&Math.abs(dx)>60&&Math.abs(dx)>2*Math.abs(dy)){const p=S.v.findIndex(v=>v.id===S.ativa)+(dx<0?1:-1);if(S.v[p])abre(S.v[p].id)}
});
addEventListener('pointercancel',e=>{dedos.delete(e.pointerId);clearTimeout(espera);toque=null;larga(false)});
mesa.addEventListener('touchmove',e=>{if(g||enq)e.preventDefault()},{passive:false});
mesa.addEventListener('contextmenu',e=>e.preventDefault());
mesa.addEventListener('keydown',e=>{
  const p=e.target.closest('.cam');if(!p)return;const c=p.dataset.c;
  if(!editando){if(e.key==='Enter'||e.key===' '){e.preventDefault();gravando?.cena?querCam(c):amplia(c)}return}
  const s={ArrowLeft:[-1,0],ArrowRight:[1,0],ArrowUp:[0,-1],ArrowDown:[0,1]}[e.key],i=lay().find(i=>i.c===c);
  if(enq){if(s)aproxima(1,0,0,-s[0]*16,-s[1]*16);else if('+='.includes(e.key))aproxima(1.15,(i.w*cw-4)/2,(i.h*ch-2)/2,0,0);else if(e.key==='-')aproxima(1/1.15,(i.w*cw-4)/2,(i.h*ch-2)/2,0,0);else if(e.key==='Enter')saiEnq();else return;e.preventDefault();return}
  if(e.key==='Enter'||e.key===' '){e.preventDefault();if(sel===c)entraEnq(c);else{sel=c;mostra();ferramentas()}return}
  if(!s)return;e.preventDefault();sel=c;
  if(e.shiftKey)tamanho(i.w+s[0]*2,i.h+s[1]*2);else{marca();aplica(resolve(lay(),c,i.x+s[0]*i.w,i.y+s[1]*i.h,i.w,i.h))}
});
addEventListener('keydown',e=>{if(e.key!=='Escape')return;if(!veu.hidden)fecha();else if(!foco.hidden)history.back();else if(enq)saiEnq();else if(sel!==null){sel=null;mostra();ferramentas()}});
let lar=0,alt=0;const muda=()=>{if(document.activeElement?.tagName!=='INPUT')app.classList.toggle('deitado',innerWidth>innerHeight);if(quadro.clientWidth===lar&&quadro.clientHeight===alt)return;lar=quadro.clientWidth;alt=quadro.clientHeight;const o=ori;mede();if(o!==ori){larga(false);saiEnq();sel=null;barras()}if(!g)mostra()};
quadro.addEventListener('scroll',()=>{if(sel!==null)cantos()},{passive:true});
const obs=new ResizeObserver(muda);obs.observe(quadro);addEventListener('resize',muda);
/* ---------- gravações. Um relógio só (T) manda em todas as câmeras; cada <video> acompanha esse relógio ---------- */
let gravando=null; /* null = ao vivo */
const MIN1=60000,doDia=t=>{const d=new Date(t);return new Date(d.getFullYear(),d.getMonth(),d.getDate()).getTime()},n2=n=>String(n).padStart(2,'0');
const textoDia=t=>{const d=new Date(t);return d.getFullYear()+'-'+n2(d.getMonth()+1)+'-'+n2(d.getDate())};
const textoHora=(t,s=true)=>{const d=new Date(t);return n2(d.getHours())+':'+n2(d.getMinutes())+(s?':'+n2(d.getSeconds()):'')};
const buscaDia=async(t,forca)=>{const G=gravando,dia=textoDia(t);if(!G||(G.dias.has(dia)&&!forca))return;G.dias.set(dia,G.dias.get(dia)??new Map());
  for(const nuvem of forca?[0]:[0,1]){try{
    const r=await fetch('/gravacoes?dia='+dia+'&nuvem='+nuvem,{cache:'no-store'});if(r.status===401){location.href='/entrar';return}if(!r.ok)throw 0;
    const j=await r.json();if(gravando!==G)return;G.atraso=j.agora-Date.now();if(nuvem&&j.falhou)avisa('Não consegui consultar o Google Drive. Mostrando só o que está no celular');
    const m=G.dias.get(dia);for(const[c,l]of Object.entries(j.cams)){const a=m.get(+c)??new Map();for(const[q,ini,dur,mov]of l)a.set(q,{q,ini,fim:ini+dur,mov});m.set(+c,a)}
    junta();if(!nuvem&&!forca&&G.abrindo){G.abrindo=false;comecaNoFim()}
  }catch{if(!nuvem&&gravando===G){G.dias.delete(dia);avisa('Não consegui abrir as gravações. Confira o Wi-Fi')}}}};
const junta=()=>{const G=gravando;G.trechos=new Map();for(const m of G.dias.values())for(const[c,a]of m)G.trechos.set(c,[...(G.trechos.get(c)??[]),...a.values()]);
  for(const l of G.trechos.values()){l.sort((a,b)=>a.ini-b.ini);for(let i=0;i<l.length-1;i++)if(l[i+1].ini-l[i].fim<3000)l[i].fim=l[i+1].ini}pintaLinha()};
const naTela=()=>[...new Set(visao().cams.map(c=>parseInt(c)))];
const lista=id=>gravando.trechos.get(id)??[];
const trechoEm=(id,t)=>lista(id).find(x=>x.ini<=t&&t<x.fim);
const fimDeTudo=()=>Math.max(0,...naTela().map(id=>lista(id).at(-1)?.fim??0));
const comecaNoFim=()=>{const f=fimDeTudo();if(!f){avisa('Ainda não há gravações deste dia. Escolha outra data');return}pula(Math.max(...naTela().map(id=>lista(id).at(-1)?.ini??0)))};
const entraGrav=()=>{if(gravando||editando)return;if(!MS){avisa('Este navegador não toca as gravações');return}
  gravando={T:Date.now()-2*MIN1,vel:1,tocando:false,dias:new Map(),trechos:new Map(),atraso:0,abrindo:true,O:0,ult:0,espera:0,vez:0};history.pushState({},'');app.classList.add('grava');
  corrente?.abort();corrente=null;ouvindo='';barras();origem();mostra();buscaDia(gravando.T);gravando.relogio=setInterval(tique,100)};
const saiGrav=()=>{const G=gravando;if(!G)return;clearInterval(G.relogio);gravando=null;app.classList.remove('grava');
  for(const p of videos.values()){p.g=null;p.v.pause();p.v.playbackRate=1;p.serie=0;p.estado='';estado(p,'Conectando')}barras();mostra();reabre()};
/* cada câmera ganha uma fita de 26 horas; a posição na fita é a hora do dia */
const origem=()=>{const G=gravando;G.O=doDia(G.T)-60*MIN1;for(const p of videos.values())p.g=null};
const fita=p=>{if(p.g)return p.g;const g=p.g={partes:[],vez:0,baixa:false,sb:null,fila:Promise.resolve(),falta:0};
  p.sb=null;p.fila=[];p.serie=0;const ms=p.ms=new MS(),velho=p.v.src;p.v.src=URL.createObjectURL(ms);if(velho)URL.revokeObjectURL(velho);
  g.pronta=new Promise(ok=>ms.addEventListener('sourceopen',()=>{if(p.g===g)ms.duration=26*3600;ok()},{once:true}));g.ms=ms;return g};
const passoSb=(g,f)=>g.fila=g.fila.catch(()=>{}).then(()=>new Promise((ok,ruim)=>{if(!g.sb||g.ms.readyState==='closed'){ruim(new Error('fechada'));return}
  const fim=()=>{g.sb.removeEventListener('error',err);ok()},err=()=>{g.sb.removeEventListener('updateend',fim);ruim(new Error('video'))};
  try{f(g.sb)}catch(e){ruim(e);return}if(g.sb.updating){g.sb.addEventListener('updateend',fim,{once:true});g.sb.addEventListener('error',err,{once:true})}else ok()}));
const formato=b=>{let c='';const n=Math.min(b.length,8000);let som=false;for(let i=0;i<n-8;i++){if(!c&&b[i]===97&&b[i+1]===118&&b[i+2]===99&&b[i+3]===67)c=[5,6,7].map(k=>b[i+k].toString(16).padStart(2,'0')).join('');if(b[i]===109&&b[i+1]===112&&b[i+2]===52&&b[i+3]===97)som=true}return c&&'video/mp4; codecs="avc1.'+c+(som?',mp4a.40.2':'')+'"'};
const dentro=(v,s)=>{for(let i=0;i<v.buffered.length;i++)if(v.buffered.start(i)-.05<=s&&s<v.buffered.end(i)-.05)return[v.buffered.start(i),v.buffered.end(i)]};
const baixa=async(p,x,de)=>{const G=gravando,g=fita(p),vez=g.vez;g.baixa=true;const vale=()=>gravando===G&&p.g===g&&g.vez===vez;
  try{
    const r=await fetch('/trecho/'+p.id+'/'+x.q+(de>4?'?de='+(de-.5).toFixed(1):''));if(r.status===401){location.href='/entrar';return}if(!r.ok)throw 0;
    const b=new Uint8Array(await r.arrayBuffer());if(!vale())return;const tipo=formato(b);if(!tipo||!MS.isTypeSupported(tipo))throw 0;
    await g.pronta;if(!vale())return;
    if(!g.sb){g.sb=g.ms.addSourceBuffer(tipo);g.tipo=tipo}else if(g.tipo!==tipo){if(g.sb.changeType)await passoSb(g,s=>s.changeType(tipo));g.tipo=tipo}
    /* o nome do arquivo só tem segundos: encosta no trecho anterior para não abrir um buraco entre os dois */
    let pos=(x.ini-G.O)/1000;const a=g.partes.at(-1);if(a&&Math.abs(a.ate-pos)<=1.6)pos=a.ate;
    await passoSb(g,s=>{s.abort();s.timestampOffset=pos});
    for(let o=0;o<b.length;o+=1<<20){if(!vale())return;const peca=b.subarray(o,o+(1<<20));
      try{await passoSb(g,s=>s.appendBuffer(peca))}catch(e){if(e.name!=='QuotaExceededError')throw e;const s0=(G.T-G.O)/1000;await passoSb(g,s=>s.remove(0,Math.max(.1,s0-3)));await passoSb(g,s=>s.appendBuffer(peca))}}
    if(!vale())return;const meio=pos+Math.max(de,0)+.6,f=dentro(p.v,meio);g.partes.push({x,ini:pos+Math.max(0,de-4),ate:f?f[1]:(x.fim-G.O)/1000});g.falta=0;
  }catch(e){if(vale()){g.partes.push({x,ruim:true,ini:(x.ini-G.O)/1000,ate:(x.fim-G.O)/1000})}}finally{if(p.g===g&&g.vez===vez)g.baixa=false}};
const cuida=p=>{const G=gravando,g=fita(p),s=(G.T-G.O)/1000,l=lista(p.id);if(g.baixa)return;
  g.partes=g.partes.filter(a=>a.ate>s-30);
  const aqui=trechoEm(p.id,G.T);if(aqui&&!g.partes.some(a=>a.x.q===aqui.q)){g.partes=[];baixa(p,aqui,(G.T-aqui.ini)/1000);return}
  const u=g.partes.at(-1);if(aqui||u){const k=u?l.findIndex(x=>x.q===u.x.q):-1,prox=k>=0?l[k+1]:null;if(prox&&(prox.ini-G.T)/1000<25*Math.max(1,G.vel)&&!g.partes.some(a=>a.x.q===prox.q)){baixa(p,prox,0);return}}
  if(g.sb&&p.v.buffered.length&&s-p.v.buffered.start(0)>40){g.baixa=true;passoSb(g,b=>b.remove(0,s-15)).catch(()=>{}).finally(()=>{g.baixa=false})}};
/* muda a hora: aproveita o que já está carregado e busca o resto */
const pula=t=>{const G=gravando;if(!G)return;G.abrindo=false;const f=fimDeTudo();G.T=f&&t>f-1500&&textoDia(t)===textoDia(f)?Math.max(0,f-1500):t;G.espera=0;
  if(G.T<G.O+5*MIN1||G.T>G.O+25.5*60*MIN1)origem();
  for(const p of videos.values()){const g=p.g;if(!g)continue;if(!dentro(p.v,(G.T-G.O)/1000)){g.vez++;g.baixa=false;g.partes=[];if(g.sb)passoSb(g,s=>s.remove(0,26*3600)).catch(()=>{})}}
  buscaDia(G.T);tique();pintaLinha()};
const toca=sim=>{const G=gravando;if(!G)return;G.tocando=sim;G.ult=performance.now();if(!sim)for(const p of videos.values())p.v.pause();const b=$('#tocar');if(b){b.replaceChildren(ic(sim?'pausa':'play'));b.setAttribute('aria-label',sim?'Pausar':'Reproduzir')}};
const tique=()=>{const G=gravando;if(!G||document.hidden)return;const agora=performance.now(),dt=G.ult?Math.min(500,agora-G.ult):0;G.ult=agora;
  if(G.dedo)return;
  let falta=false,tem=false;const s0=(G.T-G.O)/1000;
  for(const id of naTela()){const p=player(id),x=trechoEm(id,G.T);cuida(p);const g=p.g;
    if(!x){estado(p,'Sem gravação');continue}
    const parte=g.partes.find(a=>a.x.q===x.q);if(parte?.ruim){estado(p,'Gravação com defeito');continue}
    if(dentro(p.v,s0)&&(p.v.readyState>=2||p.v.seeking===false)){tem=true;g.falta=0;estado(p,'ok');continue}
    /* pequeno intervalo entre dois trechos: segue sem parar */
    let perto=false;for(let i=0;i<p.v.buffered.length;i++){const d=p.v.buffered.start(i)-s0;if(d>=0&&d<1.8)perto=true}
    if(perto){tem=true;continue}
    g.falta||=agora;if(agora-g.falta<10000)falta=true;else estado(p,'Carregando')}
  if(G.tocando){
    if(!falta){G.T+=dt*G.vel;if(G.cena&&G.T>=G.cena.b){toca(false);pula(G.cena.a);return}
      const f=fimDeTudo();if(f&&G.T>=f-300){if(textoDia(f)===textoDia(Date.now()+G.atraso)&&!G.refaz){G.refaz=true;buscaDia(f,true).finally(()=>{G.refaz=false;if(gravando===G&&G.T>=fimDeTudo()-300){toca(false);avisa('Você chegou ao fim das gravações')}})}G.T=f-300}
      else if(!tem&&!naTela().some(id=>trechoEm(id,G.T))){const n=Math.min(...naTela().map(id=>lista(id).find(x=>x.ini>G.T)?.ini??Infinity));if(n<Infinity)pula(n)}}
  }
  const s=(G.T-G.O)/1000;for(const p of videos.values()){const v=p.v;if(!p.g||!dentro(v,s)){if(!v.paused)v.pause();continue}
    const d=v.currentTime-s;if(G.tocando&&!falta){if(Math.abs(d)>.6*Math.max(1,G.vel)){if(!v.seeking)v.currentTime=s}else v.playbackRate=G.vel*(d>.08?.95:d<-.08?1.05:1);if(v.paused)v.play().catch(()=>{})}
    else{if(!v.paused)v.pause();if(Math.abs(d)>.15&&!v.seeking)v.currentTime=s}}
  const e=$('#tocar');e?.classList.toggle('carrega',falta);if(++G.vez%3===0)pintaLinha();
  if(G.vez%300===0&&textoDia(G.T)===textoDia(Date.now()))buscaDia(G.T,true)};
/* movimentos: trechos seguidos contam como um só */
const movimentos=()=>{const r=[];for(const id of naTela()){let f=-1;for(const x of lista(id))if(x.mov){if(x.ini-f>5000)r.push(x.ini);f=x.fim}}return r.sort((a,b)=>a-b)};
const outroMov=d=>{const T=gravando.T,m=movimentos(),x=d>0?m.find(i=>i>T+1000):m.filter(i=>i<T-3000).at(-1);if(x===undefined)avisa(d>0?'Não há movimento depois deste ponto':'Não há movimento antes deste ponto');else pula(x)};
/* linha do tempo: a hora fica parada no meio e a linha corre por baixo */
const LARG=30*MIN1;
const pintaLinha=()=>{if(gravando?.cena){pintaCena();return}const G=gravando,c=$('#linha');if(!G||!c)return;const w=c.clientWidth,h=c.clientHeight,z=Math.min(2,devicePixelRatio);if(!w)return;if(c.width!==Math.round(w*z)){c.width=Math.round(w*z);c.height=Math.round(h*z)}
  const k=c.getContext('2d');k.setTransform(z,0,0,z,0,0);k.clearRect(0,0,w,h);const a=G.T-LARG/2,X=t=>(t-a)/LARG*w,y=8,al=h-30;
  k.fillStyle='#062630';k.fillRect(0,y,w,al);const ids=naTela();
  for(const mov of[0,1]){k.fillStyle=mov?'#8FE6DA':'#1E6475';for(const id of ids)for(const x of lista(id))if(x.mov===mov&&x.fim>a&&x.ini<a+LARG){const l=X(x.ini);k.fillRect(l,y,X(x.fim)-l+.5,al)}}
  k.fillStyle='#B5D6D8';k.font='500 12px Figtree,sans-serif';k.textAlign='center';for(let t=Math.ceil(a/(5*MIN1))*5*MIN1;t<a+LARG;t+=5*MIN1){k.fillRect(X(t)-.5,h-22,1,5);if(t%(10*MIN1)===0)k.fillText(textoHora(t,false),X(t),h-4)}
  k.fillStyle='#F1F7F7';k.fillRect(w/2-1.5,2,3,al+12);
  c.setAttribute('aria-valuetext',textoHora(G.T));const r=$('#hora'),d=$('#dia'),q=$('#agora');if(q)q.textContent=textoHora(G.T);if(d&&document.activeElement!==d)d.value=textoDia(G.T);if(r&&document.activeElement!==r)r.value=textoHora(G.T,false)};
const painel=()=>{const G=gravando;
  const dia=el('input',{type:'date',id:'dia',max:textoDia(Date.now())}),hora=el('input',{type:'time',id:'hora'});dia.setAttribute('aria-label','Dia da gravação');hora.setAttribute('aria-label','Hora da gravação');
  const vai=()=>{if(!dia.value||!hora.value)return;const[a,m,d]=dia.value.split('-').map(Number),[h,n]=hora.value.split(':').map(Number),t=new Date(a,m-1,d,h,n).getTime();G.abrindo=false;buscaDia(t).then(()=>{if(gravando===G)pula(t)})};
  dia.addEventListener('change',vai);hora.addEventListener('change',vai);
  const linha=el('canvas',{id:'linha',tabIndex:0});linha.setAttribute('role','slider');linha.setAttribute('aria-label','Linha do tempo');let x0=null,T0;
  linha.addEventListener('pointerdown',e=>{try{linha.setPointerCapture(e.pointerId)}catch{}x0=e.clientX;T0=G.T;G.dedo=true;for(const p of videos.values())p.v.pause()});
  linha.addEventListener('pointermove',e=>{if(x0===null)return;G.T=T0-(e.clientX-x0)/linha.clientWidth*LARG;pintaLinha()});
  const larga=e=>{if(x0===null)return;const parado=Math.abs(e.clientX-x0)<6,r=linha.getBoundingClientRect();x0=null;G.dedo=false;pula(parado&&e.type==='pointerup'?T0+((e.clientX-r.left)/r.width-.5)*LARG:G.T)};
  linha.addEventListener('pointerup',larga);linha.addEventListener('pointercancel',larga);
  linha.addEventListener('keydown',e=>{const d={ArrowLeft:-10,ArrowRight:10,PageUp:-300,PageDown:300}[e.key];if(d){e.preventDefault();pula(G.T+d*1000)}});
  const vel=el('button',{className:'txt vel',textContent:G.vel+'x',on:{click:()=>{G.vel=G.vel===4?1:G.vel*2;vel.textContent=G.vel+'x';vel.setAttribute('aria-label','Velocidade '+G.vel+' vezes')}}});vel.setAttribute('aria-label','Velocidade '+G.vel+' vezes');
  const dez=(n,r,d)=>{const b=el('button',{className:'txt',textContent:n,on:{click:()=>pula(G.T+d)}});b.setAttribute('aria-label',r);return b};
  const play=bt(G.tocando?'pausa':'play',G.tocando?'Pausar':'Reproduzir',()=>toca(!gravando.tocando),'ico');play.id='tocar';
  pe.replaceChildren(el('div',{className:'quando'},el('button',{className:'txt vivo',textContent:'Ao vivo',on:{click:()=>history.back()}}),dia,hora),linha,
    el('div',{className:'toque'},bt('antmov','Movimento anterior',()=>outroMov(-1),'ico'),dez('-10','Voltar 10 segundos',-10000),play,dez('+10','Avançar 10 segundos',10000),bt('proxmov','Próximo movimento',()=>outroMov(1),'ico'),vel));pintaLinha()};

/* ---------- salvar uma cena: o começo e o fim são puxados na linha; as câmeras são marcadas na própria tela ---------- */
const CENA=10*MIN1,noApp=!!window.Celular;
const tempo=ms=>{const s=Math.round(ms/1000);return s<60?s+' s':Math.floor(s/60)+' min'+(s%60?' '+s%60+' s':'')};
const seg=t=>Math.floor(t/1000)*1000;
const entraCena=()=>{const G=gravando;if(!G||G.cena)return;const f=fimDeTudo();if(!f||!naTela().some(id=>trechoEm(id,Math.min(G.T,f-1)))){avisa('Não há gravação neste ponto. Escolha outro momento');return}
  toca(false);G.vel=1;const a=seg(Math.min(G.T,f-15000)-5000),b=Math.min(seg(f),a+20000),mexe=naTela().filter(id=>trechoEm(id,G.T)?.mov);
  /* já vem marcada a câmera que viu o movimento; sem movimento, vêm todas */
  G.cena={a,b,cams:new Set(mexe.length?mexe:naTela().filter(id=>trechoEm(id,Math.min(G.T,f-1)))),salvando:false};enquadraCena();history.pushState({},'');app.classList.add('cena');barras();marcaCams();pula(a)};
const saiCena=()=>{if(!gravando?.cena)return;toca(false);gravando.cena=null;app.classList.remove('cena');for(const e of pecas.values()){e.classList.remove('quer');e.removeAttribute('aria-pressed')}barras()};
/* a janela da linha acompanha o tamanho da cena, para as alças ficarem sempre fáceis de pegar */
const enquadraCena=()=>{const c=gravando.cena,l=Math.max(30000,(c.b-c.a)*2.2);c.larg=l;c.ini=(c.a+c.b)/2-l/2};
const marcaCams=()=>{const c=gravando.cena;for(const[k,e]of pecas){const q=c.cams.has(parseInt(k));e.classList.toggle('quer',q);e.setAttribute('aria-pressed',q)}
  const n=c.cams.size,b=$('#salvaCena'),t=$('#todasCena');if(b&&!c.salvando){b.disabled=!n;b.textContent=!n?'Escolha uma câmera':(noApp?'Salvar ':'Baixar ')+n+(n===1?' vídeo':' vídeos')}if(t)t.textContent=n===naTela().length?'Limpar':'Todas'};
const querCam=k=>{const c=gravando.cena,id=parseInt(k);if(c.salvando)return;c.cams.has(id)?c.cams.delete(id):c.cams.add(id);marcaCams()};
const pintaCena=()=>{const G=gravando,q=G.cena,c=$('#corte');if(!c)return;const w=c.clientWidth,h=c.clientHeight,z=Math.min(2,devicePixelRatio);if(!w)return;if(c.width!==Math.round(w*z)){c.width=Math.round(w*z);c.height=Math.round(h*z)}
  const k=c.getContext('2d'),X=t=>(t-q.ini)/q.larg*w,y=6,al=h-28,xa=X(q.a),xb=X(q.b);k.setTransform(z,0,0,z,0,0);k.clearRect(0,0,w,h);k.fillStyle='#062630';k.fillRect(0,y,w,al);
  for(const mov of[0,1]){k.fillStyle=mov?'#8FE6DA':'#1E6475';for(const id of naTela())for(const x of lista(id))if(x.mov===mov&&x.fim>q.ini&&x.ini<q.ini+q.larg){const l=X(x.ini);k.fillRect(l,y,X(x.fim)-l+.5,al)}}
  k.fillStyle='rgba(2,18,26,.72)';k.fillRect(0,y,Math.max(0,xa),al);k.fillRect(xb,y,Math.max(0,w-xb),al);
  k.strokeStyle='#F1F7F7';k.lineWidth=3;k.strokeRect(xa,y+1.5,xb-xa,al-3);
  for(const x of[xa,xb]){k.fillStyle='#F1F7F7';k.beginPath();k.roundRect(x-8,y,16,al,6);k.fill();k.fillStyle='#06303B';k.fillRect(x-1,y+al/2-8,2,16)}
  if(G.T>q.a+200&&G.T<q.b-200){k.fillStyle='#F1F7F7';k.fillRect(X(G.T)-1,y-4,2,al+8)}
  const passo=[5,10,15,30,60,120,300].find(s=>s*1000/q.larg*w>=70)??600;k.fillStyle='#B5D6D8';k.font='500 12px Figtree,sans-serif';k.textAlign='center';
  for(let t=Math.ceil(q.ini/passo/1000)*passo*1000;t<q.ini+q.larg;t+=passo*1000)if(X(t)>28&&X(t)<w-28)k.fillText(textoHora(t),X(t),h-5);
  const d=$('#dura'),i=$('#entre');if(d)d.textContent=tempo(q.b-q.a);if(i)i.textContent=textoHora(q.a)+' a '+textoHora(q.b);c.setAttribute('aria-valuetext','de '+textoHora(q.a)+' a '+textoHora(q.b))};
const painelCena=()=>{const G=gravando,q=G.cena;
  barra.replaceChildren(el('strong',{className:'titulo'},'Salvar cena',el('small',{textContent:'Toque nas câmeras que você quer'})),el('button',{className:'txt',id:'todasCena',on:{click:()=>{if(q.salvando)return;const t=naTela();q.cams=q.cams.size===t.length?new Set():new Set(t);marcaCams()}}}));
  const linha=el('canvas',{id:'corte',tabIndex:0});linha.setAttribute('role','slider');linha.setAttribute('aria-label','Começo e fim da cena');let p=null;
  const muda=(qual,t)=>{const f=seg(fimDeTudo());t=seg(t+500);
    if(qual==='tudo'){const l=q.b-q.a;q.a=Math.min(t,f-l);q.b=q.a+l}
    else if(qual==='a')q.a=Math.max(q.b-CENA,Math.min(q.b-2000,t));else q.b=Math.min(f,q.a+CENA,Math.max(q.a+2000,t));
    /* a imagem acompanha a alça enquanto o vídeo daquele ponto já está carregado */
    const v=qual==='b'?q.b-300:q.a,s=(v-G.O)/1000;if(naTela().every(id=>!trechoEm(id,v)||dentro(player(id).v,s)))G.T=v;pintaCena();return v};
  linha.addEventListener('pointerdown',e=>{if(q.salvando)return;try{linha.setPointerCapture(e.pointerId)}catch{}toca(false);const r=linha.getBoundingClientRect(),x=e.clientX-r.left,X=t=>(t-q.ini)/q.larg*r.width,da=Math.abs(x-X(q.a)),db=Math.abs(x-X(q.b)),perto=Math.min(da,db)<28;
    const qual=!perto&&x>X(q.a)&&x<X(q.b)?'tudo':da<db?'a':'b';p={qual,x:e.clientX,t:qual==='b'?q.b:q.a,larg:r.width,v:null}});
  linha.addEventListener('pointermove',e=>{if(p)p.v=muda(p.qual,p.t+(e.clientX-p.x)/p.larg*q.larg)});
  const solta=()=>{if(!p)return;const v=p.v;p=null;enquadraCena();if(v!==null)pula(v);else pintaCena()};linha.addEventListener('pointerup',solta);linha.addEventListener('pointercancel',solta);
  linha.addEventListener('keydown',e=>{const d={ArrowLeft:-1000,ArrowRight:1000}[e.key];if(!d||q.salvando)return;e.preventDefault();const v=e.shiftKey?muda('a',q.a+d):muda('b',q.b+d);enquadraCena();pula(v)});
  const play=bt('play','Ver a cena',()=>{if(gravando.tocando){toca(false);return}if(G.T<q.a||G.T>q.b-1000)pula(q.a);toca(true)},'ico');play.id='tocar';
  pe.replaceChildren(el('div',{className:'quando'},el('button',{className:'txt vivo',textContent:'Cancelar',on:{click:()=>{if(!q.salvando)history.back()}}}),el('strong',{className:'dura'},el('span',{id:'dura'}),el('small',{id:'entre'}))),linha,
    el('div',{className:'toque'},play,el('button',{className:'txt ok',id:'salvaCena',on:{click:guardaCena}})));marcaCams();pintaCena()};
const guardaCena=async()=>{const G=gravando,q=G?.cena;if(!q||q.salvando||!q.cams.size)return;if(noApp&&!Celular.galeria()){avisa('Permita o acesso à galeria e toque em Salvar de novo');return}
  toca(false);q.salvando=true;const b=$('#salvaCena'),ids=[...q.cams],de=Math.round(q.a),ate=Math.round(q.b),erros=[];let certos=0,uri='';b.disabled=true;
  for(const[i,id]of ids.entries()){b.textContent=(noApp?'Salvando ':'Baixando ')+(i+1)+' de '+ids.length;
    try{
      const r=noApp?await fetch('/cena',{method:'POST',body:new URLSearchParams({csrf:DADOS.csrf,cam:id,de,ate})}):await fetch('/cena/'+id+'?de='+de+'&ate='+ate,{cache:'no-store'});
      if(r.status===401){location.href='/entrar';return}
      if(!r.ok)throw new Error((await r.json().catch(()=>({}))).erro||'');
      if(noApp)uri=(await r.json()).uri;else{const u=URL.createObjectURL(await r.blob()),a=el('a',{href:u,download:/filename="([^"]+)"/.exec(r.headers.get('Content-Disposition')??'')?.[1]??'cena.mp4'});document.body.append(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(u),60000)}
      certos++;
    }catch(e){erros.push(e instanceof TypeError||!e.message?'Não consegui salvar a câmera '+POR.get(id).nome+'. Tente de novo':e.message)}}
  q.salvando=false;const feito=certos+(certos===1?' vídeo ':' vídeos ')+(noApp?(certos===1?'salvo':'salvos')+' na galeria':(certos===1?'baixado':'baixados'));
  if(gravando===G&&G.cena===q){if(erros.length)marcaCams();else history.back()}
  avisa(erros.length?(certos?feito+'. ':'')+erros[0]:feito,uri.startsWith('content:')&&!erros.length?()=>Celular.ver(uri):null,'Ver')};

/* limpa das visões o que saiu do cadastro */
for(const v of S.v){v.L??={};v.R??={};const cs=(v.cams??[]).map(String).filter(cam);if(v.auto){v.cams=todas();v.L={}}else if(cs.length!==v.cams?.length)ajusta(v,cs);else ajusta(v,v.cams)}
if(!S.v.length)S.v=[{id:'todas',nome:'Todas',cams:todas(),L:{},R:{},auto:true}];
if(!S.v.some(v=>v.id===S.ativa))S.ativa=S.v[0].id;
muda();tudo();
}
