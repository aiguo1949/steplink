/* 电脑大脑：直接对话，它自己调工具在这台电脑上干活 */
(function () {
  var B = { open: false, busy: false, msgs: [] };

  function el(t, c, txt) {
    var d = document.createElement(t);
    if (c) d.className = c;
    if (txt != null) d.textContent = txt;
    return d;
  }
  function token() {
    try { return localStorage.getItem('token') || ''; } catch (e) { return ''; }
  }
  function withToken(h) {
    if (token()) h['X-Token'] = token();
    return h;
  }

  function build() {
    if (B.root) return;
    var mask = el('div', 'brain-mask');
    mask.id = 'brainMask';

    var win = el('div', 'brain-win');
    var head = el('div', 'brain-head');
    var left = el('div', 'brain-headleft');
    left.appendChild(el('div', 'brain-title', '电脑大脑'));
    left.appendChild(el('div', 'brain-sub', '说一句话，它自己决定在这台电脑上做什么'));
    head.appendChild(left);
    var tools = el('div', 'brain-headtools');
    var resetBtn = el('button', 'ghost', '新对话');
    var closeBtn = el('button', 'ghost', '关闭');
    tools.appendChild(resetBtn);
    tools.appendChild(closeBtn);
    head.appendChild(tools);
    win.appendChild(head);

    var body = el('div', 'brain-body');
    var feed = el('div', 'brain-feed');
    feed.id = 'brainFeed';
    body.appendChild(feed);
    win.appendChild(body);

    var bar = el('div', 'brain-bar');
    var input = el('input', 'brain-input');
    input.id = 'brainInput';
    input.placeholder = '比如：把桌面上的截图按月份归档到「图片」里  或  装个安卓模拟器并装上这个 apk';
    var send = el('button', 'primary', '发送');
    bar.appendChild(input);
    bar.appendChild(send);
    win.appendChild(bar);

    mask.appendChild(win);
    document.body.appendChild(mask);
    B.root = mask;
    B.feed = feed;
    B.input = input;
    B.sendBtn = send;

    closeBtn.onclick = close;
    mask.addEventListener('click', function (e) { if (e.target === mask) close(); });
    resetBtn.onclick = function () {
      post('/api/brain/reset', { session: 'desk' }).then(function () {
        feed.innerHTML = '';
        B.msgs = [];
        tip('已开始新对话');
      });
    };
    send.onclick = sendMsg;
    input.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); sendMsg(); }
    });
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape' && B.open) close();
    });
  }

  function post(url, body) {
    return fetch(url, {
      method: 'POST',
      headers: withToken({ 'Content-Type': 'application/json' }),
      body: JSON.stringify(body || {}),
    }).then(function (r) { return r.json(); });
  }

  function tip(text) {
    var d = el('div', 'brain-empty', text);
    B.feed.appendChild(d);
    B.feed.scrollTop = B.feed.scrollHeight;
    return d;
  }

  function bubble(who, text) {
    var row = el('div', 'brain-row ' + who);
    var b = el('div', 'brain-bubble');
    b.textContent = text;
    row.appendChild(b);
    B.feed.appendChild(row);
    B.feed.scrollTop = B.feed.scrollHeight;
    return row;
  }

  function stepCard(step) {
    var card = el('div', 'brain-step ' + (step.ok ? '' : 'bad'));
    var head = el('div', 'brain-stephead');
    head.appendChild(el('span', 'brain-stepdot', step.type === 'tool' ? '▸' : '·'));
    head.appendChild(el('span', 'brain-steptitle', step.title || step.type));
    card.appendChild(head);
    var detail = String(step.detail || '').trim();
    if (detail) {
      var d = el('div', 'brain-stepdetail');
      d.textContent = detail.length > 600 ? detail.slice(0, 600) + '…' : detail;
      card.appendChild(d);
      if (String(step.detail || '').length > 600) {
        card.classList.add('clipped');
        head.style.cursor = 'pointer';
        head.onclick = function () {
          card.classList.toggle('clipped');
        };
      }
    }
    B.feed.appendChild(card);
    B.feed.scrollTop = B.feed.scrollHeight;
  }

  function sendMsg() {
    if (B.busy) return;
    var text = String(B.input.value || '').trim();
    if (!text) return;
    B.input.value = '';
    bubble('me', text);
    B.busy = true;
    B.sendBtn.disabled = true;
    B.sendBtn.textContent = '执行中…';
    var wait = tip('正在想办法……');
    var t0 = Date.now();
    var tick = setInterval(function () {
      wait.textContent = '正在执行…… ' + Math.round((Date.now() - t0) / 1000) + ' 秒';
    }, 1000);

    post('/api/brain/chat', { text: text, session: 'desk' })
      .then(function (j) {
        clearInterval(tick);
        if (wait && wait.parentNode) wait.parentNode.removeChild(wait);
        if (!j || !j.ok) {
          if (j && j.needKey) {
            tip('还没填模型 API Key。左侧「设置 → 电脑大脑」里填好后就能用了。');
          } else {
            tip('没跑通：' + ((j && j.error) || '未知错误'));
          }
          return;
        }
        (j.steps || []).forEach(stepCard);
        bubble('ai', j.reply || '（没有内容）');
      })
      .catch(function () {
        clearInterval(tick);
        if (wait && wait.parentNode) wait.parentNode.removeChild(wait);
        tip('请求失败，电脑端是不是没在跑？');
      })
      .then(function () {
        B.busy = false;
        B.sendBtn.disabled = false;
        B.sendBtn.textContent = '发送';
      });
  }

  function close() {
    if (!B.root) return;
    B.root.classList.remove('on');
    B.open = false;
  }

  function open() {
    build();
    B.root.classList.add('on');
    B.open = true;
    // 第一次打开先告诉用户能不能用
    if (!B.feed.childNodes.length) {
      fetch('/api/brain/status', { headers: withToken({}) })
        .then(function (r) { return r.json(); })
        .then(function (j) {
          if (!j) return;
          if (j.ready) {
            tip('已就绪（' + (j.model || '默认模型') + '）。技能目录：' + (j.skills || '') +
              '　把技能包丢进去，它会自己翻着用。');
          } else {
            tip('还差一步：左侧「设置 → 电脑大脑」里填模型 API Key，填完就能自己干活了。');
          }
        })
        .catch(function () {});
    }
    setTimeout(function () { B.input.focus(); }, 30);
  }

  window.Brain = { open: open, close: close };
})();
