'use strict';
const csrf = document.querySelector('meta[name=csrf]').content;

// Abre o item apontado pelo endereço (ex.: /config#nova).
const alvo = location.hash.length > 1 && document.getElementById(decodeURIComponent(location.hash.slice(1)));
if (alvo && alvo.tagName === 'DETAILS') { alvo.open = true; alvo.scrollIntoView(); }
// Erro dentro de um formulário: leva a pessoa até ele.
document.querySelector('form.camera .aviso')?.scrollIntoView({ block: 'center' });
// Com aviso na tela, o topo interessa mais que a seção.
if (document.querySelector('main > .aviso:not([hidden])')) addEventListener('load', () => scrollTo(0, 0));

document.addEventListener('submit', (ev) => {
  const f = ev.target;
  if (f.dataset.dias) {
    const antes = Number(f.dataset.dias), novo = Number(f.elements.dias.value);
    if (novo && (!antes || novo < antes) &&
        !confirm(`Os vídeos com mais de ${novo} dias serão apagados do Drive em definitivo. Continuar?`)) {
      ev.preventDefault(); return;
    }
  }
  if (f.dataset.confirma && !confirm(f.dataset.confirma)) { ev.preventDefault(); return; }
  const b = ev.submitter;
  if (b && f.dataset.espera) setTimeout(() => { b.textContent = f.dataset.espera + '…'; b.disabled = true; });
});
// Ao voltar pelo histórico, a página pode vir com o botão ainda travado.
addEventListener('pageshow', (ev) => { if (ev.persisted) location.reload(); });

function linha(texto, classe) {
  const p = document.createElement('p');
  p.textContent = texto;
  if (classe) p.className = classe;
  return p;
}

document.addEventListener('click', async (ev) => {
  const b = ev.target.closest('[data-testar]');
  if (!b) return;
  const f = b.form, saida = f.querySelector('.teste');
  if (!f.elements.ip.reportValidity() || !f.elements.chave.reportValidity()) return;
  b.disabled = true;
  saida.hidden = false;
  saida.replaceChildren(linha('Testando a câmera. Pode levar até 1 minuto.'));
  try {
    const r = await fetch('/camera/testar', { method: 'POST', body: new URLSearchParams(new FormData(f)) });
    if (r.status === 401) { location.href = '/entrar'; return; }
    const d = await r.json();
    if (d.erro) { saida.replaceChildren(linha(d.erro, 'aviso erro')); return; }
    const itens = [];
    if (d.foto) {
      const img = new Image();
      img.src = d.foto;
      img.alt = 'Imagem da câmera feita agora';
      itens.push(img);
    }
    for (const m of d.medidas) itens.push(linha(`${m.qualidade}: ${m.resolucao}, até ${m.gb} por dia se gravasse direto`));
    saida.replaceChildren(...itens);
  } catch {
    saida.replaceChildren(linha('O teste não terminou. Confira sua conexão com o Wi-Fi e tente de novo.', 'aviso erro'));
  } finally { b.disabled = false; }
});

// Procurar câmeras na rede.
const procurar = document.getElementById('procurar');
procurar?.addEventListener('click', async () => {
  const saida = document.getElementById('achadas');
  procurar.disabled = true;
  saida.hidden = false;
  saida.replaceChildren(linha('Procurando. Leva até 15 segundos.'));
  try {
    const r = await fetch('/camera/procurar', { method: 'POST', body: new URLSearchParams({ csrf }) });
    if (r.status === 401) { location.href = '/entrar'; return; }
    const { cameras } = await r.json();
    if (!cameras.length) {
      saida.replaceChildren(linha('Nenhuma câmera encontrada. Confira se elas estão ligadas e no mesmo Wi-Fi.'));
      return;
    }
    const ul = document.createElement('ul');
    ul.className = 'lista';
    for (const c of cameras) {
      const li = document.createElement('li'), texto = document.createElement('span');
      const ip = document.createElement('strong'), sub = document.createElement('small');
      ip.textContent = c.ip;
      sub.textContent = [c.nome ? `Já cadastrada como ${c.nome}` : 'Ainda não cadastrada', c.mac].filter(Boolean).join(', ');
      texto.append(ip, sub);
      li.append(texto);
      if (!c.nome) {
        const b = document.createElement('button');
        b.type = 'button';
        b.textContent = 'Adicionar';
        b.setAttribute('aria-label', `Adicionar a câmera ${c.ip}`);
        b.onclick = () => {
          const nova = document.getElementById('nova'), f = nova.querySelector('form');
          nova.open = true;
          f.elements.ip.value = c.ip;
          nova.scrollIntoView();
          f.elements.nome.focus({ preventScroll: true });
        };
        li.append(b);
      }
      ul.append(li);
    }
    saida.replaceChildren(ul);
  } catch {
    saida.replaceChildren(linha('A busca não terminou. Confira sua conexão com o Wi-Fi e tente de novo.', 'aviso erro'));
  } finally { procurar.disabled = false; }
});

// Ao vivo: junta os pedaços de vídeo que o celular gera. Sem suporte a isso
// (iPhones antigos), o próprio navegador toca a lista.
const video = document.getElementById('video');
if (video) {
  const aviso = document.getElementById('video-aviso'), deNovo = document.getElementById('video-de-novo');
  const base = `/ao-vivo/${video.dataset.nome}/`;
  const pausa = (ms) => new Promise((ok) => setTimeout(ok, ms));
  let vez = 0;

  const pedir = async (caminho) => {
    const r = await fetch(base + caminho);
    if (r.status === 401) { location.href = '/entrar'; throw new Error('sessao'); }
    if (!r.ok) throw new Error(caminho);
    return r;
  };
  const falhou = (texto) => {
    vez++;
    aviso.hidden = false;
    aviso.className = 'aviso erro';
    aviso.textContent = texto;
    deNovo.hidden = false;
  };

  const tocar = async () => {
    const eu = ++vez;
    aviso.hidden = false;
    aviso.className = '';
    aviso.textContent = 'Conectando à câmera.';
    deNovo.hidden = true;
    try {
      const r = await fetch('/ao-vivo', { method: 'POST', body: new URLSearchParams({ csrf, nome: video.dataset.nome }) });
      if (r.status === 401) { location.href = '/entrar'; return; }
      const inicio = await r.json();
      if (inicio.erro) { falhou(inicio.erro); return; }
      let e = {};
      while (!e.pronto) {
        await pausa(700);
        if (eu !== vez) return;
        e = await (await pedir('estado')).json();
        if (e.erro) { falhou(e.erro); return; }
      }
      const MS = window.ManagedMediaSource || window.MediaSource;
      const tipo = `video/mp4; codecs="${e.codecs}"`;
      if (!e.codecs || !MS || !MS.isTypeSupported(tipo)) {
        if (!video.canPlayType('application/vnd.apple.mpegurl')) { falhou('Este navegador não consegue mostrar o vídeo desta câmera.'); return; }
        video.src = base + 'lista.m3u8';
        video.play().catch(() => {});
      } else {
        await juntar(eu, new MS(), tipo);
        return;
      }
      // Pelo navegador: só acompanha se a transmissão continua viva.
      while (eu === vez) {
        await pausa(3000);
        const x = await (await pedir('estado')).json();
        if (eu === vez && x.erro) falhou(x.erro);
      }
    } catch { if (eu === vez) falhou('A transmissão parou. Confira sua conexão com o Wi-Fi.'); }
  };

  const juntar = async (eu, ms, tipo) => {
    video.disableRemotePlayback = true;      // exigido pelo iPhone
    video.src = URL.createObjectURL(ms);
    await new Promise((ok) => ms.addEventListener('sourceopen', ok, { once: true }));
    const sb = ms.addSourceBuffer(tipo);
    const por = (dados) => new Promise((ok, nao) => {
      sb.onupdateend = ok;
      sb.onerror = nao;
      sb.appendBuffer(dados);
    });
    await por(await (await pedir('init.mp4')).arrayBuffer());
    let ultimo = -1, erros = 0;
    while (eu === vez) {
      try {
        const lista = await (await pedir('lista.m3u8')).text();
        let novos = [...lista.matchAll(/s(\d+)\.m4s/g)].map((m) => Number(m[1])).filter((n) => n > ultimo);
        if (ultimo < 0) novos = novos.slice(-3);
        for (const n of novos) {
          const dados = await (await pedir(`s${n}.m4s`)).arrayBuffer();
          if (eu !== vez) return;
          await por(dados);
          ultimo = n;
        }
        erros = 0;
      } catch (x) {
        if (eu !== vez) return;
        if (++erros > 4) {
          const e = await (await pedir('estado')).json();
          falhou(e.erro || 'A transmissão parou.');
          return;
        }
      }
      const b = sb.buffered;
      if (b.length) {
        const ini = b.start(b.length - 1), fim = b.end(b.length - 1);
        // Mantém perto do ao vivo, sem mexer em quem pausou de propósito.
        if (video.currentTime < ini || (!video.paused && fim - video.currentTime > 8)) video.currentTime = Math.max(ini, fim - 3);
        if (!aviso.hidden) { aviso.hidden = true; video.play().catch(() => {}); }
        if (video.currentTime - b.start(0) > 30 && !sb.updating) {
          await new Promise((ok) => { sb.onupdateend = ok; sb.remove(0, video.currentTime - 15); });
        }
      }
      await pausa(800);
    }
  };

  deNovo.addEventListener('click', tocar);
  // Fora da tela, para de pedir vídeo; o celular encerra a transmissão sozinho.
  document.addEventListener('visibilitychange', () => { if (document.hidden) { vez++; video.pause(); } else tocar(); });
  tocar();
}

const situacao = document.getElementById('situacao');
if (situacao) {
  const offline = document.getElementById('offline');
  let ultimo = '';
  setInterval(async () => {
    if (document.hidden || situacao.querySelector('button:disabled')) return;
    try {
      const r = await fetch('/situacao');
      if (r.status === 401) { location.href = '/entrar'; return; }
      const t = await r.text();
      // Só troca o conteúdo quando algo mudou, para não tirar o foco do botão.
      if (t !== ultimo && !situacao.querySelector('button:disabled')) {
        const foco = situacao.contains(document.activeElement) ? document.activeElement : null;
        const onde = foco?.tagName === 'A' ? `a[href="${foco.getAttribute('href')}"]` : 'button';
        situacao.innerHTML = t;
        if (foco) situacao.querySelector(onde)?.focus();
      }
      ultimo = t;
      offline.hidden = true;
    } catch { offline.hidden = false; }
  }, 5000);
}
