(() => {
  const page = document.querySelector('#articlePage');
  if (!page) return;
  const url = page.dataset.url;
  const csrf = document.querySelector('meta[name="_csrf"]')?.content;
  const csrfHeader = document.querySelector('meta[name="_csrf_header"]')?.content;
  const engagementMinSeconds = Number(page.dataset.engagementMinSeconds || 30);
  const engagementMinScroll = Number(page.dataset.engagementMinScroll || 60);
  const openedAt = Date.now();
  let maxScrollPercent = 0;
  let engagementReported = false;
  let indexPollTimer = null;
  let toastTimer = null;
  let lastProgressSignature = '';

  const escapeHtml = (value) => String(value ?? '').replace(/[&<>'"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;',"'":'&#39;','"':'&quot;'}[c]));
  const request = async (endpoint, body) => {
    const headers = {'Content-Type': 'application/json'};
    if (csrf && csrfHeader) headers[csrfHeader] = csrf;
    const response = await fetch(endpoint, {method: 'POST', headers, body: JSON.stringify(body)});
    const data = await response.json();
    if (!response.ok || data.status === 'error') throw new Error(data.message || '请求失败');
    return data;
  };

  const indexToast = document.createElement('div');
  indexToast.className = 'index-toast';
  indexToast.setAttribute('role', 'status');
  indexToast.setAttribute('aria-live', 'polite');
  indexToast.innerHTML = '<span class="index-toast-dot"></span><span class="index-toast-message"></span>';
  document.body.appendChild(indexToast);

  const showIndexToast = (message, tone = 'info') => {
    if (!message) return;
    window.clearTimeout(toastTimer);
    indexToast.querySelector('.index-toast-message').textContent = message;
    indexToast.className = `index-toast ${tone} visible`;
    toastTimer = window.setTimeout(() => indexToast.classList.remove('visible'), 3600);
  };

  const toastStages = new Set([
    'SHORT_READ', 'QUEUED', 'REUSED', 'VECTOR_SAVED', 'MEMORY_SAVED', 'READY', 'FAILED', 'NOT_INDEXED'
  ]);

  const applyIndexProgress = (data, notify = true) => {
    if (!data) return;
    const status = document.querySelector('#articleIndexStatus');
    if (status) {
      status.textContent = data.message || '';
      status.dataset.state = data.state || '';
    }
    const signature = `${data.stage}|${data.message}|${data.completed}|${data.total}`;
    if (notify && signature !== lastProgressSignature && toastStages.has(data.stage)) {
      const tone = data.stage === 'FAILED' ? 'error'
        : ['REUSED', 'VECTOR_SAVED', 'MEMORY_SAVED', 'READY'].includes(data.stage) ? 'success' : 'info';
      showIndexToast(data.message, tone);
    }
    lastProgressSignature = signature;
  };

  const loadIndexProgress = async (notify = true) => {
    const response = await fetch(`/api/article/index-status?url=${encodeURIComponent(url)}`);
    if (!response.ok) throw new Error('索引状态读取失败');
    const data = await response.json();
    applyIndexProgress(data, notify);
    return data;
  };

  const stopIndexPolling = () => {
    if (indexPollTimer) window.clearInterval(indexPollTimer);
    indexPollTimer = null;
  };

  const startIndexPolling = () => {
    stopIndexPolling();
    let polls = 0;
    const poll = async () => {
      polls += 1;
      try {
        const data = await loadIndexProgress(true);
        if (data.terminal && (data.stage !== 'SHORT_READ' || polls >= 2)) stopIndexPolling();
      } catch (error) {
        if (polls >= 3) stopIndexPolling();
      }
    };
    indexPollTimer = window.setInterval(poll, 700);
    poll();
  };

  const updateScrollProgress = () => {
    const article = document.querySelector('.article-body');
    if (!article) return;
    const top = article.getBoundingClientRect().top + window.scrollY;
    const reached = window.scrollY + window.innerHeight - top;
    const percent = article.scrollHeight <= 0 ? 100 : Math.round(reached * 100 / article.scrollHeight);
    maxScrollPercent = Math.max(maxScrollPercent, Math.max(0, Math.min(100, percent)));
  };

  const reportMeaningfulRead = async () => {
    if (engagementReported || document.visibilityState === 'hidden') return;
    updateScrollProgress();
    const dwellSeconds = Math.floor((Date.now() - openedAt) / 1000);
    if (dwellSeconds < engagementMinSeconds || maxScrollPercent < engagementMinScroll) return;
    engagementReported = true;
    try {
      const data = await request('/api/article/engagement', {url, dwellSeconds, scrollPercent: maxScrollPercent});
      if (data.qualified) {
        showIndexToast(data.message || '有效阅读已记录 · 正在准备语义索引');
        startIndexPolling();
      }
    } catch (error) {
      engagementReported = false;
    }
  };

  window.addEventListener('scroll', () => { updateScrollProgress(); reportMeaningfulRead(); }, {passive: true});
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') reportMeaningfulRead(); });
  updateScrollProgress();
  const engagementTimer = window.setInterval(() => {
    reportMeaningfulRead();
    if (engagementReported) window.clearInterval(engagementTimer);
  }, 1000);

  loadIndexProgress(true).catch(() => { });

  document.querySelector('#ragForm')?.addEventListener('submit', async event => {
    event.preventDefault();
    const question = document.querySelector('#question').value.trim();
    const status = document.querySelector('#ragStatus');
    const answer = document.querySelector('#ragAnswer');
    const evidence = document.querySelector('#evidenceList');
    status.textContent = '正在执行 Embedding、BM25 与元数据多路召回…'; answer.textContent = ''; evidence.innerHTML = '';
    showIndexToast('已触发按需索引 · 正在检查可复用向量');
    window.setTimeout(startIndexPolling, 120);
    try {
      const data = await request('/api/rag/ask', {url, question});
      status.textContent = data.lexicalFallback
        ? `语义索引正在后台构建 · 本次使用 BM25 与元数据召回 · Evidence ${data.evidence.length} 条`
        : `检索完成 · Evidence ${data.evidence.length} 条`;
      answer.textContent = data.answer;
      evidence.innerHTML = data.evidence.map(item => {
        const channels = Array.isArray(item.retrievalChannels) ? item.retrievalChannels.join(' + ') : 'SEMANTIC';
        return `<article class="evidence-card"><div><b>Chunk ${item.chunkIndex}</b><span>relevance ${item.similarity} · ${escapeHtml(channels)}</span></div><p>${escapeHtml(item.text)}</p></article>`;
      }).join('');
      startIndexPolling();
    } catch (error) { status.textContent = ''; answer.textContent = error.message; answer.classList.add('error-text'); }
  });

  document.querySelectorAll('.api-action').forEach(button => button.addEventListener('click', async () => {
    const target = document.querySelector(`#${button.dataset.target}`);
    const original = button.textContent; button.disabled = true; button.textContent = '处理中…'; target.textContent = '';
    const triggersIndex = button.dataset.endpoint === '/api/memory/echo';
    if (triggersIndex) {
      showIndexToast('正在检索历史关联 · 必要时按需建立索引');
      window.setTimeout(startIndexPolling, 120);
    }
    try {
      const data = await request(button.dataset.endpoint, {url});
      target.textContent = data.result;
      if (triggersIndex) startIndexPolling();
    }
    catch (error) { target.textContent = error.message; target.classList.add('error-text'); }
    finally { button.disabled = false; button.textContent = original; }
  }));
})();
